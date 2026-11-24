package build.wallet.bitcoin.wallet

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkScriptMock
import build.wallet.bdk.bindings.BdkUtxoMock
import build.wallet.bitcoin.BitcoinNetworkType
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.bdk.BdkTransactionMapperV2
import build.wallet.bitcoin.bdk.BdkWalletSyncerV2Fake
import build.wallet.bitcoin.descriptor.BitcoinDescriptor
import build.wallet.bitcoin.fees.BitcoinFeeRateEstimatorMock
import build.wallet.bitcoin.fees.FeePolicy
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.metadata.FrozenOutPointsReaderFake
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitcoin.transactions.PsbtMock
import build.wallet.bitcoin.wallet.SpendingWallet.PsbtConstructionMethod
import build.wallet.coroutines.turbine.turbines
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.flags.SpeedUpVerificationFeatureFlag
import build.wallet.money.BitcoinMoney
import build.wallet.platform.app.AppSessionManagerFake
import build.wallet.store.KeyValueStoreFactoryFake
import build.wallet.testing.shouldBeOk
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.datetime.Instant
import uniffi.bdk.Amount
import uniffi.bdk.Descriptor
import uniffi.bdk.DescriptorSecretKey
import uniffi.bdk.KeychainAndIndex
import uniffi.bdk.KeychainKind
import uniffi.bdk.Mnemonic
import uniffi.bdk.Network
import uniffi.bdk.Persister
import uniffi.bdk.Transaction
import uniffi.bdk.TxBuilder
import uniffi.bdk.UnconfirmedTx
import uniffi.bdk.Address as BdkV2Address
import uniffi.bdk.Psbt as BdkV2Psbt
import uniffi.bdk.Wallet as BdkV2Wallet

/**
 * Checks which change (internal) indices [SpendingWalletV2Impl] reserves, using a real in-memory
 * BDK2 wallet funded with an unconfirmed transaction.
 */
class SpendingWalletV2ChangeIndexTests : FunSpec({
  val walletSyncer = BdkWalletSyncerV2Fake(turbines::create)
  val keyValueStoreFactory = KeyValueStoreFactoryFake()

  // A BIP-173 test vector, valid on signet. Not one of the test wallet's addresses.
  val recipientAddress = BitcoinAddress("tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx")
  val sendAmount = BitcoinTransactionSendAmount.ExactAmount(BitcoinMoney.sats(10_000))

  lateinit var persister: Persister
  lateinit var bdkWallet: BdkV2Wallet
  lateinit var wallet: SpendingWalletV2Impl

  val secretKey = DescriptorSecretKey(Network.SIGNET, Mnemonic.fromString(TEST_MNEMONIC), null)
  fun externalDescriptor() = Descriptor.newBip84(secretKey, KeychainKind.EXTERNAL, Network.SIGNET)
  fun internalDescriptor() = Descriptor.newBip84(secretKey, KeychainKind.INTERNAL, Network.SIGNET)

  /** A wallet over [bdkWallet] that shares this test's persisted key-value state. */
  fun newSpendingWallet() =
    SpendingWalletV2Impl(
      identifier = "change-index-test-wallet",
      networkType = BitcoinNetworkType.SIGNET,
      bdkWallet = bdkWallet,
      persister = persister,
      appSessionManager = AppSessionManagerFake(),
      bdkTransactionMapperV2 = UtxoOnlyBdkTransactionMapperV2,
      bdkWalletSyncerV2 = walletSyncer,
      bdk2InitialSyncCompletionDao = Bdk2InitialSyncCompletionDaoImpl(keyValueStoreFactory),
      bdk2ReservedChangeDao = Bdk2ReservedChangeDaoImpl(keyValueStoreFactory),
      bitcoinFeeRateEstimator = BitcoinFeeRateEstimatorMock(),
      walletDescriptor = WatchingWalletDescriptor(
        identifier = "change-index-test-wallet",
        networkType = BitcoinNetworkType.SIGNET,
        receivingDescriptor = BitcoinDescriptor.Watching("receive"),
        changeDescriptor = BitcoinDescriptor.Watching("change")
      ),
      feeBumpVerifier = FeeBumpVerifierFake(),
      speedUpVerificationFeatureFlag = SpeedUpVerificationFeatureFlag(FeatureFlagDaoFake()),
      frozenOutPointsReader = FrozenOutPointsReaderFake()
    )

  fun Psbt.changeOutputs(): List<KeychainAndIndex> =
    BdkV2Psbt(base64).extractTx().output()
      .mapNotNull { bdkWallet.derivationOfSpk(it.scriptPubkey) }
      .filter { it.keychain == KeychainKind.INTERNAL }

  fun Psbt.changeIndex(): UInt = changeOutputs().single().index

  // Later broadcasts are seen later, so a replacement wins over the transaction it replaces.
  var lastSeen = 1uL

  /** Applies [psbt]'s transaction as the post-broadcast sync would. */
  fun simulateBroadcastAndSync(psbt: Psbt) {
    bdkWallet.applyUnconfirmedTxs(
      listOf(UnconfirmedTx(tx = BdkV2Psbt(psbt.base64).extractTx(), lastSeen = ++lastSeen))
    )
  }

  /** Records [psbt]'s transaction as a successful broadcast does, without a sync. */
  suspend fun recordBroadcast(psbt: Psbt) {
    wallet.recordBroadcastTransaction(psbt, broadcastTime = Instant.fromEpochSeconds((++lastSeen).toLong()))
      .shouldBeOk()
  }

  /** Broadcasts an exact-amount send with change at the first change index. */
  suspend fun broadcastSendWithChange(): Psbt {
    val psbt = wallet.createSignedPsbt(
      SpendingWallet.PsbtConstructionMethod.Regular(
        recipientAddress = recipientAddress,
        amount = sendAmount,
        feePolicy = FeePolicy.Rate(FeeRate(1f))
      )
    ).shouldBeOk()
    psbt.changeIndex().shouldBe(0u)
    recordBroadcast(psbt)
    return psbt
  }

  suspend fun createFeeBump(
    original: Psbt,
    satsPerVByte: Float,
  ): Psbt =
    wallet.createSignedPsbt(
      SpendingWallet.PsbtConstructionMethod.FeeBump(
        txid = original.id,
        feeRate = FeeRate(satsPerVByte)
      )
    ).shouldBeOk()

  beforeTest {
    lastSeen = 1uL
    walletSyncer.reset()
    keyValueStoreFactory.clear()

    persister = Persister.newInMemory()
    bdkWallet = BdkV2Wallet(
      descriptor = externalDescriptor(),
      changeDescriptor = internalDescriptor(),
      network = Network.SIGNET,
      persister = persister
    )
    bdkWallet.fundWithUnconfirmedTx(sats = 100_000uL)

    wallet = newSpendingWallet()
  }

  test("repeated createPsbt builds reuse the same change index") {
    val psbts = listOf(1f, 5f, 10f, 1f).map { satsPerVByte ->
      wallet.createPsbt(
        recipientAddress = recipientAddress,
        amount = sendAmount,
        feePolicy = FeePolicy.Rate(FeeRate(satsPerVByte)),
        coinSelectionStrategy = CoinSelectionStrategy.Default
      ).shouldBeOk()
    }

    psbts.map { it.changeIndex() }.shouldBe(listOf(0u, 0u, 0u, 0u))
  }

  test("per-priority signed PSBTs share one change index across abandoned attempts") {
    repeat(3) {
      val psbts = listOf(1f, 5f, 10f).map { satsPerVByte ->
        wallet.createSignedPsbt(
          SpendingWallet.PsbtConstructionMethod.Regular(
            recipientAddress = recipientAddress,
            amount = sendAmount,
            feePolicy = FeePolicy.Rate(FeeRate(satsPerVByte))
          )
        ).shouldBeOk()
      }

      psbts.map { psbt -> psbt.changeIndex() }.shouldBe(listOf(0u, 0u, 0u))
    }
  }

  test("broadcast change index is not reused by the next build") {
    val broadcastPsbt = wallet.createSignedPsbt(
      SpendingWallet.PsbtConstructionMethod.Regular(
        recipientAddress = recipientAddress,
        amount = sendAmount,
        feePolicy = FeePolicy.Rate(FeeRate(5f))
      )
    ).shouldBeOk()
    // A sibling PSBT at another rate that is never broadcast.
    wallet.createSignedPsbt(
      SpendingWallet.PsbtConstructionMethod.Regular(
        recipientAddress = recipientAddress,
        amount = sendAmount,
        feePolicy = FeePolicy.Rate(FeeRate(10f))
      )
    ).shouldBeOk()
    broadcastPsbt.changeIndex().shouldBe(0u)

    simulateBroadcastAndSync(broadcastPsbt)

    val nextFeeEstimate = wallet.createPsbt(
      recipientAddress = recipientAddress,
      amount = sendAmount,
      feePolicy = FeePolicy.Rate(FeeRate(5f)),
      coinSelectionStrategy = CoinSelectionStrategy.Default
    ).shouldBeOk()
    val nextSend = wallet.createSignedPsbt(
      SpendingWallet.PsbtConstructionMethod.Regular(
        recipientAddress = recipientAddress,
        amount = sendAmount,
        feePolicy = FeePolicy.Rate(FeeRate(5f))
      )
    ).shouldBeOk()

    nextFeeEstimate.changeIndex().shouldBe(1u)
    nextSend.changeIndex().shouldBe(1u)
  }

  test("recorded broadcast keeps its change index used for a send from other inputs") {
    // A sync after the broadcast fails, so nothing else tells the wallet about the transaction.
    val secondOutPoint = bdkWallet.fundWithUnconfirmedTx(sats = 100_000uL, prevTxidByte = 0x22)
    val firstOutPoint = bdkWallet.listUnspent()
      .map { BdkOutPoint(txid = it.outpoint.txid.toString(), vout = it.outpoint.vout) }
      .single { it != secondOutPoint }

    fun sendFrom(outPoint: BdkOutPoint) =
      PsbtConstructionMethod.Regular(
        recipientAddress = recipientAddress,
        amount = sendAmount,
        feePolicy = FeePolicy.Rate(FeeRate(5f)),
        coinSelectionStrategy = CoinSelectionStrategy.ManuallySelected(setOf(outPoint))
      )

    val broadcastPsbt = wallet.createSignedPsbt(sendFrom(firstOutPoint)).shouldBeOk()
    broadcastPsbt.changeIndex().shouldBe(0u)

    wallet.recordBroadcastTransaction(broadcastPsbt, broadcastTime = Instant.fromEpochSeconds(2))
      .shouldBeOk()

    wallet.createSignedPsbt(sendFrom(secondOutPoint)).shouldBeOk().changeIndex().shouldBe(1u)
  }

  test("reserved change index is not reused when the broadcast outcome is unknown") {
    val attemptedPsbt = wallet.createSignedPsbt(
      PsbtConstructionMethod.Regular(
        recipientAddress = recipientAddress,
        amount = sendAmount,
        feePolicy = FeePolicy.Rate(FeeRate(5f))
      )
    ).shouldBeOk()
    attemptedPsbt.changeIndex().shouldBe(0u)

    // The broadcast's response is lost, so the transaction is neither recorded nor synced.
    wallet.reserveChange(attemptedPsbt).shouldBeOk()

    wallet.createPsbt(
      recipientAddress = recipientAddress,
      amount = sendAmount,
      feePolicy = FeePolicy.Rate(FeeRate(5f)),
      coinSelectionStrategy = CoinSelectionStrategy.Default
    ).shouldBeOk().changeIndex().shouldBe(1u)
  }

  test("reserved change index stays reserved after the app restarts") {
    val attemptedPsbt = wallet.createSignedPsbt(
      PsbtConstructionMethod.Regular(
        recipientAddress = recipientAddress,
        amount = sendAmount,
        feePolicy = FeePolicy.Rate(FeeRate(5f))
      )
    ).shouldBeOk()
    attemptedPsbt.changeIndex().shouldBe(0u)
    wallet.reserveChange(attemptedPsbt).shouldBeOk()

    // The broadcast's response is lost, and the app restarts before a sync finds the transaction.
    bdkWallet = BdkV2Wallet.load(externalDescriptor(), internalDescriptor(), persister)
    wallet = newSpendingWallet()

    wallet.createPsbt(
      recipientAddress = recipientAddress,
      amount = sendAmount,
      feePolicy = FeePolicy.Rate(FeeRate(5f)),
      coinSelectionStrategy = CoinSelectionStrategy.Default
    ).shouldBeOk().changeIndex().shouldBe(1u)
  }

  test("releasing a build after its sibling is reserved keeps the reservation") {
    val tracker = Bdk2ChangeIndexTracker(
      walletIdentifier = "change-index-test-wallet",
      bdkWallet = bdkWallet,
      persister = persister,
      reservedChangeDao = Bdk2ReservedChangeDaoImpl(keyValueStoreFactory)
    )
    fun build() =
      TxBuilder()
        .addRecipient(
          BdkV2Address(recipientAddress.address, Network.SIGNET).scriptPubkey(),
          Amount.fromSat(10_000uL)
        )
        .finish(bdkWallet)
    fun BdkV2Psbt.toPsbt() = PsbtMock.copy(base64 = serialize())

    val sibling = build()
    tracker.release(sibling)
    // A fee estimate takes the same change index, and the sibling is published before the
    // estimate releases it.
    val estimate = build()
    estimate.toPsbt().changeIndex().shouldBe(0u)
    tracker.reserve(sibling.toPsbt()).shouldBeOk()
    tracker.release(estimate)

    build().toPsbt().changeIndex().shouldBe(1u)
  }

  test("recordBroadcastTransaction skips transactions that spend none of the wallet's coins") {
    // Another wallet pays this one, as a sweep from an old keyset would.
    val otherSecretKey =
      DescriptorSecretKey(Network.SIGNET, Mnemonic.fromString(OTHER_TEST_MNEMONIC), null)
    val otherWallet = BdkV2Wallet(
      descriptor = Descriptor.newBip84(otherSecretKey, KeychainKind.EXTERNAL, Network.SIGNET),
      changeDescriptor = Descriptor.newBip84(otherSecretKey, KeychainKind.INTERNAL, Network.SIGNET),
      network = Network.SIGNET,
      persister = Persister.newInMemory()
    )
    otherWallet.fundWithUnconfirmedTx(sats = 50_000uL, prevTxidByte = 0x33)
    val incomingPsbt = TxBuilder()
      .addRecipient(bdkWallet.peekAddress(KeychainKind.EXTERNAL, 5u).address.scriptPubkey(), Amount.fromSat(10_000uL))
      .finish(otherWallet)
    val incomingTx = incomingPsbt.extractTx()

    wallet.recordBroadcastTransaction(
      psbt = PsbtMock.copy(base64 = incomingPsbt.serialize()),
      broadcastTime = Instant.fromEpochSeconds(2)
    ).shouldBeOk()

    bdkWallet.getTx(incomingTx.computeTxid()).shouldBeNull()
  }

  test("abandoned fee bumps reuse one change index") {
    val original = broadcastSendWithChange()

    // BDK drops the original's change output, which stays used, and picks a new change index.
    listOf(5f, 10f, 20f).map { createFeeBump(original, it).changeIndex() }
      .shouldBe(listOf(1u, 1u, 1u))
  }

  test("broadcast fee bump's change and the replaced transaction's change are not reused") {
    val original = broadcastSendWithChange()
    // An abandoned speed-up attempt before the one that is broadcast.
    createFeeBump(original, 5f).changeIndex().shouldBe(1u)
    val bump = createFeeBump(original, 10f)
    bump.changeIndex().shouldBe(1u)

    recordBroadcast(bump)

    val nextFeeEstimate = wallet.createPsbt(
      recipientAddress = recipientAddress,
      amount = sendAmount,
      feePolicy = FeePolicy.Rate(FeeRate(5f)),
      coinSelectionStrategy = CoinSelectionStrategy.Default
    ).shouldBeOk()
    val nextBump = createFeeBump(bump, 20f)

    // Index 0 belongs to the replaced transaction and stays used even though it is no longer
    // canonical; index 1 belongs to the broadcast bump.
    nextFeeEstimate.changeIndex().shouldBe(2u)
    nextBump.changeIndex().shouldBe(2u)
  }

  test("fee bump change is kept reserved across restarts only once the bump is reserved") {
    val original = broadcastSendWithChange()
    createFeeBump(original, 5f).changeIndex().shouldBe(1u)

    // An abandoned speed-up leaves nothing reserved for after a restart.
    bdkWallet = BdkV2Wallet.load(externalDescriptor(), internalDescriptor(), persister)
    wallet = newSpendingWallet()
    val attemptedBump = createFeeBump(original, 10f)
    attemptedBump.changeIndex().shouldBe(1u)

    // The bump's broadcast response is lost, and the app restarts before a sync finds it.
    wallet.reserveChange(attemptedBump).shouldBeOk()
    bdkWallet = BdkV2Wallet.load(externalDescriptor(), internalDescriptor(), persister)
    wallet = newSpendingWallet()

    createFeeBump(original, 20f).changeIndex().shouldBe(2u)
  }

  test("fee bumps with drain reveal no change index") {
    val original = wallet.createSignedPsbt(
      SpendingWallet.PsbtConstructionMethod.Regular(
        recipientAddress = recipientAddress,
        amount = BitcoinTransactionSendAmount.SendAll,
        feePolicy = FeePolicy.Rate(FeeRate(1f))
      )
    ).shouldBeOk()
    recordBroadcast(original)
    val recipientScript = BdkV2Psbt(original.base64).extractTx().output().single().scriptPubkey

    wallet.createSignedPsbt(
      SpendingWallet.PsbtConstructionMethod.FeeBumpWithDrain(
        txid = original.id,
        feeRate = FeeRate(5f),
        drainToScript = BdkScriptMock(recipientScript.toBytes().map { it.toUByte() })
      )
    ).shouldBeOk().changeOutputs().shouldBeEmpty()

    bdkWallet.derivationIndex(KeychainKind.INTERNAL).shouldBeNull()
  }

  test("send-all builds reveal no change index") {
    wallet.createPsbt(
      recipientAddress = recipientAddress,
      amount = BitcoinTransactionSendAmount.SendAll,
      feePolicy = FeePolicy.Rate(FeeRate(5f)),
      coinSelectionStrategy = CoinSelectionStrategy.Default
    ).shouldBeOk().changeOutputs().shouldBeEmpty()

    bdkWallet.derivationIndex(KeychainKind.INTERNAL).shouldBeNull()
  }
})

private const val TEST_MNEMONIC =
  "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

private const val OTHER_TEST_MNEMONIC =
  "legal winner thank year wave sausage worth useful legal winner thank yellow"

/**
 * Adds an unconfirmed transaction paying [sats] to the wallet's next receive address, and returns
 * the new output. Its input spends a made-up outpoint whose txid repeats [prevTxidByte], which
 * BDK doesn't need to know about to spend the output. Use a different byte per funding so the
 * funding transactions don't conflict.
 */
private fun BdkV2Wallet.fundWithUnconfirmedTx(
  sats: ULong,
  prevTxidByte: Byte = 0x11,
): BdkOutPoint {
  val script = revealNextAddress(KeychainKind.EXTERNAL).address.scriptPubkey().toBytes()
  val rawTx = buildList<Byte> {
    addAll(le32(2)) // version
    add(1) // input count
    repeat(32) { add(prevTxidByte) } // previous txid
    addAll(le32(0)) // previous vout
    add(0) // empty scriptSig
    addAll(le32(-1)) // sequence
    add(1) // output count
    addAll(le64(sats.toLong()))
    add(script.size.toByte())
    addAll(script.toList())
    addAll(le32(0)) // locktime
  }.toByteArray()
  val tx = Transaction(rawTx)
  applyUnconfirmedTxs(listOf(UnconfirmedTx(tx = tx, lastSeen = 1uL)))
  return BdkOutPoint(txid = tx.computeTxid().toString(), vout = 0u)
}

private fun le32(value: Int): List<Byte> = List(4) { (value shr (8 * it)).toByte() }

private fun le64(value: Long): List<Byte> = List(8) { (value shr (8 * it)).toByte() }

/** Maps only UTXOs, which a manual selection reads to check coinbase maturity. */
private object UtxoOnlyBdkTransactionMapperV2 : BdkTransactionMapperV2 {
  override suspend fun createTransaction(
    txDetails: uniffi.bdk.TxDetails,
    wallet: BdkV2Wallet,
    networkType: BitcoinNetworkType,
  ) = error("Not used in these tests")

  override fun createUtxo(
    localOutput: uniffi.bdk.LocalOutput,
    isCoinbase: Boolean,
  ) = BdkUtxoMock.copy(
    outPoint = BdkOutPoint(
      txid = localOutput.outpoint.txid.toString(),
      vout = localOutput.outpoint.vout
    ),
    isCoinbase = isCoinbase
  )
}
