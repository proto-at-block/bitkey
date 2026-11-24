package build.wallet.bitcoin.wallet

import app.cash.turbine.test
import build.wallet.bdk.bindings.BdkError
import build.wallet.bdk.bindings.BdkOutPointMock
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkScriptMock
import build.wallet.bdk.bindings.BdkUtxoMock
import build.wallet.bitcoin.BitcoinNetworkType
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.balance.BitcoinBalance
import build.wallet.bitcoin.bdk.BdkTransactionMapperV2
import build.wallet.bitcoin.bdk.BdkWalletSyncerV2
import build.wallet.bitcoin.bdk.BdkWalletSyncerV2Fake
import build.wallet.bitcoin.descriptor.BitcoinDescriptor
import build.wallet.bitcoin.fees.BitcoinFeeRateEstimatorMock
import build.wallet.bitcoin.fees.Fee
import build.wallet.bitcoin.fees.FeePolicy
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.metadata.FrozenOutPointsReaderFake
import build.wallet.bitcoin.transactions.BitcoinTransactionFake
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.bitcoin.transactions.PsbtMock
import build.wallet.bitcoin.wallet.SpendingWallet.PsbtConstructionMethod
import build.wallet.bitcoin.wallet.WalletInitialSyncStatus.Failed
import build.wallet.bitcoin.wallet.WalletInitialSyncStatus.NotRequired
import build.wallet.bitcoin.wallet.WalletInitialSyncStatus.Syncing
import build.wallet.coroutines.turbine.awaitNoEvents
import build.wallet.coroutines.turbine.turbines
import build.wallet.db.DbQueryError
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.flags.SpeedUpVerificationFeatureFlag
import build.wallet.money.BitcoinMoney
import build.wallet.platform.app.AppSessionManagerFake
import build.wallet.store.KeyValueStoreFactoryFake
import build.wallet.testing.shouldBeErrOfType
import build.wallet.testing.shouldBeOk
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.floats.shouldBeNaN
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeTypeOf
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import uniffi.bdk.Amount
import uniffi.bdk.Balance
import uniffi.bdk.BlockHash
import uniffi.bdk.BlockId
import uniffi.bdk.CanonicalTx
import uniffi.bdk.ChainPosition
import uniffi.bdk.ConfirmationBlockTime
import uniffi.bdk.KeychainKind
import uniffi.bdk.LocalOutput
import uniffi.bdk.NoPointer
import uniffi.bdk.OutPoint
import uniffi.bdk.Persister
import uniffi.bdk.Script
import uniffi.bdk.SentAndReceivedValues
import uniffi.bdk.Transaction
import uniffi.bdk.TxDetails
import uniffi.bdk.TxOut
import uniffi.bdk.Txid
import kotlin.time.Duration.Companion.milliseconds
import uniffi.bdk.Wallet as BdkV2Wallet

class SpendingWalletV2ImplTests : FunSpec({
  val appSessionManager = AppSessionManagerFake()
  val bitcoinFeeRateEstimator = BitcoinFeeRateEstimatorMock()

  val testAddress = BitcoinAddress("tb1qtest")
  val testFeeRate = FeeRate(1f)
  val testFeePolicy = FeePolicy.Rate(testFeeRate)
  val testAmount = BitcoinTransactionSendAmount.ExactAmount(BitcoinMoney.sats(1000))
  val syncFailure = BdkError.Generic(RuntimeException("sync failed"), "sync failed")

  val mapper = RecordingBdkTransactionMapperV2()

  val walletSyncer = BdkWalletSyncerV2Fake(turbines::create)
  val keyValueStoreFactory = KeyValueStoreFactoryFake()
  val bdk2InitialSyncCompletionDao = Bdk2InitialSyncCompletionDaoImpl(keyValueStoreFactory)
  val frozenOutPointsReader = FrozenOutPointsReaderFake()

  fun buildWallet(
    bdkWallet: BdkV2Wallet = BdkV2Wallet(NoPointer),
    initialSyncCompletionDao: Bdk2InitialSyncCompletionDao = bdk2InitialSyncCompletionDao,
  ) =
    SpendingWalletV2Impl(
      identifier = "test-wallet",
      networkType = BitcoinNetworkType.SIGNET,
      bdkWallet = bdkWallet,
      persister = Persister(NoPointer),
      appSessionManager = appSessionManager,
      bdkTransactionMapperV2 = mapper,
      bdkWalletSyncerV2 = walletSyncer,
      bdk2InitialSyncCompletionDao = initialSyncCompletionDao,
      bdk2ReservedChangeDao = Bdk2ReservedChangeDaoImpl(keyValueStoreFactory),
      bitcoinFeeRateEstimator = bitcoinFeeRateEstimator,
      walletDescriptor = WatchingWalletDescriptor(
        identifier = "test-wallet",
        networkType = BitcoinNetworkType.SIGNET,
        receivingDescriptor = BitcoinDescriptor.Watching("receive"),
        changeDescriptor = BitcoinDescriptor.Watching("change")
      ),
      feeBumpVerifier = FeeBumpVerifierFake(),
      speedUpVerificationFeatureFlag = SpeedUpVerificationFeatureFlag(FeatureFlagDaoFake()),
      frozenOutPointsReader = frozenOutPointsReader
    )

  beforeTest {
    appSessionManager.reset()
    bitcoinFeeRateEstimator.reset()
    walletSyncer.reset()
    mapper.reset()
    keyValueStoreFactory.clear()
    frozenOutPointsReader.reset()
  }

  test("sync publishes after first successful BDK2 sync at checkpoint height zero") {
    val bdkWallet = InitializationTestWallet(checkpointHeight = 0u)
    val wallet = buildWallet(bdkWallet)

    wallet.balance().test {
      val balanceTurbine = this
      wallet.transactions().test {
        val transactionsTurbine = this
        wallet.unspentOutputs().test {
          val unspentOutputsTurbine = this

          wallet.sync().shouldBeOk()

          walletSyncer.syncCalls.awaitItem()
          balanceTurbine.awaitItem().shouldBe(BitcoinBalance.ZeroBalance)
          transactionsTurbine.awaitItem().shouldBeEmpty()
          unspentOutputsTurbine.awaitItem().shouldBeEmpty()
          bdk2InitialSyncCompletionDao.isComplete("test-wallet").shouldBeOk(true)
        }
      }
    }
  }

  test("sync publishes after first successful BDK2 sync when completion marker write fails") {
    val initialSyncCompletionDao = Bdk2InitialSyncCompletionDaoFake(
      markCompleteResult = Err(RuntimeException("marker write failed"))
    )
    val wallet = buildWallet(
      bdkWallet = InitializationTestWallet(checkpointHeight = 0u),
      initialSyncCompletionDao = initialSyncCompletionDao
    )

    wallet.balance().test {
      val balanceTurbine = this
      wallet.transactions().test {
        val transactionsTurbine = this
        wallet.unspentOutputs().test {
          val unspentOutputsTurbine = this

          wallet.sync().shouldBeOk()

          walletSyncer.syncCalls.awaitItem()
          balanceTurbine.awaitItem().shouldBe(BitcoinBalance.ZeroBalance)
          transactionsTurbine.awaitItem().shouldBeEmpty()
          unspentOutputsTurbine.awaitItem().shouldBeEmpty()
        }
      }
    }
  }

  test("Balance and transaction initialization waits before first BDK2 sync") {
    val wallet = buildWallet(InitializationTestWallet(checkpointHeight = 0u))

    wallet.balance().test {
      val balanceTurbine = this
      wallet.transactions().test {
        val transactionsTurbine = this
        wallet.unspentOutputs().test {
          val unspentOutputsTurbine = this

          wallet.initializeBalanceAndTransactions()

          balanceTurbine.awaitNoEvents()
          transactionsTurbine.awaitNoEvents()
          unspentOutputsTurbine.awaitNoEvents()
          walletSyncer.syncCalls.awaitNoEvents()
        }
      }
    }
  }

  test("Balance and transaction initialization skips migration gate after BDK2 initial sync completion") {
    bdk2InitialSyncCompletionDao.markComplete("test-wallet").shouldBeOk()
    val wallet = buildWallet(InitializationTestWallet(checkpointHeight = 0u))

    wallet.initialSyncStatus().test {
      val statusTurbine = this
      statusTurbine.awaitItem().shouldBe(NotRequired)

      wallet.balance().test {
        val balanceTurbine = this
        wallet.transactions().test {
          val transactionsTurbine = this
          wallet.unspentOutputs().test {
            val unspentOutputsTurbine = this

            wallet.initializeBalanceAndTransactions()

            statusTurbine.awaitNoEvents()
            balanceTurbine.awaitNoEvents()
            transactionsTurbine.awaitNoEvents()
            unspentOutputsTurbine.awaitNoEvents()
            walletSyncer.syncCalls.awaitNoEvents()
          }
        }
      }
    }
  }

  test("Balance and transaction initialization waits before BDK2 initial sync completion") {
    val wallet = buildWallet(InitializationTestWallet(checkpointHeight = 1u))

    wallet.initialSyncStatus().test {
      val statusTurbine = this
      statusTurbine.awaitItem().shouldBe(NotRequired)

      wallet.balance().test {
        val balanceTurbine = this
        wallet.transactions().test {
          val transactionsTurbine = this
          wallet.unspentOutputs().test {
            val unspentOutputsTurbine = this

            wallet.initializeBalanceAndTransactions()

            statusTurbine.awaitItem().shouldBe(Syncing)
            balanceTurbine.awaitNoEvents()
            transactionsTurbine.awaitNoEvents()
            unspentOutputsTurbine.awaitNoEvents()
            walletSyncer.syncCalls.awaitNoEvents()
          }
        }
      }
    }
  }

  test("Balance and transaction initialization publishes cached data after BDK2 initial sync completion") {
    bdk2InitialSyncCompletionDao.markComplete("test-wallet").shouldBeOk()
    val wallet = buildWallet(InitializationTestWallet(checkpointHeight = 1u))

    wallet.initialSyncStatus().test {
      val statusTurbine = this
      statusTurbine.awaitItem().shouldBe(NotRequired)

      wallet.balance().test {
        val balanceTurbine = this
        wallet.transactions().test {
          val transactionsTurbine = this
          wallet.unspentOutputs().test {
            val unspentOutputsTurbine = this

            wallet.initializeBalanceAndTransactions()

            statusTurbine.awaitNoEvents()
            balanceTurbine.awaitItem().shouldBe(BitcoinBalance.ZeroBalance)
            transactionsTurbine.awaitItem().shouldBeEmpty()
            unspentOutputsTurbine.awaitItem().shouldBeEmpty()
            walletSyncer.syncCalls.awaitNoEvents()
          }
        }
      }
    }
  }

  test("Balance initialization remains best-effort when transaction loading fails") {
    bdk2InitialSyncCompletionDao.markComplete("test-wallet").shouldBeOk()
    val wallet = buildWallet(
      InitializationTestWallet(
        checkpointHeight = 1u,
        transactionsError = RuntimeException("transactions failed")
      )
    )

    wallet.balance().test {
      val balanceTurbine = this
      wallet.transactions().test {
        val transactionsTurbine = this
        wallet.unspentOutputs().test {
          val unspentOutputsTurbine = this

          wallet.initializeBalanceAndTransactions()

          balanceTurbine.awaitItem().shouldBe(BitcoinBalance.ZeroBalance)
          transactionsTurbine.awaitNoEvents()
          // UTXOs are flagged as coinbase using the transaction history, so they aren't published
          // without it.
          unspentOutputsTurbine.awaitNoEvents()
          walletSyncer.syncCalls.awaitNoEvents()
        }
      }
    }
  }

  test("sync does not mark BDK2 initial sync complete when wallet data loading fails") {
    val bdkWallet = InitializationTestWallet(
      checkpointHeight = 1u,
      transactionsError = RuntimeException("transactions failed")
    )
    val wallet = buildWallet(bdkWallet)

    wallet.sync().shouldBeErrOfType<SpendingWalletV2Error.TransactionsRetrievalFailed>()

    walletSyncer.syncCalls.awaitItem()
    bdk2InitialSyncCompletionDao.isComplete("test-wallet").shouldBeOk(false)
  }

  test("sync does not mark BDK2 initial sync complete when funded wallet has no transactions") {
    val wallet = buildWallet(
      InitializationTestWallet(
        checkpointHeight = 1u,
        balance = testBalance(total = 500uL)
      )
    )

    wallet.balance().test {
      val balanceTurbine = this
      wallet.transactions().test {
        val transactionsTurbine = this
        wallet.unspentOutputs().test {
          val unspentOutputsTurbine = this

          wallet.sync().shouldBeErrOfType<SpendingWalletV2Error.InitialSyncDataIncomplete>()

          walletSyncer.syncCalls.awaitItem()
          bdk2InitialSyncCompletionDao.isComplete("test-wallet").shouldBeOk(false)
          balanceTurbine.awaitNoEvents()
          transactionsTurbine.awaitNoEvents()
          unspentOutputsTurbine.awaitNoEvents()
        }
      }
    }

    wallet.initialSyncStatus().test {
      awaitItem().shouldBeTypeOf<Failed>()
    }
  }

  test("sync allows funded wallet with no transactions after BDK2 initial sync completion") {
    bdk2InitialSyncCompletionDao.markComplete("test-wallet").shouldBeOk()
    val wallet = buildWallet(
      InitializationTestWallet(
        checkpointHeight = 1u,
        balance = testBalance(total = 500uL)
      )
    )

    wallet.balance().test {
      val balanceTurbine = this
      wallet.transactions().test {
        val transactionsTurbine = this
        wallet.unspentOutputs().test {
          val unspentOutputsTurbine = this

          wallet.sync().shouldBeOk()

          walletSyncer.syncCalls.awaitItem()
          balanceTurbine.awaitItem().total.shouldBe(BitcoinMoney.sats(500))
          transactionsTurbine.awaitItem().shouldBeEmpty()
          unspentOutputsTurbine.awaitItem().shouldBeEmpty()
        }
      }
    }
  }

  test("sync full scans an existing BDK2 database before BDK2 initial sync completion") {
    // A checkpoint can be left over from an earlier BDK2 session, so it isn't proof of a full scan.
    val wallet = buildWallet(InitializationTestWallet(checkpointHeight = 1u))

    wallet.sync().shouldBeOk()

    walletSyncer.syncCalls.awaitItem()
    walletSyncer.forceFullScanArgs.shouldBe(listOf(true))
    bdk2InitialSyncCompletionDao.isComplete("test-wallet").shouldBeOk(true)
  }

  test("sync uses incremental sync after BDK2 initial sync completion") {
    val wallet = buildWallet(InitializationTestWallet(checkpointHeight = 1u))

    wallet.sync().shouldBeOk()
    wallet.sync().shouldBeOk()

    walletSyncer.syncCalls.awaitItem()
    walletSyncer.syncCalls.awaitItem()
    walletSyncer.forceFullScanArgs.shouldBe(listOf(true, false))
  }

  test("sync uses the periodic lookahead and syncWithWideLookahead uses the wide one") {
    val wallet = buildWallet(InitializationTestWallet(checkpointHeight = 1u))

    wallet.sync().shouldBeOk()
    wallet.syncWithWideLookahead().shouldBeOk()
    wallet.sync().shouldBeOk()
    repeat(3) { walletSyncer.syncCalls.awaitItem() }

    walletSyncer.lookaheadArgs.shouldBe(
      listOf(
        BdkWalletSyncerV2.PERIODIC_SYNC_LOOKAHEAD,
        BdkWalletSyncerV2.WIDE_SYNC_LOOKAHEAD,
        BdkWalletSyncerV2.PERIODIC_SYNC_LOOKAHEAD
      )
    )
  }

  test("sync full scans again when BDK2 initial sync never completes") {
    val wallet = buildWallet(
      InitializationTestWallet(
        checkpointHeight = 1u,
        balance = testBalance(total = 500uL)
      )
    )

    wallet.sync().shouldBeErrOfType<SpendingWalletV2Error.InitialSyncDataIncomplete>()
    wallet.sync().shouldBeErrOfType<SpendingWalletV2Error.InitialSyncDataIncomplete>()

    walletSyncer.syncCalls.awaitItem()
    walletSyncer.syncCalls.awaitItem()
    walletSyncer.forceFullScanArgs.shouldBe(listOf(true, true))
  }

  test("sync full scans when only an unversioned BDK2 completion marker exists") {
    // Markers written before full scans were required may have been set by an incremental sync.
    keyValueStoreFactory.getOrCreate("Bdk2InitialSyncCompletion")
      .putBoolean("completed-test-wallet", true)
    val wallet = buildWallet(InitializationTestWallet(checkpointHeight = 1u))

    wallet.sync().shouldBeOk()

    walletSyncer.syncCalls.awaitItem()
    walletSyncer.forceFullScanArgs.shouldBe(listOf(true))
  }

  test("sync full scans again after BDK2 initial sync markers are invalidated") {
    val bdkWallet = InitializationTestWallet(checkpointHeight = 1u)
    buildWallet(bdkWallet).sync().shouldBeOk()
    walletSyncer.syncCalls.awaitItem()

    // Legacy BDK ran in between, so the BDK2 database is stale on the next launch.
    bdk2InitialSyncCompletionDao.invalidateAll().shouldBeOk()
    buildWallet(bdkWallet).sync().shouldBeOk()

    walletSyncer.syncCalls.awaitItem()
    walletSyncer.forceFullScanArgs.shouldBe(listOf(true, true))
  }

  test("concurrent syncs before BDK2 initial sync completion run a single full scan") {
    walletSyncer.syncDelay = 100.milliseconds
    val wallet = buildWallet(InitializationTestWallet(checkpointHeight = 1u))

    coroutineScope {
      launch { wallet.sync().shouldBeOk() }
      launch { wallet.sync().shouldBeOk() }
    }

    walletSyncer.syncCalls.awaitItem()
    walletSyncer.syncCalls.awaitItem()
    walletSyncer.forceFullScanArgs.shouldBe(listOf(true, false))
  }

  test("overlapping full scans share one scan") {
    walletSyncer.syncDelay = 100.milliseconds
    val wallet = buildWallet(InitializationTestWallet(checkpointHeight = 1u))

    coroutineScope {
      launch { wallet.fullScan().shouldBeOk() }
      launch { wallet.fullScan().shouldBeOk() }
    }

    walletSyncer.syncCalls.awaitItem()
    walletSyncer.forceFullScanArgs.shouldBe(listOf(true))
  }

  test("a full scan requested during an initial sync shares its full scan") {
    walletSyncer.syncDelay = 100.milliseconds
    val wallet = buildWallet(InitializationTestWallet(checkpointHeight = 1u))

    coroutineScope {
      launch { wallet.sync().shouldBeOk() }
      // The initial sync has started its full scan.
      walletSyncer.syncCalls.awaitItem()
      launch { wallet.fullScan().shouldBeOk() }
    }

    walletSyncer.forceFullScanArgs.shouldBe(listOf(true))
  }

  test("a full scan requested during an incremental sync runs its own full scan") {
    val wallet = buildWallet(InitializationTestWallet(checkpointHeight = 1u))
    // Complete the initial sync, so the next sync is incremental.
    wallet.sync().shouldBeOk()
    walletSyncer.syncCalls.awaitItem()
    walletSyncer.syncDelay = 100.milliseconds

    coroutineScope {
      launch { wallet.sync().shouldBeOk() }
      // The incremental sync has started.
      walletSyncer.syncCalls.awaitItem()
      launch { wallet.fullScan().shouldBeOk() }
    }

    walletSyncer.syncCalls.awaitItem()
    walletSyncer.forceFullScanArgs.shouldBe(listOf(true, false, true))
  }

  test("a full scan requested after another finished runs its own scan") {
    val wallet = buildWallet(InitializationTestWallet(checkpointHeight = 1u))

    wallet.fullScan().shouldBeOk()
    wallet.fullScan().shouldBeOk()

    walletSyncer.syncCalls.awaitItem()
    walletSyncer.syncCalls.awaitItem()
    walletSyncer.forceFullScanArgs.shouldBe(listOf(true, true))
  }

  test("a failed full scan doesn't satisfy an overlapping request") {
    walletSyncer.syncDelay = 100.milliseconds
    walletSyncer.syncResult = Err(syncFailure)
    val wallet = buildWallet(InitializationTestWallet(checkpointHeight = 1u))

    coroutineScope {
      launch { wallet.fullScan().isErr.shouldBe(true) }
      launch { wallet.fullScan().isErr.shouldBe(true) }
    }

    walletSyncer.syncCalls.awaitItem()
    walletSyncer.syncCalls.awaitItem()
    walletSyncer.forceFullScanArgs.shouldBe(listOf(true, true))
  }

  test("sync publishes BDK2 initial sync status") {
    walletSyncer.syncDelay = 100.milliseconds
    val wallet = buildWallet(InitializationTestWallet(checkpointHeight = 1u))

    wallet.initialSyncStatus().test {
      awaitItem().shouldBe(NotRequired)

      coroutineScope {
        val syncJob = launch {
          wallet.sync().shouldBeOk()
        }

        awaitItem().shouldBe(Syncing)
        walletSyncer.syncCalls.awaitItem()
        syncJob.join()
        awaitItem().shouldBe(NotRequired)
      }
    }
  }

  test("sync marks BDK2 initial sync failed when wallet data loading fails") {
    walletSyncer.syncDelay = 100.milliseconds
    val bdkWallet = InitializationTestWallet(
      checkpointHeight = 1u,
      transactionsError = RuntimeException("transactions failed")
    )
    val wallet = buildWallet(bdkWallet)

    wallet.initialSyncStatus().test {
      awaitItem().shouldBe(NotRequired)

      coroutineScope {
        val syncJob = launch {
          wallet.sync().shouldBeErrOfType<SpendingWalletV2Error.TransactionsRetrievalFailed>()
        }

        awaitItem().shouldBe(Syncing)
        walletSyncer.syncCalls.awaitItem()
        syncJob.join()
        awaitItem().shouldBeTypeOf<Failed>()
      }
    }
  }

  test("sync maps canonical transactions when txDetails are missing") {
    val txid = "4a5e1e4baab89f3a32518a88c31bc87f618f76673e2cc77ab2127b7afdeda33b"
    val bdkWallet = InitializationTestWallet(
      checkpointHeight = 1u,
      canonicalTransactions = listOf(
        CanonicalTx(
          transaction = TestTransaction(txid),
          chainPosition = ChainPosition.Unconfirmed(timestamp = null)
        )
      ),
      sentAndReceivedValues = SentAndReceivedValues(
        sent = Amount.fromSat(0uL),
        received = Amount.fromSat(500uL)
      )
    )
    val wallet = buildWallet(bdkWallet)

    wallet.transactions().test {
      wallet.sync().shouldBeOk()

      walletSyncer.syncCalls.awaitItem()
      awaitItem().shouldBe(listOf(BitcoinTransactionFake))
    }

    mapper.txDetails.single().apply {
      this.txid.toString().shouldBe(txid)
      sent.toSat().shouldBe(0uL)
      received.toSat().shouldBe(500uL)
    }
  }

  test("createSignedPsbt returns InvalidFeeRate for FeeBump with zero fee rate") {
    val wallet = buildWallet()
    val result = wallet.createSignedPsbt(
      constructionType = PsbtConstructionMethod.FeeBump(
        txid = "abc123",
        feeRate = FeeRate(0f)
      )
    )

    result.shouldBeErrOfType<SpendingWalletV2Error.InvalidFeeRate>()
      .satsPerVByte.shouldBe(0f)
  }

  test("createSignedPsbt returns InvalidFeeRate for FeeBump with negative fee rate") {
    val wallet = buildWallet()
    val result = wallet.createSignedPsbt(
      constructionType = PsbtConstructionMethod.FeeBump(
        txid = "abc123",
        feeRate = FeeRate(-1f)
      )
    )

    result.shouldBeErrOfType<SpendingWalletV2Error.InvalidFeeRate>()
      .satsPerVByte.shouldBe(-1f)
  }

  test("createSignedPsbt returns InvalidFeeRate for FeeBump with NaN fee rate") {
    val wallet = buildWallet()
    val result = wallet.createSignedPsbt(
      constructionType = PsbtConstructionMethod.FeeBump(
        txid = "abc123",
        feeRate = FeeRate(Float.NaN)
      )
    )

    result.shouldBeErrOfType<SpendingWalletV2Error.InvalidFeeRate>()
      .satsPerVByte.shouldBeNaN()
  }

  test("createSignedPsbt returns InvalidFeeRate for FeeBump with infinite fee rate") {
    val wallet = buildWallet()
    val result = wallet.createSignedPsbt(
      constructionType = PsbtConstructionMethod.FeeBump(
        txid = "abc123",
        feeRate = FeeRate(Float.POSITIVE_INFINITY)
      )
    )

    result.shouldBeErrOfType<SpendingWalletV2Error.InvalidFeeRate>()
      .satsPerVByte.shouldBe(Float.POSITIVE_INFINITY)
  }

  test("createSignedPsbt returns InvalidFeeRate for FeeBumpWithDrain with zero fee rate") {
    val wallet = buildWallet()
    val result = wallet.createSignedPsbt(
      constructionType = PsbtConstructionMethod.FeeBumpWithDrain(
        txid = "abc123",
        feeRate = FeeRate(0f),
        drainToScript = BdkScriptMock()
      )
    )

    result.shouldBeErrOfType<SpendingWalletV2Error.InvalidFeeRate>()
      .satsPerVByte.shouldBe(0f)
  }

  test("createSignedPsbt returns InvalidFeeRate for FeeBumpWithDrain with negative fee rate") {
    val wallet = buildWallet()
    val result = wallet.createSignedPsbt(
      constructionType = PsbtConstructionMethod.FeeBumpWithDrain(
        txid = "abc123",
        feeRate = FeeRate(-1f),
        drainToScript = BdkScriptMock()
      )
    )

    result.shouldBeErrOfType<SpendingWalletV2Error.InvalidFeeRate>()
      .satsPerVByte.shouldBe(-1f)
  }

  test("createSignedPsbt returns InvalidFeeRate for FeeBumpWithDrain with NaN fee rate") {
    val wallet = buildWallet()
    val result = wallet.createSignedPsbt(
      constructionType = PsbtConstructionMethod.FeeBumpWithDrain(
        txid = "abc123",
        feeRate = FeeRate(Float.NaN),
        drainToScript = BdkScriptMock()
      )
    )

    result.shouldBeErrOfType<SpendingWalletV2Error.InvalidFeeRate>()
      .satsPerVByte.shouldBeNaN()
  }

  test("createSignedPsbt returns InvalidFeeRate for FeeBumpWithDrain with infinite fee rate") {
    val wallet = buildWallet()
    val result = wallet.createSignedPsbt(
      constructionType = PsbtConstructionMethod.FeeBumpWithDrain(
        txid = "abc123",
        feeRate = FeeRate(Float.POSITIVE_INFINITY),
        drainToScript = BdkScriptMock()
      )
    )

    result.shouldBeErrOfType<SpendingWalletV2Error.InvalidFeeRate>()
      .satsPerVByte.shouldBe(Float.POSITIVE_INFINITY)
  }

  test("createSignedPsbt returns InvalidFeeRate for Regular with invalid fee rate") {
    val wallet = buildWallet()
    val result = wallet.createSignedPsbt(
      constructionType = PsbtConstructionMethod.Regular(
        recipientAddress = testAddress,
        amount = testAmount,
        feePolicy = FeePolicy.Rate(FeeRate(0f))
      )
    )

    result.shouldBeErrOfType<SpendingWalletV2Error.InvalidFeeRate>()
  }

  test("createSignedPsbt returns InvalidFeeRate for DrainAllFromUtxos with invalid fee rate") {
    val wallet = buildWallet()
    val result = wallet.createSignedPsbt(
      constructionType = PsbtConstructionMethod.DrainAllFromUtxos(
        recipientAddress = testAddress,
        utxos = setOf(BdkUtxoMock),
        feePolicy = FeePolicy.Rate(FeeRate(0f))
      )
    )

    result.shouldBeErrOfType<SpendingWalletV2Error.InvalidFeeRate>()
  }

  test("sync returns SyncFailed when syncer fails") {
    val bdkWallet = InitializationTestWallet(checkpointHeight = 0u)
    walletSyncer.syncResult = Err(syncFailure)
    walletSyncer.onSync = {
      bdkWallet.checkpointHeight = 1u
    }
    val wallet = buildWallet(bdkWallet)
    val result = wallet.sync()

    walletSyncer.syncCalls.awaitItem()
    bdkWallet.checkpointHeight.shouldBe(0u)
    result.shouldBeErrOfType<SpendingWalletV2Error.SyncFailed>()
      .cause
      .shouldBe(syncFailure)
  }

  test("createPsbt returns InvalidFeeRate for zero fee rate") {
    val wallet = buildWallet()
    val result = wallet.createPsbt(
      recipientAddress = testAddress,
      amount = testAmount,
      feePolicy = FeePolicy.Rate(FeeRate(0f)),
      coinSelectionStrategy = CoinSelectionStrategy.Default
    )

    result.shouldBeErrOfType<SpendingWalletV2Error.InvalidFeeRate>()
      .satsPerVByte.shouldBe(0f)
  }

  test("createPsbt returns InvalidFeeRate for negative fee rate") {
    val wallet = buildWallet()
    val result = wallet.createPsbt(
      recipientAddress = testAddress,
      amount = testAmount,
      feePolicy = FeePolicy.Rate(FeeRate(-5f)),
      coinSelectionStrategy = CoinSelectionStrategy.Default
    )

    result.shouldBeErrOfType<SpendingWalletV2Error.InvalidFeeRate>()
      .satsPerVByte.shouldBe(-5f)
  }

  test("createPsbt returns InvalidFeeRate for NaN fee rate") {
    val wallet = buildWallet()
    val result = wallet.createPsbt(
      recipientAddress = testAddress,
      amount = testAmount,
      feePolicy = FeePolicy.Rate(FeeRate(Float.NaN)),
      coinSelectionStrategy = CoinSelectionStrategy.Default
    )

    result.shouldBeErrOfType<SpendingWalletV2Error.InvalidFeeRate>()
      .satsPerVByte.shouldBeNaN()
  }

  test("createPsbt returns InvalidFeeRate for infinite fee rate") {
    val wallet = buildWallet()
    val result = wallet.createPsbt(
      recipientAddress = testAddress,
      amount = testAmount,
      feePolicy = FeePolicy.Rate(FeeRate(Float.POSITIVE_INFINITY)),
      coinSelectionStrategy = CoinSelectionStrategy.Default
    )

    result.shouldBeErrOfType<SpendingWalletV2Error.InvalidFeeRate>()
      .satsPerVByte.shouldBe(Float.POSITIVE_INFINITY)
  }

  test("createPsbt returns error when TxBuilder fails") {
    val wallet = buildWallet()
    val result = wallet.createPsbt(
      recipientAddress = testAddress,
      amount = testAmount,
      feePolicy = testFeePolicy,
      coinSelectionStrategy = CoinSelectionStrategy.Default
    )

    // With NoPointer wallet, BDK operations will fail
    result.shouldBeErrOfType<BdkError>()
  }

  test("signPsbt returns PsbtSigningFailed when PSBT parsing fails") {
    val wallet = buildWallet()
    val invalidPsbt = PsbtMock.copy(base64 = "invalid-base64")
    val result = wallet.signPsbt(invalidPsbt)

    result.shouldBeErrOfType<SpendingWalletV2Error.PsbtSigningFailed>()
  }

  test("createSignedPsbt returns InvalidFeeRate for Cpfp with zero fee rate") {
    val wallet = buildWallet()
    val result = wallet.createSignedPsbt(
      constructionType = PsbtConstructionMethod.Cpfp(
        utxoOutpoint = BdkOutPointMock,
        recipientAddress = testAddress,
        feePolicy = FeePolicy.Rate(FeeRate(0f))
      )
    )

    result.shouldBeErrOfType<SpendingWalletV2Error.InvalidFeeRate>()
      .satsPerVByte.shouldBe(0f)
  }

  test("createSignedPsbt returns InvalidFeeRate for Cpfp with negative fee rate") {
    val wallet = buildWallet()
    val result = wallet.createSignedPsbt(
      constructionType = PsbtConstructionMethod.Cpfp(
        utxoOutpoint = BdkOutPointMock,
        recipientAddress = testAddress,
        feePolicy = FeePolicy.Rate(FeeRate(-1f))
      )
    )

    result.shouldBeErrOfType<SpendingWalletV2Error.InvalidFeeRate>()
      .satsPerVByte.shouldBe(-1f)
  }

  test("createSignedPsbt returns InvalidFeeRate for Cpfp with NaN fee rate") {
    val wallet = buildWallet()
    val result = wallet.createSignedPsbt(
      constructionType = PsbtConstructionMethod.Cpfp(
        utxoOutpoint = BdkOutPointMock,
        recipientAddress = testAddress,
        feePolicy = FeePolicy.Rate(FeeRate(Float.NaN))
      )
    )

    result.shouldBeErrOfType<SpendingWalletV2Error.InvalidFeeRate>()
      .satsPerVByte.shouldBeNaN()
  }

  test("createSignedPsbt returns InvalidFeeRate for Cpfp with infinite fee rate") {
    val wallet = buildWallet()
    val result = wallet.createSignedPsbt(
      constructionType = PsbtConstructionMethod.Cpfp(
        utxoOutpoint = BdkOutPointMock,
        recipientAddress = testAddress,
        feePolicy = FeePolicy.Rate(FeeRate(Float.POSITIVE_INFINITY))
      )
    )

    result.shouldBeErrOfType<SpendingWalletV2Error.InvalidFeeRate>()
      .satsPerVByte.shouldBe(Float.POSITIVE_INFINITY)
  }

  test("createSignedPsbt for Cpfp with MinRelayRate passes fee validation and attempts BDK build") {
    val wallet = buildWallet()
    val result = wallet.createSignedPsbt(
      constructionType = PsbtConstructionMethod.Cpfp(
        utxoOutpoint = BdkOutPointMock,
        recipientAddress = testAddress,
        feePolicy = FeePolicy.MinRelayRate
      )
    )

    // NoPointer wallet causes BDK to fail, but it should not be an InvalidFeeRate error
    result.shouldBeErrOfType<BdkError>()
  }

  test("createSignedPsbt for Cpfp with Absolute fee passes fee validation and attempts BDK build") {
    val wallet = buildWallet()
    val result = wallet.createSignedPsbt(
      constructionType = PsbtConstructionMethod.Cpfp(
        utxoOutpoint = BdkOutPointMock,
        recipientAddress = testAddress,
        feePolicy = FeePolicy.Absolute(
          fee = Fee(amount = BitcoinMoney.sats(500))
        )
      )
    )

    // NoPointer wallet causes BDK to fail, but it should not be an InvalidFeeRate error
    result.shouldBeErrOfType<BdkError>()
  }

  test("createSignedPsbt rejects a manual selection that includes a frozen UTXO") {
    frozenOutPointsReader.freeze(BdkOutPointMock)
    val wallet = buildWallet()

    wallet.createSignedPsbt(
      PsbtConstructionMethod.Regular(
        recipientAddress = testAddress,
        amount = testAmount,
        feePolicy = testFeePolicy,
        coinSelectionStrategy = CoinSelectionStrategy.ManuallySelected(setOf(BdkOutPointMock))
      )
    ).shouldBeErrOfType<SpendingWalletV2Error.FrozenUtxosSpent>().frozenInputCount.shouldBe(1)
  }

  test("createSignedPsbt rejects consolidating a frozen UTXO") {
    frozenOutPointsReader.freeze(BdkOutPointMock)
    val wallet = buildWallet()

    wallet.createSignedPsbt(
      PsbtConstructionMethod.DrainAllFromUtxos(
        recipientAddress = testAddress,
        feePolicy = testFeePolicy,
        utxos = setOf(BdkUtxoMock)
      )
    ).shouldBeErrOfType<SpendingWalletV2Error.FrozenUtxosSpent>()
  }

  test("createSignedPsbt rejects CPFP of a frozen UTXO") {
    frozenOutPointsReader.freeze(BdkOutPointMock)
    val wallet = buildWallet()

    wallet.createSignedPsbt(
      PsbtConstructionMethod.Cpfp(
        utxoOutpoint = BdkOutPointMock,
        recipientAddress = testAddress,
        feePolicy = testFeePolicy
      )
    ).shouldBeErrOfType<SpendingWalletV2Error.FrozenUtxosSpent>()
  }

  test("createSignedPsbt fails closed when freeze states can't be read") {
    frozenOutPointsReader.result = Err(DbQueryError(cause = RuntimeException("db")))
    val wallet = buildWallet()

    wallet.createSignedPsbt(
      PsbtConstructionMethod.Regular(
        recipientAddress = testAddress,
        amount = testAmount,
        feePolicy = testFeePolicy
      )
    ).shouldBeErrOfType<SpendingWalletV2Error.FrozenUtxosUnavailable>()
  }

  context("coinbase maturity") {
    val coinbaseHeight = 800L
    val coinbaseTxid = "11".repeat(32)
    val regularTxid = "22".repeat(32)
    val coinbaseOutPoint = BdkOutPoint(txid = coinbaseTxid, vout = 0u)
    val regularOutPoint = BdkOutPoint(txid = regularTxid, vout = 0u)
    val manualSelection = CoinSelectionStrategy.ManuallySelected(
      setOf(coinbaseOutPoint, regularOutPoint)
    )
    val confirmedPosition = ChainPosition.Confirmed(
      confirmationBlockTime = ConfirmationBlockTime(
        blockId = BlockId(height = coinbaseHeight.toUInt(), hash = BlockHash(NoPointer)),
        confirmationTime = 0uL
      ),
      transitively = null
    )

    fun buildWalletAtTip(
      chainTipHeight: Long,
      includeCoinbase: Boolean = true,
    ) = InitializationTestWallet(
      checkpointHeight = chainTipHeight.toUInt(),
      canonicalTransactions = listOfNotNull(
        CanonicalTx(
          transaction = TestTransaction(coinbaseTxid, coinbase = true),
          chainPosition = confirmedPosition
        ).takeIf { includeCoinbase },
        CanonicalTx(
          transaction = TestTransaction(regularTxid),
          chainPosition = confirmedPosition
        )
      ),
      unspentOutputs = listOfNotNull(
        localOutput(coinbaseTxid, confirmedPosition).takeIf { includeCoinbase },
        localOutput(regularTxid, confirmedPosition)
      )
    )

    suspend fun SpendingWalletV2Impl.createManualPsbt(selection: CoinSelectionStrategy) =
      createPsbt(
        recipientAddress = testAddress,
        amount = testAmount,
        feePolicy = testFeePolicy,
        coinSelectionStrategy = selection
      )

    test("sync flags coinbase outputs using the transactions it already read") {
      val bdkWallet = buildWalletAtTip(chainTipHeight = coinbaseHeight)
      val wallet = buildWallet(bdkWallet)

      wallet.unspentOutputs().test {
        wallet.sync().shouldBeOk()
        walletSyncer.syncCalls.awaitItem()

        awaitItem().map { it.outPoint to it.isCoinbase }
          .shouldContainExactlyInAnyOrder(coinbaseOutPoint to true, regularOutPoint to false)
      }

      // Reading UTXOs doesn't read the wallet's history again or look up each transaction.
      bdkWallet.transactionsCalls.shouldBe(1)
      bdkWallet.listUnspentCalls.shouldBe(1)
      bdkWallet.getTxCalls.shouldBe(0)
    }

    test("sync of a wallet without coinbase outputs reads the same BDK data as before") {
      val bdkWallet = buildWalletAtTip(chainTipHeight = coinbaseHeight, includeCoinbase = false)
      val wallet = buildWallet(bdkWallet)

      wallet.sync().shouldBeOk()
      walletSyncer.syncCalls.awaitItem()

      bdkWallet.transactionsCalls.shouldBe(1)
      bdkWallet.listUnspentCalls.shouldBe(1)
      bdkWallet.getTxCalls.shouldBe(0)
    }

    test("createPsbt fails with a typed error when the selection has an immature coinbase output") {
      val bdkWallet = buildWalletAtTip(chainTipHeight = coinbaseHeight + 98)
      val wallet = buildWallet(bdkWallet)
      wallet.sync().shouldBeOk()
      walletSyncer.syncCalls.awaitItem()

      wallet.createManualPsbt(manualSelection)
        .shouldBeErrOfType<ImmatureCoinbaseUtxosError>()
        .outPoints.shouldBe(setOf(coinbaseOutPoint))

      // The check uses what the sync read, without reading the wallet again.
      bdkWallet.transactionsCalls.shouldBe(1)
      bdkWallet.listUnspentCalls.shouldBe(1)
      bdkWallet.getTxCalls.shouldBe(0)
    }

    test("createSignedPsbt fails with a typed error when the selection has an immature coinbase output") {
      val wallet = buildWallet(buildWalletAtTip(chainTipHeight = coinbaseHeight + 98))
      wallet.sync().shouldBeOk()
      walletSyncer.syncCalls.awaitItem()

      wallet.createSignedPsbt(
        constructionType = PsbtConstructionMethod.Regular(
          recipientAddress = testAddress,
          amount = testAmount,
          feePolicy = testFeePolicy,
          coinSelectionStrategy = manualSelection
        )
      ).shouldBeErrOfType<ImmatureCoinbaseUtxosError>()
        .outPoints.shouldBe(setOf(coinbaseOutPoint))
    }

    test("createPsbt before any sync reads the wallet once to check the selection") {
      val bdkWallet = buildWalletAtTip(chainTipHeight = coinbaseHeight + 98)
      val wallet = buildWallet(bdkWallet)

      wallet.createManualPsbt(manualSelection)
        .shouldBeErrOfType<ImmatureCoinbaseUtxosError>()
        .outPoints.shouldBe(setOf(coinbaseOutPoint))

      bdkWallet.transactionsCalls.shouldBe(1)
      bdkWallet.listUnspentCalls.shouldBe(1)
      bdkWallet.getTxCalls.shouldBe(0)
    }

    test("createPsbt rereads the wallet when the selection isn't in the last read UTXOs") {
      val bdkWallet = buildWalletAtTip(chainTipHeight = coinbaseHeight + 98, includeCoinbase = false)
      val wallet = buildWallet(bdkWallet)
      wallet.sync().shouldBeOk()
      walletSyncer.syncCalls.awaitItem()

      // The coinbase output arrives after the last sync.
      bdkWallet.addTransaction(
        CanonicalTx(
          transaction = TestTransaction(coinbaseTxid, coinbase = true),
          chainPosition = confirmedPosition
        ),
        localOutput(coinbaseTxid, confirmedPosition)
      )

      wallet.createManualPsbt(manualSelection)
        .shouldBeErrOfType<ImmatureCoinbaseUtxosError>()
        .outPoints.shouldBe(setOf(coinbaseOutPoint))
    }

    test("a coinbase output with 100 confirmations passes the maturity check") {
      val wallet = buildWallet(buildWalletAtTip(chainTipHeight = coinbaseHeight + 99))
      wallet.sync().shouldBeOk()
      walletSyncer.syncCalls.awaitItem()

      // The wallet has no pointer, so BDK fails the build after the maturity check.
      wallet.createManualPsbt(manualSelection).shouldBeErrOfType<BdkError>()
    }

    test("a selection without coinbase outputs passes the maturity check") {
      val bdkWallet = buildWalletAtTip(chainTipHeight = coinbaseHeight)
      val wallet = buildWallet(bdkWallet)
      wallet.sync().shouldBeOk()
      walletSyncer.syncCalls.awaitItem()
      val checkpointCallsBeforeBuild = bdkWallet.latestCheckpointCalls

      wallet.createManualPsbt(CoinSelectionStrategy.ManuallySelected(setOf(regularOutPoint)))
        .shouldBeErrOfType<BdkError>()

      // The chain tip is only read when the selection has coinbase outputs.
      bdkWallet.latestCheckpointCalls.shouldBe(checkpointCallsBeforeBuild)
    }

    test("createSignedPsbt fails with a typed error when draining an immature coinbase output") {
      val wallet = buildWallet(buildWalletAtTip(chainTipHeight = coinbaseHeight + 98))
      wallet.sync().shouldBeOk()
      walletSyncer.syncCalls.awaitItem()

      wallet.createSignedPsbt(
        constructionType = PsbtConstructionMethod.DrainAllFromUtxos(
          recipientAddress = testAddress,
          feePolicy = testFeePolicy,
          utxos = wallet.unspentOutputs().first().toSet()
        )
      ).shouldBeErrOfType<ImmatureCoinbaseUtxosError>()
        .outPoints.shouldBe(setOf(coinbaseOutPoint))
    }

    test("a UTXO newer than the last history read is classified from a fresh read") {
      val bdkWallet = buildWalletAtTip(chainTipHeight = coinbaseHeight, includeCoinbase = false)
      // Another sync applies the coinbase output between this one's history and UTXO reads.
      bdkWallet.afterTransactionsRead = {
        bdkWallet.addTransaction(
          CanonicalTx(
            transaction = TestTransaction(coinbaseTxid, coinbase = true),
            chainPosition = confirmedPosition
          ),
          localOutput(coinbaseTxid, confirmedPosition)
        )
      }
      val wallet = buildWallet(bdkWallet)

      wallet.unspentOutputs().test {
        wallet.sync().shouldBeOk()
        walletSyncer.syncCalls.awaitItem()

        awaitItem().map { it.outPoint to it.isCoinbase }
          .shouldContainExactlyInAnyOrder(coinbaseOutPoint to true, regularOutPoint to false)
      }

      bdkWallet.transactionsCalls.shouldBe(2)
    }
  }
})

private class InitializationTestWallet(
  var checkpointHeight: UInt,
  val transactionsError: Throwable? = null,
  private val balance: Balance = testBalance(),
  canonicalTransactions: List<CanonicalTx> = emptyList(),
  private val txDetailsById: Map<String, TxDetails> = emptyMap(),
  unspentOutputs: List<LocalOutput> = emptyList(),
  private val sentAndReceivedValues: SentAndReceivedValues =
    SentAndReceivedValues(sent = Amount.fromSat(0uL), received = Amount.fromSat(0uL)),
  private val fee: Amount? = null,
) : BdkV2Wallet(NoPointer) {
  private val canonicalTransactions = canonicalTransactions.toMutableList()
  private val unspentOutputs = unspentOutputs.toMutableList()

  var transactionsCalls = 0
    private set
  var listUnspentCalls = 0
    private set
  var getTxCalls = 0
    private set
  var latestCheckpointCalls = 0
    private set

  /** Runs once, after the next history read returns, to simulate a concurrent sync. */
  var afterTransactionsRead: (() -> Unit)? = null

  fun addTransaction(
    transaction: CanonicalTx,
    unspentOutput: LocalOutput,
  ) {
    canonicalTransactions += transaction
    unspentOutputs += unspentOutput
  }

  override fun latestCheckpoint(): BlockId {
    latestCheckpointCalls++
    return BlockId(
      height = checkpointHeight,
      hash = BlockHash(NoPointer)
    )
  }

  override fun balance(): Balance = balance

  override fun transactions(): List<CanonicalTx> {
    transactionsCalls++
    transactionsError?.let { throw it }
    return canonicalTransactions.toList().also {
      afterTransactionsRead?.also { afterTransactionsRead = null }?.invoke()
    }
  }

  // Looking up a transaction walks the wallet's whole history, so reading UTXOs must not do it.
  override fun getTx(txid: Txid): CanonicalTx? {
    getTxCalls++
    return canonicalTransactions.find { it.transaction.computeTxid().toString() == txid.toString() }
  }

  override fun txDetails(txid: Txid): TxDetails? = txDetailsById[txid.toString()]

  override fun sentAndReceived(tx: Transaction): SentAndReceivedValues = sentAndReceivedValues

  override fun calculateFee(tx: Transaction): Amount = fee ?: error("No fee available")

  override fun listUnspent(): List<LocalOutput> {
    listUnspentCalls++
    return unspentOutputs
  }
}

private fun localOutput(
  txid: String,
  chainPosition: ChainPosition,
) =
  LocalOutput(
    outpoint = OutPoint(txid = Txid.fromString(txid), vout = 0u),
    txout = TxOut(value = Amount.fromSat(1uL), scriptPubkey = Script(NoPointer)),
    keychain = KeychainKind.EXTERNAL,
    isSpent = false,
    derivationIndex = 0u,
    chainPosition = chainPosition
  )

private fun testBalance(total: ULong = 0uL): Balance =
  Balance(
    immature = Amount.fromSat(0uL),
    trustedPending = Amount.fromSat(0uL),
    untrustedPending = Amount.fromSat(0uL),
    confirmed = Amount.fromSat(total),
    trustedSpendable = Amount.fromSat(total),
    total = Amount.fromSat(total)
  )

private class TestTransaction(
  private val txid: String,
  private val coinbase: Boolean = false,
) : Transaction(NoPointer) {
  override fun computeTxid(): Txid = Txid.fromString(txid)

  override fun isCoinbase(): Boolean = coinbase
}

private class RecordingBdkTransactionMapperV2 : BdkTransactionMapperV2 {
  val txDetails = mutableListOf<TxDetails>()

  override suspend fun createTransaction(
    txDetails: TxDetails,
    wallet: BdkV2Wallet,
    networkType: BitcoinNetworkType,
  ) = BitcoinTransactionFake.also {
    this.txDetails.add(txDetails)
  }

  override fun createUtxo(
    localOutput: LocalOutput,
    isCoinbase: Boolean,
  ) = BdkUtxoMock.copy(
    outPoint = BdkOutPoint(
      txid = localOutput.outpoint.txid.toString(),
      vout = localOutput.outpoint.vout
    ),
    isCoinbase = isCoinbase,
    confirmationHeight = (localOutput.chainPosition as? ChainPosition.Confirmed)
      ?.confirmationBlockTime?.blockId?.height?.toLong()
  )

  fun reset() {
    txDetails.clear()
  }
}

private class Bdk2InitialSyncCompletionDaoFake(
  private val isCompleteResult: Result<Boolean, Throwable> = Ok(false),
  private val markCompleteResult: Result<Unit, Throwable> = Ok(Unit),
) : Bdk2InitialSyncCompletionDao {
  override suspend fun isComplete(walletIdentifier: String): Result<Boolean, Throwable> =
    isCompleteResult

  override suspend fun markComplete(walletIdentifier: String): Result<Unit, Throwable> =
    markCompleteResult

  override suspend fun invalidate(walletIdentifier: String): Result<Unit, Throwable> = Ok(Unit)

  override suspend fun invalidateAll(): Result<Unit, Throwable> = Ok(Unit)
}
