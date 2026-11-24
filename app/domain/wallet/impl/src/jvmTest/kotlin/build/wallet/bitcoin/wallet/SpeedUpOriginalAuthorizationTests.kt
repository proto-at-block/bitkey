package build.wallet.bitcoin.wallet

import build.wallet.bdk.bindings.BdkScriptMock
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
import build.wallet.bitcoin.wallet.SpendingWallet.PsbtConstructionMethod
import build.wallet.coroutines.turbine.turbines
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.flags.SpeedUpVerificationFeatureFlag
import build.wallet.feature.setFlagValue
import build.wallet.money.BitcoinMoney
import build.wallet.platform.app.AppSessionManagerFake
import build.wallet.store.KeyValueStoreFactoryFake
import build.wallet.testing.shouldBeErrOfType
import com.github.michaelbull.result.getOrThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.comparables.shouldBeLessThan
import uniffi.bdk.Address
import uniffi.bdk.Descriptor
import uniffi.bdk.DescriptorSecretKey
import uniffi.bdk.KeychainKind
import uniffi.bdk.Mnemonic
import uniffi.bdk.Network
import uniffi.bdk.Persister
import uniffi.bdk.Script
import uniffi.bdk.Transaction
import uniffi.bdk.UnconfirmedTx
import uniffi.bdk.Psbt as BdkV2Psbt
import uniffi.bdk.Wallet as BdkV2Wallet

/**
 * Speed Up only signs a replacement for an original this wallet signed, checked against a real
 * BDK2 wallet and the real verifier. It refuses an unconfirmed spend of a wallet output whose
 * witness none of the wallet's keys produced, and still signs replacements for transactions the
 * wallet signed.
 */
class SpeedUpOriginalAuthorizationTests : FunSpec({
  val network = Network.REGTEST
  val walletSyncer = BdkWalletSyncerV2Fake(turbines::create)
  val featureFlagDao = FeatureFlagDaoFake()
  val speedUpVerificationFeatureFlag = SpeedUpVerificationFeatureFlag(featureFlagDao)
  val externalScript = byteArrayOf(0x00, 0x14) + ByteArray(20) { 0x22 }
  val externalAddress = BitcoinAddress(Address.fromScript(Script(externalScript), network).toString())

  fun secretKey(mnemonic: String) =
    DescriptorSecretKey(network, Mnemonic.fromString(mnemonic), null)

  fun String.withoutWildcard() = removeSuffix("/*")

  val appKey = secretKey(
    "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
  )
  val hardwareKey = secretKey(
    "legal winner thank year wave sausage worth useful legal winner thank yellow"
  )
  val serverKey = secretKey(
    "letter advice cage absurd amount doctor acoustic avoid letter advice cage above"
  ).asPublic().toString().withoutWildcard()

  /**
   * A wallet holding the app key, and optionally the hardware key too so that it can produce
   * the genuine originals that Speed Up replaces.
   */
  fun buildWallet(withHardwareKey: Boolean = false): Pair<BdkV2Wallet, SpendingWalletV2Impl> {
    val app = appKey.toString().withoutWildcard()
    val hardware = if (withHardwareKey) hardwareKey.toString() else hardwareKey.asPublic().toString()
    fun descriptor(child: Int) =
      "wsh(sortedmulti(2,$app/$child/*,${hardware.withoutWildcard()}/$child/*,$serverKey/$child/*))"
    val persister = Persister.newInMemory()
    val bdkWallet = BdkV2Wallet(
      Descriptor(descriptor(0), network),
      Descriptor(descriptor(1), network),
      network,
      persister
    )
    val spendingWallet = SpendingWalletV2Impl(
      identifier = "original-authorization-test",
      networkType = BitcoinNetworkType.REGTEST,
      bdkWallet = bdkWallet,
      persister = persister,
      appSessionManager = AppSessionManagerFake(),
      bdkTransactionMapperV2 = UnusedTransactionMapper,
      bdkWalletSyncerV2 = walletSyncer,
      bdk2InitialSyncCompletionDao = Bdk2InitialSyncCompletionDaoImpl(KeyValueStoreFactoryFake()),
      bdk2ReservedChangeDao = Bdk2ReservedChangeDaoImpl(KeyValueStoreFactoryFake()),
      bitcoinFeeRateEstimator = BitcoinFeeRateEstimatorMock(),
      walletDescriptor = SpendingWalletDescriptor(
        identifier = "original-authorization-test",
        networkType = BitcoinNetworkType.REGTEST,
        receivingDescriptor = BitcoinDescriptor.Spending(descriptor(0)),
        changeDescriptor = BitcoinDescriptor.Spending(descriptor(1))
      ),
      feeBumpVerifier = FeeBumpVerifierImpl(),
      speedUpVerificationFeatureFlag = speedUpVerificationFeatureFlag,
      frozenOutPointsReader = FrozenOutPointsReaderFake()
    )
    return bdkWallet to spendingWallet
  }

  /** An unconfirmed deposit of 100,000 sats to the wallet's first receive address. */
  fun BdkV2Wallet.deposit(): Transaction {
    val receiveScript = peekAddress(KeychainKind.EXTERNAL, 0u).address.scriptPubkey().toBytes()
    val deposit = Transaction(
      serializeTestTransaction(
        inputs = listOf(TestTxIn(prevTxid = ByteArray(32) { 0x11 }, vout = 0, witness = emptyList())),
        outputs = listOf(TestTxOut(value = 100_000, script = receiveScript))
      )
    )
    applyUnconfirmedTxs(listOf(UnconfirmedTx(deposit, 1u)))
    return deposit
  }

  /** Signs and broadcasts, as far as the wallet can tell, a payment to an external address. */
  suspend fun SpendingWalletV2Impl.pay(
    bdkWallet: BdkV2Wallet,
    amount: BitcoinTransactionSendAmount,
  ): Transaction {
    val psbt = createSignedPsbt(
      PsbtConstructionMethod.Regular(
        recipientAddress = externalAddress,
        amount = amount,
        feePolicy = FeePolicy.Rate(FeeRate(satsPerVByte = 2f))
      )
    ).getOrThrow()
    val original = BdkV2Psbt(psbt.base64).extractTx()
    bdkWallet.applyUnconfirmedTxs(listOf(UnconfirmedTx(original, 2u)))
    return original
  }

  /**
   * Has the wallet see an unconfirmed spend of [deposit] to an external script with change back to
   * the wallet, like a normal send, but with a witness none of the wallet's keys produced. The fee
   * is about 2 sat/vB.
   */
  fun BdkV2Wallet.unsignedSpend(deposit: Transaction): Transaction {
    val changeScript = peekAddress(KeychainKind.INTERNAL, 0u).address.scriptPubkey().toBytes()
    val unsigned = Transaction(
      serializeTestTransaction(
        inputs = listOf(
          TestTxIn(
            prevTxid = deposit.computeTxid().serialize(),
            vout = 0,
            witness = listOf(byteArrayOf(0x01), byteArrayOf(0x02))
          )
        ),
        outputs = listOf(
          TestTxOut(value = 50_000, script = externalScript),
          TestTxOut(value = 49_800, script = changeScript)
        )
      )
    )
    applyUnconfirmedTxs(listOf(UnconfirmedTx(unsigned, 2u)))
    return unsigned
  }

  beforeTest {
    featureFlagDao.reset()
  }

  test("Speed Up refuses to sign a replacement for an original the wallet didn't sign") {
    val (bdkWallet, spendingWallet) = buildWallet()
    val unsigned = bdkWallet.unsignedSpend(bdkWallet.deposit())

    val result = spendingWallet.createSignedPsbt(
      PsbtConstructionMethod.FeeBump(
        txid = unsigned.computeTxid().toString(),
        feeRate = FeeRate(satsPerVByte = 10f)
      )
    )

    result.shouldBeErrOfType<FeeBumpVerificationError>()
      .reason.shouldBe(FeeBumpRejection.UnexpectedWitnessShape)
  }

  test("Speed Up skips verification while the feature flag is off") {
    speedUpVerificationFeatureFlag.setFlagValue(false)
    val (bdkWallet, spendingWallet) = buildWallet()
    val unsigned = bdkWallet.unsignedSpend(bdkWallet.deposit())

    spendingWallet.createSignedPsbt(
      PsbtConstructionMethod.FeeBump(
        txid = unsigned.computeTxid().toString(),
        feeRate = FeeRate(satsPerVByte = 10f)
      )
    ).getOrThrow()
  }

  test("Speed Up signs a replacement for a payment the wallet signed") {
    val (bdkWallet, spendingWallet) = buildWallet(withHardwareKey = true)
    bdkWallet.deposit()
    val original = spendingWallet.pay(
      bdkWallet,
      BitcoinTransactionSendAmount.ExactAmount(BitcoinMoney.sats(50_000))
    )

    val replacement = spendingWallet.createSignedPsbt(
      PsbtConstructionMethod.FeeBump(
        txid = original.computeTxid().toString(),
        feeRate = FeeRate(satsPerVByte = 10f)
      )
    ).getOrThrow()

    replacement.outputs.map { it.scriptPubkey.rawOutputScript.toHex() to it.value }
      .shouldContain(externalScript.toHex() to 50_000uL)
  }

  test("Speed Up signs a replacement that pays the fee from a sweep's only output") {
    val (bdkWallet, spendingWallet) = buildWallet(withHardwareKey = true)
    bdkWallet.deposit()
    val original = spendingWallet.pay(bdkWallet, BitcoinTransactionSendAmount.SendAll)

    val replacement = spendingWallet.createSignedPsbt(
      PsbtConstructionMethod.FeeBumpWithDrain(
        txid = original.computeTxid().toString(),
        feeRate = FeeRate(satsPerVByte = 10f),
        drainToScript = BdkScriptMock(externalScript.toUByteArray().toList())
      )
    ).getOrThrow()

    val output = replacement.outputs.single()
    output.scriptPubkey.rawOutputScript.toHex().shouldBe(externalScript.toHex())
    output.value.shouldBeLessThan(original.output().single().value.toSat())
  }
})

private object UnusedTransactionMapper : BdkTransactionMapperV2 {
  override suspend fun createTransaction(
    txDetails: uniffi.bdk.TxDetails,
    wallet: BdkV2Wallet,
    networkType: BitcoinNetworkType,
  ) = error("Not used in these tests")

  override fun createUtxo(
    localOutput: uniffi.bdk.LocalOutput,
    isCoinbase: Boolean,
  ) = error("Not used in these tests")
}

private fun List<UByte>.toHex() = joinToString("") { it.toString(16).padStart(2, '0') }

private fun ByteArray.toHex() = joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
