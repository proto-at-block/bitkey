package build.wallet.bitcoin.metadata

import app.cash.turbine.test
import build.wallet.account.AccountService
import build.wallet.account.AccountServiceFake
import build.wallet.account.AccountStatus
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkUtxoMock
import build.wallet.bitcoin.transactions.BitcoinTransactionId
import build.wallet.bitcoin.utxo.walletUtxosOf
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.database.BitkeyDatabaseProviderImpl
import build.wallet.db.DbError
import build.wallet.db.DbQueryError
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.flags.CoinControlFeatureFlag
import build.wallet.feature.setFlagValue
import build.wallet.sqldelight.inMemorySqlDriver
import build.wallet.testing.shouldBeErr
import build.wallet.testing.shouldBeErrOfType
import build.wallet.testing.shouldBeOk
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Result
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.datetime.Instant

class FrozenOutPointsReaderImplTests : FunSpec({
  val sqlDriver = inMemorySqlDriver()
  val accountService = AccountServiceFake()
  val featureFlagDao = FeatureFlagDaoFake()
  val coinControlFeatureFlag = CoinControlFeatureFlag(featureFlagDao)
  val account = WalletMetadataAccountId.fromAccountId(FullAccountMock.accountId)

  lateinit var dao: WalletMetadataDao
  lateinit var reader: FrozenOutPointsReaderImpl

  val frozenOutPoint = WalletUtxoOutPoint(BitcoinTransactionId("frozen"), 0u)
  val unfrozenOutPoint = WalletUtxoOutPoint(BitcoinTransactionId("unfrozen"), 1u)

  fun freezeState(
    outPoint: WalletUtxoOutPoint,
    isFrozen: Boolean,
  ) = UtxoFreezeState(
    outPoint = outPoint,
    isFrozen = isFrozen,
    updatedAt = Instant.fromEpochSeconds(1_700_000_000)
  )

  /**
   * A DAO whose first freeze-state read is [firstRead], and whose later reads work. Like the real
   * DAO's, the flow reads again each time it's collected.
   */
  fun daoWithFirstRead(firstRead: Flow<Result<List<UtxoFreezeState>, DbError>>): WalletMetadataDao {
    var reads = 0
    return object : WalletMetadataDao by dao {
      override fun freezeStates(accountId: WalletMetadataAccountId) =
        flow { emitAll(if (reads++ == 0) firstRead else dao.freezeStates(accountId)) }
    }
  }

  beforeTest {
    accountService.reset()
    featureFlagDao.reset()
    dao = WalletMetadataDaoImpl(BitkeyDatabaseProviderImpl(sqlDriver.factory))
    reader = FrozenOutPointsReaderImpl(accountService, dao, coinControlFeatureFlag)
    accountService.setActiveAccount(FullAccountMock)
    dao.setFreezeStates(
      account,
      setOf(freezeState(frozenOutPoint, isFrozen = true), freezeState(unfrozenOutPoint, isFrozen = false))
    ).shouldBeOk()
  }

  test("returns the active account's frozen outpoints when coin control is on") {
    coinControlFeatureFlag.setFlagValue(true)

    reader.frozenOutPoints().shouldBeOk(setOf(frozenOutPoint.toBdkOutPoint()))
  }

  test("returns frozen txids in lowercase") {
    coinControlFeatureFlag.setFlagValue(true)
    val uppercase = WalletUtxoOutPoint(BitcoinTransactionId("ABCDEF"), 2u)
    dao.setFreezeStates(account, setOf(freezeState(uppercase, isFrozen = true))).shouldBeOk()

    reader.frozenOutPoints().shouldBeOk(
      setOf(frozenOutPoint.toBdkOutPoint(), BdkOutPoint(txid = "abcdef", vout = 2u))
    )
  }

  test("agrees with coin control on a freeze stored only under an uppercase txid") {
    coinControlFeatureFlag.setFlagValue(true)
    // BDK reports the coin with a lowercase txid, and a restored backup stored its freeze uppercase.
    val coin = BdkUtxoMock.copy(outPoint = BdkOutPoint(txid = "abcdef", vout = 2u))
    val restoredFreeze = freezeState(WalletUtxoOutPoint(BitcoinTransactionId("ABCDEF"), 2u), isFrozen = true)
    dao.setFreezeStates(account, setOf(restoredFreeze)).shouldBeOk()

    val coinControl = walletUtxosOf(
      utxos = listOf(coin),
      transactions = emptyList(),
      labels = emptyList(),
      labelAssignments = emptyList(),
      freezeStates = listOf(restoredFreeze)
    )
    coinControl.unconfirmed.single().isFrozen.shouldBeTrue()

    reader.frozenOutPointsUpdates().test {
      awaitItem().shouldBeOk(setOf(frozenOutPoint.toBdkOutPoint(), coin.outPoint))
    }
  }

  context("the same outpoint stored under different txid spellings") {
    val upper = WalletUtxoOutPoint(BitcoinTransactionId("ABCDEF"), 2u)
    val lower = WalletUtxoOutPoint(BitcoinTransactionId("abcdef"), 2u)
    val canonical = BdkOutPoint(txid = "abcdef", vout = 2u)

    fun state(
      outPoint: WalletUtxoOutPoint,
      isFrozen: Boolean,
      atSeconds: Long,
    ) = UtxoFreezeState(outPoint, isFrozen, Instant.fromEpochSeconds(atSeconds))

    beforeTest { coinControlFeatureFlag.setFlagValue(true) }

    test("a newer unfreeze clears an older freeze") {
      dao.setFreezeStates(
        account,
        setOf(state(upper, isFrozen = true, atSeconds = 1), state(lower, isFrozen = false, atSeconds = 2))
      ).shouldBeOk()

      reader.frozenOutPoints().shouldBeOk(setOf(frozenOutPoint.toBdkOutPoint()))
    }

    test("a newer freeze overrides an older unfreeze") {
      dao.setFreezeStates(
        account,
        setOf(state(upper, isFrozen = false, atSeconds = 1), state(lower, isFrozen = true, atSeconds = 2))
      ).shouldBeOk()

      reader.frozenOutPoints().shouldBeOk(setOf(frozenOutPoint.toBdkOutPoint(), canonical))
    }

    test("frozen wins a tie") {
      dao.setFreezeStates(
        account,
        setOf(state(upper, isFrozen = true, atSeconds = 1), state(lower, isFrozen = false, atSeconds = 1))
      ).shouldBeOk()

      reader.frozenOutPoints().shouldBeOk(setOf(frozenOutPoint.toBdkOutPoint(), canonical))
    }

    test("unlocking the lowercase outpoint clears an uppercase freeze") {
      dao.setFreezeStates(account, setOf(state(upper, isFrozen = true, atSeconds = 1))).shouldBeOk()

      dao.setUtxosFrozen(account, setOf(lower), isFrozen = false, now = Instant.fromEpochSeconds(2))
        .shouldBeOk(true)

      reader.frozenOutPoints().shouldBeOk(setOf(frozenOutPoint.toBdkOutPoint()))
    }
  }

  test("returns no frozen outpoints when coin control is off") {
    coinControlFeatureFlag.setFlagValue(false)

    reader.frozenOutPoints().shouldBeOk(emptySet())
  }

  test("returns no frozen outpoints without an active account") {
    coinControlFeatureFlag.setFlagValue(true)
    accountService.reset()

    reader.frozenOutPoints().shouldBeOk(emptySet())
  }

  test("fails when the account can't be read rather than reporting no frozen outpoints") {
    coinControlFeatureFlag.setFlagValue(true)
    val accountError = DbQueryError(cause = RuntimeException("db"))
    accountService.accountState.value = Err(accountError)

    reader.frozenOutPoints().shouldBeErr(accountError)
  }

  test("fails rather than throwing when reading freeze states throws") {
    coinControlFeatureFlag.setFlagValue(true)
    val throwingDao = object : WalletMetadataDao by dao {
      override fun freezeStates(accountId: WalletMetadataAccountId) =
        flow<Result<List<UtxoFreezeState>, DbError>> { error("db") }
    }

    FrozenOutPointsReaderImpl(accountService, throwingDao, coinControlFeatureFlag)
      .frozenOutPoints()
      .shouldBeErrOfType<Error>()
      .cause.shouldBeInstanceOf<IllegalStateException>()
  }

  test("doesn't read the account when coin control is off") {
    coinControlFeatureFlag.setFlagValue(false)
    accountService.accountState.value = Err(DbQueryError(cause = RuntimeException("db")))

    reader.frozenOutPoints().shouldBeOk(emptySet())
  }

  test("emits again when an outpoint is unfrozen") {
    coinControlFeatureFlag.setFlagValue(true)

    reader.frozenOutPointsUpdates().test {
      awaitItem().shouldBeOk(setOf(frozenOutPoint.toBdkOutPoint()))

      dao.setFreezeStates(account, setOf(freezeState(frozenOutPoint, isFrozen = false))).shouldBeOk()

      awaitItem().shouldBeOk(emptySet())
    }
  }

  test("emits no frozen outpoints once coin control is turned off") {
    coinControlFeatureFlag.setFlagValue(true)

    reader.frozenOutPointsUpdates().test {
      awaitItem().shouldBeOk(setOf(frozenOutPoint.toBdkOutPoint()))

      coinControlFeatureFlag.setFlagValue(false)

      awaitItem().shouldBeOk(emptySet())
    }
  }

  context("after a failed read") {
    beforeTest { coinControlFeatureFlag.setFlagValue(true) }

    test("reads again and sees later freeze changes") {
      // A failed query emits its error and completes.
      val readError = DbQueryError(cause = RuntimeException("db"))
      val reader = FrozenOutPointsReaderImpl(
        accountService,
        daoWithFirstRead(flowOf(Err(readError))),
        coinControlFeatureFlag
      )

      reader.frozenOutPointsUpdates().test {
        awaitItem().shouldBeErr(readError)
        awaitItem().shouldBeOk(setOf(frozenOutPoint.toBdkOutPoint()))

        dao.setFreezeStates(account, setOf(freezeState(frozenOutPoint, isFrozen = false))).shouldBeOk()

        awaitItem().shouldBeOk(emptySet())
      }
    }

    test("reports a read that throws as an error, then reads again") {
      val reader = FrozenOutPointsReaderImpl(
        accountService,
        daoWithFirstRead(flow { error("db") }),
        coinControlFeatureFlag
      )

      reader.frozenOutPointsUpdates().test {
        awaitItem().isErr.shouldBeTrue()
        awaitItem().shouldBeOk(setOf(frozenOutPoint.toBdkOutPoint()))
      }
    }

    test("reads the account again after an error even though its status never completes") {
      // The account status combines several queries, and keeps reporting a failed one's error
      // while the others stay live.
      val accountError = DbQueryError(cause = RuntimeException("db"))
      var accountReads = 0
      val accountServiceWithFirstReadFailing = object : AccountService by accountService {
        override fun accountStatus(): Flow<Result<AccountStatus, Error>> =
          flow {
            if (accountReads++ == 0) {
              emit(Err(accountError))
              awaitCancellation()
            }
            emitAll(accountService.accountStatus())
          }
      }
      val reader = FrozenOutPointsReaderImpl(accountServiceWithFirstReadFailing, dao, coinControlFeatureFlag)

      reader.frozenOutPointsUpdates().test {
        awaitItem().shouldBeErr(accountError)
        awaitItem().shouldBeOk(setOf(frozenOutPoint.toBdkOutPoint()))
      }
    }

    test("one-shot read returns an error rather than throwing") {
      val reader = FrozenOutPointsReaderImpl(
        accountService,
        daoWithFirstRead(flow { error("db") }),
        coinControlFeatureFlag
      )

      reader.frozenOutPoints().isErr.shouldBeTrue()
    }
  }
})
