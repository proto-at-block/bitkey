package build.wallet.bitcoin.wallet

import build.wallet.account.AccountServiceFake
import build.wallet.bdk.bindings.BdkError
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkOutPointMock
import build.wallet.bdk.bindings.BdkScriptMock
import build.wallet.bdk.bindings.BdkTxIn
import build.wallet.bdk.bindings.BdkTxOut
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bdk.bindings.BdkUtxoMock
import build.wallet.bitcoin.BitcoinNetworkType
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.balance.unfrozenBalance
import build.wallet.bitcoin.bdk.BdkTransactionMapperV2
import build.wallet.bitcoin.bdk.BdkWalletSyncerV2Fake
import build.wallet.bitcoin.bdk.toBdkTxOut
import build.wallet.bitcoin.descriptor.BitcoinDescriptor
import build.wallet.bitcoin.fees.BitcoinFeeRateEstimatorMock
import build.wallet.bitcoin.fees.FeePolicy
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.metadata.FrozenOutPointsReader
import build.wallet.bitcoin.metadata.FrozenOutPointsReaderFake
import build.wallet.bitcoin.metadata.FrozenOutPointsReaderImpl
import build.wallet.bitcoin.metadata.UtxoFreezeState
import build.wallet.bitcoin.metadata.WalletMetadataAccountId
import build.wallet.bitcoin.metadata.WalletMetadataDao
import build.wallet.bitcoin.metadata.WalletMetadataDaoImpl
import build.wallet.bitcoin.metadata.WalletUtxoOutPoint
import build.wallet.bitcoin.transactions.BitcoinTransactionId
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.ExactAmount
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.SendAll
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitcoin.transactions.TransactionsDataMock
import build.wallet.bitcoin.utxo.Utxos
import build.wallet.bitcoin.wallet.SpendingWallet.PsbtConstructionMethod
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.coroutines.turbine.turbines
import build.wallet.database.BitkeyDatabaseProviderImpl
import build.wallet.db.DbQueryError
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.flags.CoinControlFeatureFlag
import build.wallet.feature.flags.SpeedUpVerificationFeatureFlag
import build.wallet.feature.setFlagValue
import build.wallet.money.BitcoinMoney
import build.wallet.platform.app.AppSessionManagerFake
import build.wallet.sqldelight.inMemorySqlDriver
import build.wallet.store.KeyValueStoreFactoryFake
import build.wallet.testing.shouldBeErr
import build.wallet.testing.shouldBeErrOfType
import build.wallet.testing.shouldBeOk
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import kotlinx.datetime.Instant
import uniffi.bdk.Address
import uniffi.bdk.Anchor
import uniffi.bdk.BlockHash
import uniffi.bdk.BlockId
import uniffi.bdk.ChainChange
import uniffi.bdk.ChangeSet
import uniffi.bdk.ConfirmationBlockTime
import uniffi.bdk.Descriptor
import uniffi.bdk.DescriptorSecretKey
import uniffi.bdk.KeychainKind
import uniffi.bdk.LocalChainChangeSet
import uniffi.bdk.Mnemonic
import uniffi.bdk.Network
import uniffi.bdk.Persistence
import uniffi.bdk.Persister
import uniffi.bdk.Script
import uniffi.bdk.Transaction
import uniffi.bdk.TxGraphChangeSet
import uniffi.bdk.UnconfirmedTx
import uniffi.bdk.Psbt as BdkV2Psbt
import uniffi.bdk.Wallet as BdkV2Wallet

/**
 * Frozen coins stay out of every BDK2 spend except the ones that must move every coin, checked
 * against a real BDK2 wallet holding confirmed coins.
 */
class SpendingWalletV2FrozenUtxoTests : FunSpec({
  val network = Network.REGTEST
  val walletSyncer = BdkWalletSyncerV2Fake(turbines::create)
  val frozenOutPointsReader = FrozenOutPointsReaderFake()
  val externalScript = byteArrayOf(0x00, 0x14) + ByteArray(20) { 0x22 }
  val externalAddress = BitcoinAddress(Address.fromScript(Script(externalScript), network).toString())
  val feePolicy = FeePolicy.Rate(FeeRate(satsPerVByte = 1f))

  fun String.withoutWildcard() = removeSuffix("/*")

  fun secretKey(mnemonic: String) =
    DescriptorSecretKey(network, Mnemonic.fromString(mnemonic), null)

  val appKey = secretKey(
    "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
  ).toString().withoutWildcard()
  val hardwareKey = secretKey(
    "legal winner thank year wave sausage worth useful legal winner thank yellow"
  ).asPublic().toString().withoutWildcard()
  val serverKey = secretKey(
    "letter advice cage absurd amount doctor acoustic avoid letter advice cage above"
  ).asPublic().toString().withoutWildcard()

  fun descriptor(child: Int) =
    "wsh(sortedmulti(2,$appKey/$child/*,$hardwareKey/$child/*,$serverKey/$child/*))"

  class TestWallet(
    val bdkWallet: BdkV2Wallet,
    val spendingWallet: SpendingWalletV2Impl,
    val coins: List<BdkOutPoint>,
  )

  /**
   * A wallet holding one confirmed coin per value in [confirmedSats], each in its own transaction
   * to its own receive address, in the order given.
   */
  fun buildWallet(
    vararg confirmedSats: Long,
    reader: FrozenOutPointsReader = frozenOutPointsReader,
  ): TestWallet {
    val persistence = InMemoryPersistence()
    val persister = Persister.custom(persistence)
    BdkV2Wallet(Descriptor(descriptor(0), network), Descriptor(descriptor(1), network), network, persister)
      .persist(persister)

    val creating = BdkV2Wallet.load(
      Descriptor(descriptor(0), network),
      Descriptor(descriptor(1), network),
      persister
    )
    val deposits = confirmedSats.mapIndexed { index, sats ->
      val script = creating.peekAddress(KeychainKind.EXTERNAL, index.toUInt()).address.scriptPubkey()
      Transaction(
        serializeTestTransaction(
          inputs = listOf(
            TestTxIn(prevTxid = ByteArray(32) { (index + 1).toByte() }, vout = 0, witness = emptyList())
          ),
          outputs = listOf(TestTxOut(value = sats, script = script.toBytes()))
        )
      )
    }
    val block = BlockId(height = CONFIRMATION_HEIGHT, hash = BlockHash.fromBytes(ByteArray(32) { 0x07 }))
    persistence.persist(
      ChangeSet.fromMerge(
        ChangeSet.fromLocalChainChanges(
          LocalChainChangeSet(listOf(ChainChange(height = block.height, hash = block.hash)))
        ),
        ChangeSet.fromTxGraphChangeset(
          TxGraphChangeSet(
            txs = deposits,
            txouts = emptyMap(),
            anchors = deposits.map { deposit ->
              Anchor(ConfirmationBlockTime(block, confirmationTime = 1_700_000_000u), deposit.computeTxid())
            },
            lastSeen = emptyMap(),
            firstSeen = emptyMap(),
            lastEvicted = emptyMap()
          )
        )
      )
    )

    val bdkWallet = BdkV2Wallet.load(
      Descriptor(descriptor(0), network),
      Descriptor(descriptor(1), network),
      persister
    )
    val spendingWallet = SpendingWalletV2Impl(
      identifier = "frozen-utxo-test",
      networkType = BitcoinNetworkType.REGTEST,
      bdkWallet = bdkWallet,
      persister = persister,
      appSessionManager = AppSessionManagerFake(),
      bdkTransactionMapperV2 = FrozenTestMapper,
      bdkWalletSyncerV2 = walletSyncer,
      bdk2InitialSyncCompletionDao = Bdk2InitialSyncCompletionDaoImpl(KeyValueStoreFactoryFake()),
      bdk2ReservedChangeDao = Bdk2ReservedChangeDaoImpl(KeyValueStoreFactoryFake()),
      bitcoinFeeRateEstimator = BitcoinFeeRateEstimatorMock(),
      walletDescriptor = SpendingWalletDescriptor(
        identifier = "frozen-utxo-test",
        networkType = BitcoinNetworkType.REGTEST,
        receivingDescriptor = BitcoinDescriptor.Spending(descriptor(0)),
        changeDescriptor = BitcoinDescriptor.Spending(descriptor(1))
      ),
      feeBumpVerifier = FeeBumpVerifierFake(),
      speedUpVerificationFeatureFlag = SpeedUpVerificationFeatureFlag(FeatureFlagDaoFake()),
      frozenOutPointsReader = reader
    )
    val coins = deposits.map { BdkOutPoint(txid = it.computeTxid().toString(), vout = 0u) }
    bdkWallet.listUnspent().size.shouldBe(coins.size)
    return TestWallet(bdkWallet, spendingWallet, coins)
  }

  suspend fun SpendingWalletV2Impl.send(
    amount: BitcoinTransactionSendAmount,
    strategy: CoinSelectionStrategy = CoinSelectionStrategy.Default,
  ) = createSignedPsbt(
    PsbtConstructionMethod.Regular(
      recipientAddress = externalAddress,
      amount = amount,
      feePolicy = feePolicy,
      coinSelectionStrategy = strategy
    )
  )

  /** Builds a payment and has the wallet see it unconfirmed, as after a broadcast. */
  suspend fun TestWallet.pay(amount: BitcoinTransactionSendAmount): Transaction {
    val psbt = spendingWallet.send(amount).getOrThrow()
    val original = BdkV2Psbt(psbt.base64).extractTx()
    bdkWallet.applyUnconfirmedTxs(listOf(UnconfirmedTx(original, 2u)))
    return original
  }

  fun Psbt.spentOutPoints() = inputs.map { it.outpoint }.toSet()

  /** The outpoint of [tx]'s output that pays this wallet. */
  fun TestWallet.changeOf(tx: Transaction): BdkOutPoint {
    val vout = tx.output().indexOfFirst { bdkWallet.isMine(it.scriptPubkey) }
    check(vout >= 0) { "Transaction has no change output" }
    return BdkOutPoint(txid = tx.computeTxid().toString(), vout = vout.toUInt())
  }

  fun BdkOutPoint.asTxIn() = BdkTxIn(outpoint = this, sequence = 0u, witness = emptyList())

  beforeTest {
    frozenOutPointsReader.reset()
  }

  context("automatic coin selection") {
    test("send all leaves frozen coins out") {
      val wallet = buildWallet(50_000, 50_000, 50_000)
      frozenOutPointsReader.freeze(wallet.coins[2])

      val psbt = wallet.spendingWallet.send(SendAll).getOrThrow()

      psbt.spentOutPoints().shouldBe(setOf(wallet.coins[0], wallet.coins[1]))
    }

    test("exact amount send picks only unfrozen coins") {
      val wallet = buildWallet(50_000, 50_000, 50_000)
      frozenOutPointsReader.freeze(wallet.coins[0], wallet.coins[2])

      val psbt = wallet.spendingWallet.send(ExactAmount(BitcoinMoney.sats(30_000))).getOrThrow()

      psbt.spentOutPoints().shouldBe(setOf(wallet.coins[1]))
    }

    test("an amount above the unfrozen balance is insufficient funds") {
      val wallet = buildWallet(50_000, 50_000, 50_000)
      frozenOutPointsReader.freeze(wallet.coins[2])

      wallet.spendingWallet.send(ExactAmount(BitcoinMoney.sats(120_000)))
        .shouldBeErrOfType<BdkError.InsufficientFunds>()
    }

    test("preselected inputs are topped up with unfrozen coins only") {
      val wallet = buildWallet(50_000, 50_000, 50_000)
      frozenOutPointsReader.freeze(wallet.coins[2])

      val psbt = wallet.spendingWallet.send(
        amount = ExactAmount(BitcoinMoney.sats(80_000)),
        strategy = CoinSelectionStrategy.Preselected(setOf(wallet.coins[0].asTxIn()))
      ).getOrThrow()

      psbt.spentOutPoints().shouldBe(setOf(wallet.coins[0], wallet.coins[1]))
    }

    test("preselected frozen input is rejected") {
      val wallet = buildWallet(50_000, 50_000)
      frozenOutPointsReader.freeze(wallet.coins[0])

      wallet.spendingWallet.send(
        amount = ExactAmount(BitcoinMoney.sats(10_000)),
        strategy = CoinSelectionStrategy.Preselected(setOf(wallet.coins[0].asTxIn()))
      ).shouldBeErrOfType<SpendingWalletV2Error.FrozenUtxosSpent>().frozenInputCount.shouldBe(1)
    }

    test("legacy createPsbt used by fee estimation leaves frozen coins out") {
      val wallet = buildWallet(50_000, 50_000)
      frozenOutPointsReader.freeze(wallet.coins[1])

      val psbt = wallet.spendingWallet.createPsbt(
        recipientAddress = externalAddress,
        amount = SendAll,
        feePolicy = FeePolicy.MinRelayRate
      ).getOrThrow()

      psbt.spentOutPoints().shouldBe(setOf(wallet.coins[0]))
    }

    test("send fails closed when freeze states can't be read") {
      val wallet = buildWallet(50_000)
      frozenOutPointsReader.result = Err(DbQueryError(cause = RuntimeException("db")))

      wallet.spendingWallet.send(SendAll)
        .shouldBeErrOfType<SpendingWalletV2Error.FrozenUtxosUnavailable>()
    }

    // As when a sync adds an already frozen coin after the unspendable list was taken: the first
    // read sees nothing frozen, so BDK may pick the coin, and the check on the built transaction
    // then sees it frozen.
    fun readerFrozenFromSecondRead(): FrozenOutPointsReader {
      var reads = 0
      return object : FrozenOutPointsReader {
        override fun frozenOutPointsUpdates() = frozenOutPointsReader.frozenOutPointsUpdates()

        override suspend fun frozenOutPoints(): Result<Set<BdkOutPoint>, Error> =
          if (reads++ == 0) Ok(emptySet()) else frozenOutPointsReader.frozenOutPoints()
      }
    }

    test("send rejects a frozen coin that wasn't excluded when it was built") {
      val wallet = buildWallet(50_000, 50_000, reader = readerFrozenFromSecondRead())
      frozenOutPointsReader.freeze(wallet.coins[1])

      wallet.spendingWallet.send(SendAll)
        .shouldBeErr(SpendingWalletV2Error.FrozenUtxosSpent(frozenInputCount = 1))
    }

    test("legacy createPsbt rejects a frozen coin that wasn't excluded when it was built") {
      val wallet = buildWallet(50_000, 50_000, reader = readerFrozenFromSecondRead())
      frozenOutPointsReader.freeze(wallet.coins[0])

      wallet.spendingWallet.createPsbt(
        recipientAddress = externalAddress,
        amount = SendAll,
        feePolicy = FeePolicy.MinRelayRate
      ).shouldBeErr(SpendingWalletV2Error.FrozenUtxosSpent(frozenInputCount = 1))
    }

    test("send fails closed when freeze states can't be read after it was built") {
      val wallet = buildWallet(50_000, reader = readerFrozenFromSecondRead())
      frozenOutPointsReader.result = Err(DbQueryError(cause = RuntimeException("db")))

      wallet.spendingWallet.send(SendAll)
        .shouldBeErrOfType<SpendingWalletV2Error.FrozenUtxosUnavailable>()
    }
  }

  context("a frozen outpoint BDK can't parse") {
    val malformed = BdkOutPoint(txid = "not-a-txid", vout = 0u)

    test("is ignored by a send, which still leaves valid frozen coins out") {
      val wallet = buildWallet(50_000, 50_000)
      frozenOutPointsReader.freeze(malformed, wallet.coins[1])

      wallet.spendingWallet.send(SendAll).getOrThrow()
        .spentOutPoints().shouldBe(setOf(wallet.coins[0]))
    }

    test("is ignored by a fee estimate") {
      val wallet = buildWallet(50_000)
      frozenOutPointsReader.freeze(malformed)

      wallet.spendingWallet.createPsbt(
        recipientAddress = externalAddress,
        amount = SendAll,
        feePolicy = FeePolicy.MinRelayRate
      ).getOrThrow().spentOutPoints().shouldBe(setOf(wallet.coins[0]))
    }

    test("is ignored by CPFP and consolidation") {
      val wallet = buildWallet(50_000, 50_000)
      frozenOutPointsReader.freeze(malformed)

      wallet.spendingWallet.createSignedPsbt(
        PsbtConstructionMethod.Cpfp(
          utxoOutpoint = wallet.coins[0],
          recipientAddress = externalAddress,
          feePolicy = feePolicy
        )
      ).shouldBeOk()
      wallet.spendingWallet.createSignedPsbt(
        PsbtConstructionMethod.DrainAllFromUtxos(
          recipientAddress = externalAddress,
          feePolicy = feePolicy,
          utxos = wallet.coins.map { it.asUtxo() }.toSet()
        )
      ).shouldBeOk()
    }
  }

  context("flows that move every coin") {
    test("include frozen sweeps every coin") {
      val wallet = buildWallet(50_000, 50_000)
      frozenOutPointsReader.freeze(wallet.coins[1])

      val psbt = wallet.spendingWallet.createPsbt(
        recipientAddress = externalAddress,
        amount = SendAll,
        feePolicy = feePolicy,
        coinSelectionStrategy = CoinSelectionStrategy.IncludeFrozen
      ).getOrThrow()

      psbt.spentOutPoints().shouldBe(wallet.coins.toSet())
    }

    test("include frozen doesn't read freeze states") {
      val wallet = buildWallet(50_000)
      frozenOutPointsReader.result = Err(DbQueryError(cause = RuntimeException("db")))

      wallet.spendingWallet.send(SendAll, CoinSelectionStrategy.IncludeFrozen).shouldBeOk()
    }

    test("a migration consolidation drains frozen coins") {
      val wallet = buildWallet(50_000, 50_000)
      frozenOutPointsReader.freeze(wallet.coins[1])

      val psbt = wallet.spendingWallet.createSignedPsbt(
        PsbtConstructionMethod.DrainAllFromUtxos(
          recipientAddress = externalAddress,
          feePolicy = feePolicy,
          utxos = wallet.coins.map { it.asUtxo() }.toSet(),
          includeFrozen = true
        )
      ).getOrThrow()

      psbt.spentOutPoints().shouldBe(wallet.coins.toSet())
    }

    test("balance counts as spendable when every coin is frozen") {
      val wallet = buildWallet(50_000)
      frozenOutPointsReader.freeze(wallet.coins[0])

      wallet.spendingWallet.isBalanceSpendable().shouldBeOk(true)
    }
  }

  context("builds that name their inputs") {
    test("manual selection of a frozen coin is rejected") {
      val wallet = buildWallet(50_000, 50_000)
      frozenOutPointsReader.freeze(wallet.coins[1])

      wallet.spendingWallet.send(
        amount = SendAll,
        strategy = CoinSelectionStrategy.ManuallySelected(wallet.coins.toSet())
      ).shouldBeErrOfType<SpendingWalletV2Error.FrozenUtxosSpent>().frozenInputCount.shouldBe(1)
    }

    test("manual selection that includes frozen coins spends a frozen coin") {
      val wallet = buildWallet(50_000, 50_000)
      frozenOutPointsReader.freeze(wallet.coins[1])

      wallet.spendingWallet.send(
        amount = SendAll,
        strategy = CoinSelectionStrategy.ManuallySelected(setOf(wallet.coins[1]), includeFrozen = true)
      ).getOrThrow().spentOutPoints().shouldBe(setOf(wallet.coins[1]))
    }

    test("manual selection of unfrozen coins builds") {
      val wallet = buildWallet(50_000, 50_000)
      frozenOutPointsReader.freeze(wallet.coins[1])

      wallet.spendingWallet.send(
        amount = SendAll,
        strategy = CoinSelectionStrategy.ManuallySelected(setOf(wallet.coins[0]))
      ).getOrThrow().spentOutPoints().shouldBe(setOf(wallet.coins[0]))
    }

    test("consolidating a frozen coin is rejected") {
      val wallet = buildWallet(50_000, 50_000)
      frozenOutPointsReader.freeze(wallet.coins[0])

      wallet.spendingWallet.createSignedPsbt(
        PsbtConstructionMethod.DrainAllFromUtxos(
          recipientAddress = externalAddress,
          feePolicy = feePolicy,
          utxos = wallet.coins.map { it.asUtxo() }.toSet()
        )
      ).shouldBeErrOfType<SpendingWalletV2Error.FrozenUtxosSpent>()
    }

    test("CPFP of a frozen coin is rejected") {
      val wallet = buildWallet(50_000)
      frozenOutPointsReader.freeze(wallet.coins[0])

      wallet.spendingWallet.createSignedPsbt(
        PsbtConstructionMethod.Cpfp(
          utxoOutpoint = wallet.coins[0],
          recipientAddress = externalAddress,
          feePolicy = feePolicy
        )
      ).shouldBeErrOfType<SpendingWalletV2Error.FrozenUtxosSpent>()
    }
  }

  context("fee bumps") {
    test("a fee bump that would add a frozen coin is rejected") {
      val wallet = buildWallet(50_000, 50_000)
      frozenOutPointsReader.freeze(wallet.coins[1])
      val original = wallet.pay(ExactAmount(BitcoinMoney.sats(45_000)))

      // The original's change can't cover this rate, so BDK adds the only other coin.
      wallet.spendingWallet.createSignedPsbt(
        PsbtConstructionMethod.FeeBump(original.computeTxid().toString(), FeeRate(50f))
      ).shouldBeErrOfType<SpendingWalletV2Error.FrozenUtxosSpent>().frozenInputCount.shouldBe(1)
    }

    test("a fee bump can add a coin once it's unfrozen") {
      val wallet = buildWallet(50_000, 50_000)
      frozenOutPointsReader.freeze(wallet.coins[1])
      val original = wallet.pay(ExactAmount(BitcoinMoney.sats(45_000)))
      frozenOutPointsReader.reset()

      val replacement = wallet.spendingWallet.createSignedPsbt(
        PsbtConstructionMethod.FeeBump(original.computeTxid().toString(), FeeRate(50f))
      ).getOrThrow()

      replacement.spentOutPoints().shouldContain(wallet.coins[1])
    }

    test("a fee bump may still spend a frozen coin the original already spends") {
      val wallet = buildWallet(50_000, 50_000)
      frozenOutPointsReader.freeze(wallet.coins[1])
      val original = wallet.pay(ExactAmount(BitcoinMoney.sats(45_000)))
      frozenOutPointsReader.freeze(wallet.coins[0], wallet.coins[1])

      // The original's change covers this rate, so the replacement spends the same coin.
      val replacement = wallet.spendingWallet.createSignedPsbt(
        PsbtConstructionMethod.FeeBump(original.computeTxid().toString(), FeeRate(5f))
      ).getOrThrow()

      replacement.spentOutPoints().shouldBe(setOf(wallet.coins[0]))
    }

    test("a fee bump that would replace a frozen change output is rejected") {
      val wallet = buildWallet(50_000)
      val original = wallet.pay(ExactAmount(BitcoinMoney.sats(20_000)))
      frozenOutPointsReader.freeze(wallet.changeOf(original))

      wallet.spendingWallet.createSignedPsbt(
        PsbtConstructionMethod.FeeBump(original.computeTxid().toString(), FeeRate(5f))
      ).shouldBeErrOfType<SpendingWalletV2Error.FrozenOutputsReplaced>().frozenOutputCount.shouldBe(1)
    }

    test("a fee bump that would evict a descendant's frozen output is rejected") {
      val wallet = buildWallet(50_000)
      val original = wallet.pay(ExactAmount(BitcoinMoney.sats(10_000)))
      // The only coin left is the original's change, so this payment spends it.
      val child = wallet.pay(ExactAmount(BitcoinMoney.sats(10_000)))
      frozenOutPointsReader.freeze(wallet.changeOf(child))

      wallet.spendingWallet.createSignedPsbt(
        PsbtConstructionMethod.FeeBump(original.computeTxid().toString(), FeeRate(5f))
      ).shouldBeErrOfType<SpendingWalletV2Error.FrozenOutputsReplaced>().frozenOutputCount.shouldBe(1)
    }

    test("a freeze on an output the original doesn't have doesn't block a fee bump") {
      val wallet = buildWallet(50_000)
      val original = wallet.pay(ExactAmount(BitcoinMoney.sats(20_000)))
      frozenOutPointsReader.freeze(BdkOutPoint(txid = original.computeTxid().toString(), vout = 999u))

      wallet.spendingWallet.createSignedPsbt(
        PsbtConstructionMethod.FeeBump(original.computeTxid().toString(), FeeRate(5f))
      ).getOrThrow()
    }

    test("a freeze on an already spent output doesn't block a fee bump") {
      val wallet = buildWallet(50_000)
      val original = wallet.pay(ExactAmount(BitcoinMoney.sats(10_000)))
      // The only coin left is the original's change, so this payment spends it.
      wallet.pay(ExactAmount(BitcoinMoney.sats(10_000)))
      frozenOutPointsReader.freeze(wallet.changeOf(original))

      wallet.spendingWallet.createSignedPsbt(
        PsbtConstructionMethod.FeeBump(original.computeTxid().toString(), FeeRate(5f))
      ).getOrThrow()
    }

    test("a fee bump with drain shrinks the output and leaves frozen coins out") {
      val wallet = buildWallet(50_000, 50_000)
      frozenOutPointsReader.freeze(wallet.coins[1])
      val original = wallet.pay(SendAll)

      val replacement = wallet.spendingWallet.createSignedPsbt(
        PsbtConstructionMethod.FeeBumpWithDrain(
          txid = original.computeTxid().toString(),
          feeRate = FeeRate(10f),
          drainToScript = BdkScriptMock(externalScript.toUByteArray().toList())
        )
      ).getOrThrow()

      replacement.spentOutPoints().shouldBe(setOf(wallet.coins[0]))
      replacement.spentOutPoints().shouldNotContain(wallet.coins[1])
    }
  }

  context("freezes read from the database") {
    val sqlDriver = inMemorySqlDriver()
    val accountService = AccountServiceFake()
    val coinControlFeatureFlag = CoinControlFeatureFlag(FeatureFlagDaoFake())
    lateinit var dao: WalletMetadataDao
    lateinit var reader: FrozenOutPointsReaderImpl

    /** Freezes [outPoints] in the database, where the real reader would find them. */
    suspend fun freezeInDatabase(vararg outPoints: BdkOutPoint) {
      dao.setFreezeStates(
        WalletMetadataAccountId.fromAccountId(FullAccountMock.accountId),
        outPoints.map {
          UtxoFreezeState(
            outPoint = WalletUtxoOutPoint(BitcoinTransactionId(it.txid), it.vout),
            isFrozen = true,
            updatedAt = Instant.fromEpochSeconds(1_700_000_000)
          )
        }.toSet()
      ).shouldBeOk()
    }

    beforeTest {
      dao = WalletMetadataDaoImpl(BitkeyDatabaseProviderImpl(sqlDriver.factory))
      reader = FrozenOutPointsReaderImpl(accountService, dao, coinControlFeatureFlag)
      accountService.setActiveAccount(FullAccountMock)
      coinControlFeatureFlag.setFlagValue(false)
    }

    test("default selection spends frozen coins while coin control is off") {
      val wallet = buildWallet(50_000, 50_000, reader = reader)
      freezeInDatabase(*wallet.coins.toTypedArray())

      wallet.spendingWallet.send(SendAll).getOrThrow()
        .spentOutPoints().shouldBe(wallet.coins.toSet())
    }

    test("the same freezes take effect once coin control is on") {
      val wallet = buildWallet(50_000, 50_000, reader = reader)
      freezeInDatabase(wallet.coins[1])
      coinControlFeatureFlag.setFlagValue(true)

      wallet.spendingWallet.send(SendAll).getOrThrow()
        .spentOutPoints().shouldBe(setOf(wallet.coins[0]))
    }

    test("an uppercase frozen txid still keeps the coin out once coin control is on") {
      val wallet = buildWallet(50_000, 50_000, reader = reader)
      val frozenCoin = wallet.coins[1]
      freezeInDatabase(frozenCoin.copy(txid = frozenCoin.txid.uppercase()))
      coinControlFeatureFlag.setFlagValue(true)

      wallet.spendingWallet.send(SendAll).getOrThrow()
        .spentOutPoints().shouldBe(setOf(wallet.coins[0]))
      wallet.spendingWallet.createSignedPsbt(
        PsbtConstructionMethod.Cpfp(
          utxoOutpoint = frozenCoin,
          recipientAddress = externalAddress,
          feePolicy = feePolicy
        )
      ).shouldBeErrOfType<SpendingWalletV2Error.FrozenUtxosSpent>()
    }

    test("a failed account lookup fails the send once coin control is on") {
      val wallet = buildWallet(50_000, 50_000, reader = reader)
      freezeInDatabase(wallet.coins[1])
      coinControlFeatureFlag.setFlagValue(true)
      accountService.accountState.value = Err(DbQueryError(cause = RuntimeException("db")))

      wallet.spendingWallet.send(SendAll)
        .shouldBeErrOfType<SpendingWalletV2Error.FrozenUtxosUnavailable>()
    }

    test("a fee bump may add a frozen coin while coin control is off") {
      val wallet = buildWallet(50_000, 50_000, reader = reader)
      val original = wallet.pay(ExactAmount(BitcoinMoney.sats(45_000)))
      freezeInDatabase(wallet.coins[1])

      wallet.spendingWallet.createSignedPsbt(
        PsbtConstructionMethod.FeeBump(original.computeTxid().toString(), FeeRate(50f))
      ).getOrThrow().spentOutPoints().shouldContain(wallet.coins[1])
    }

    test("CPFP may spend a frozen coin while coin control is off") {
      val wallet = buildWallet(50_000, reader = reader)
      freezeInDatabase(wallet.coins[0])

      wallet.spendingWallet.createSignedPsbt(
        PsbtConstructionMethod.Cpfp(
          utxoOutpoint = wallet.coins[0],
          recipientAddress = externalAddress,
          feePolicy = feePolicy
        )
      ).getOrThrow().spentOutPoints().shouldBe(setOf(wallet.coins[0]))
    }

    test("the balance shows no frozen amount while coin control is off") {
      freezeInDatabase(BdkOutPointMock)
      val transactionsData = TransactionsDataMock.copy(
        utxos = Utxos(confirmed = setOf(BdkUtxoMock), unconfirmed = emptySet())
      )

      transactionsData.unfrozenBalance(reader.frozenOutPoints().getOrThrow())
        .frozen.shouldBe(BitcoinMoney.zero())
    }
  }
})

private const val CONFIRMATION_HEIGHT = 100u

private fun BdkOutPoint.asUtxo() =
  BdkUtxo(outPoint = this, txOut = BdkTxOut(value = 0u, scriptPubkey = BdkScriptMock()), isSpent = false)

/** Keeps the wallet's aggregate changeset in memory, so a test can add confirmed transactions. */
private class InMemoryPersistence : Persistence {
  private var aggregate = ChangeSet()

  override fun initialize(): ChangeSet = aggregate

  override fun persist(changeset: ChangeSet) {
    aggregate = ChangeSet.fromMerge(aggregate, changeset)
  }
}

private object FrozenTestMapper : BdkTransactionMapperV2 {
  override suspend fun createTransaction(
    txDetails: uniffi.bdk.TxDetails,
    wallet: BdkV2Wallet,
    networkType: BitcoinNetworkType,
  ) = error("Not used in these tests")

  // The coinbase maturity check reads the wallet's UTXOs when a build names its inputs.
  override fun createUtxo(
    localOutput: uniffi.bdk.LocalOutput,
    isCoinbase: Boolean,
  ) = BdkUtxo(
    outPoint = BdkOutPoint(txid = localOutput.outpoint.txid.toString(), vout = localOutput.outpoint.vout),
    txOut = localOutput.txout.toBdkTxOut(),
    isSpent = localOutput.isSpent,
    isCoinbase = isCoinbase,
    confirmationHeight = (localOutput.chainPosition as? uniffi.bdk.ChainPosition.Confirmed)
      ?.confirmationBlockTime?.blockId?.height?.toLong()
  )
}
