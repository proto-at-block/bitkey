package build.wallet.inheritance

import build.wallet.bitcoin.AppPrivateKeyDaoFake
import build.wallet.bitcoin.address.BitcoinAddressServiceFake
import build.wallet.bitcoin.address.bitcoinAddressP2WPKH
import build.wallet.bitcoin.address.someBitcoinAddress
import build.wallet.bitcoin.descriptor.BitcoinMultiSigDescriptorBuilderMock
import build.wallet.bitcoin.fees.BitcoinFeeRateEstimatorMock
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitcoin.transactions.PsbtMock
import build.wallet.bitcoin.wallet.SpendingWallet
import build.wallet.bitcoin.wallet.SpendingWalletFake
import build.wallet.bitcoin.wallet.SpendingWalletProviderMock
import build.wallet.bitcoin.wallet.SpendingWalletV2ProviderMock
import build.wallet.bitkey.inheritance.*
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.bitkey.keybox.withNewSpendingKeyset
import build.wallet.bitkey.spending.PrivateSpendingKeysetMock
import build.wallet.chaincode.delegation.ChaincodeDelegationTweakServiceFake
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.FeatureFlagValue.BooleanFlag
import build.wallet.feature.flags.Bdk2FeatureFlag
import build.wallet.recovery.DescriptorBackupServiceFake
import build.wallet.relationships.RelationshipsCryptoFake
import build.wallet.relationships.RelationshipsKeysDaoFake
import build.wallet.relationships.RelationshipsKeysRepository
import build.wallet.testing.shouldBeOk
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe

class InheritanceTransactionFactoryTests : FunSpec({
  val addressService = BitcoinAddressServiceFake()
  val appPrivateKeyDao = AppPrivateKeyDaoFake()
  val relationshipsCrypto = RelationshipsCryptoFake(appPrivateKeyDao = appPrivateKeyDao)
  val relationshipsKeysRepository =
    RelationshipsKeysRepository(relationshipsCrypto, RelationshipsKeysDaoFake())
  val spendingWallet = object : SpendingWallet by SpendingWalletFake() {
    var psbtResult: Result<Psbt, Throwable> = Ok(PsbtMock)
    var syncCalls = 0
    var fullScanCalls = 0

    override suspend fun sync(): Result<Unit, Error> {
      syncCalls += 1
      return Ok(Unit)
    }

    override suspend fun fullScan(): Result<Unit, Error> {
      fullScanCalls += 1
      return Ok(Unit)
    }

    override suspend fun createSignedPsbt(
      constructionType: SpendingWallet.PsbtConstructionMethod,
    ): Result<Psbt, Throwable> {
      return psbtResult
    }
  }
  val spendingWalletProvider = SpendingWalletProviderMock()
  val spendingWalletV2Provider = SpendingWalletV2ProviderMock()
  val featureFlagDao = FeatureFlagDaoFake()
  val bdk2FeatureFlag = Bdk2FeatureFlag(featureFlagDao)
  val chaincodeDelegationTweakService = ChaincodeDelegationTweakServiceFake()
  val descriptorBackupService = DescriptorBackupServiceFake()
  val inheritanceCryptoFake = InheritanceCryptoFake(
    inheritanceMaterial = Ok(InheritanceMaterial(emptyList()))
  )
  val factory = InheritanceTransactionFactoryImpl(
    bitcoinAddressService = addressService,
    bitcoinFeeRateEstimator = BitcoinFeeRateEstimatorMock(),
    descriptorBuilder = BitcoinMultiSigDescriptorBuilderMock(),
    relationshipsKeysRepository = relationshipsKeysRepository,
    inheritanceCrypto = inheritanceCryptoFake,
    spendingWalletProvider = spendingWalletProvider,
    spendingWalletV2Provider = spendingWalletV2Provider,
    bdk2FeatureFlag = bdk2FeatureFlag,
    chaincodeDelegationTweakService = chaincodeDelegationTweakService,
    descriptorBackupService = descriptorBackupService
  )

  beforeTest {
    spendingWallet.syncCalls = 0
    spendingWallet.fullScanCalls = 0
    chaincodeDelegationTweakService.reset()
    spendingWalletV2Provider.reset()
    spendingWalletV2Provider.walletResult = Err(Throwable("BDK2 wallet not expected"))
    featureFlagDao.reset()
    bdk2FeatureFlag.initializeFromDao()
    descriptorBackupService.reset()

    inheritanceCryptoFake.inheritanceMaterialPackageResult = Ok(
      DecryptInheritanceMaterialPackageOutput(
        inheritanceKeyset = InheritanceKeysetFake,
        descriptor = "fake-descriptor",
        serverRootXpub = "fake-sealed-server-root-xpub"
      )
    )
  }

  test("Create full balance transaction w/ no sealed descriptor") {
    addressService.result = Ok(someBitcoinAddress)
    spendingWallet.psbtResult = Ok(PsbtMock)
    spendingWalletProvider.walletResult = Ok(spendingWallet)

    inheritanceCryptoFake.inheritanceMaterialPackageResult = Ok(
      DecryptInheritanceMaterialPackageOutput(
        inheritanceKeyset = InheritanceKeysetFake,
        descriptor = null,
        serverRootXpub = null
      )
    )

    val result = factory.createFullBalanceTransaction(
      account = FullAccountMock,
      claim = BeneficiaryLockedClaimNoSealedDescriptorFake
    )

    result.isOk.shouldBeTrue()
    result.getOrThrow().run {
      claim.shouldBe(BeneficiaryLockedClaimNoSealedDescriptorFake)
      psbt.shouldBe(PsbtMock)
      inheritanceWallet.shouldBe(spendingWallet)
      recipientAddress.shouldBe(someBitcoinAddress)
    }
  }

  test("Create full balance transaction w/ both descriptors") {
    addressService.result = Ok(someBitcoinAddress)
    spendingWallet.psbtResult = Ok(PsbtMock)
    spendingWalletProvider.walletResult = Ok(spendingWallet)

    val result = factory.createFullBalanceTransaction(
      account = FullAccountMock,
      claim = BeneficiaryLockedClaimBothDescriptorsFake
    )

    inheritanceCryptoFake.inheritanceMaterialPackageResult = Ok(
      DecryptInheritanceMaterialPackageOutput(
        inheritanceKeyset = InheritanceKeysetFake,
        descriptor = "fake-descriptor",
        serverRootXpub = "fake-sealed-server-root-xpub"
      )
    )

    result.isOk.shouldBeTrue()
    result.getOrThrow().run {
      claim.shouldBe(BeneficiaryLockedClaimBothDescriptorsFake)
      psbt.shouldBe(PsbtMock.copy(base64 = "delegated-base-64"))
      inheritanceWallet.shouldBe(spendingWallet)
      recipientAddress.shouldBe(someBitcoinAddress)
    }
  }

  test("Create full balance transaction w/ no plaintext descriptor") {
    addressService.result = Ok(someBitcoinAddress)
    spendingWallet.psbtResult = Ok(PsbtMock)
    spendingWalletProvider.walletResult = Ok(spendingWallet)

    val result = factory.createFullBalanceTransaction(
      account = FullAccountMock,
      claim = BeneficiaryLockedClaimNoPlaintextDescriptorFake
    )

    result.isOk.shouldBeTrue()
    result.getOrThrow().run {
      claim.shouldBe(BeneficiaryLockedClaimNoPlaintextDescriptorFake)
      psbt.shouldBe(PsbtMock.copy(base64 = "delegated-base-64"))
      inheritanceWallet.shouldBe(spendingWallet)
      recipientAddress.shouldBe(someBitcoinAddress)
    }
  }

  test("Uses BDK2 wallet when BDK2 is enabled") {
    bdk2FeatureFlag.setFlagValue(BooleanFlag(true))
    bdk2FeatureFlag.initializeFromDao()
    addressService.result = Ok(someBitcoinAddress)
    spendingWallet.psbtResult = Ok(PsbtMock)
    spendingWalletProvider.walletResult = Err(Throwable("Legacy wallet not expected"))
    spendingWalletV2Provider.walletResult = Ok(spendingWallet)

    val result = factory.createFullBalanceTransaction(
      account = FullAccountMock,
      claim = BeneficiaryLockedClaimBothDescriptorsFake
    )

    result.shouldBeOk().inheritanceWallet.shouldBe(spendingWallet)
    spendingWalletV2Provider.requestedDescriptors.value.shouldHaveSize(1)
  }

  test("Uses legacy wallet when BDK2 is disabled") {
    addressService.result = Ok(someBitcoinAddress)
    spendingWallet.psbtResult = Ok(PsbtMock)
    spendingWalletProvider.walletResult = Ok(spendingWallet)

    val result = factory.createFullBalanceTransaction(
      account = FullAccountMock,
      claim = BeneficiaryLockedClaimBothDescriptorsFake
    )

    result.shouldBeOk().inheritanceWallet.shouldBe(spendingWallet)
    spendingWalletV2Provider.requestedDescriptors.value.shouldBeEmpty()
  }

  test("Full scans the claim wallet on every attempt") {
    addressService.result = Ok(someBitcoinAddress)
    spendingWallet.psbtResult = Ok(PsbtMock)
    spendingWalletProvider.walletResult = Ok(spendingWallet)

    repeat(2) {
      factory.createFullBalanceTransaction(
        account = FullAccountMock,
        claim = BeneficiaryLockedClaimBothDescriptorsFake
      ).shouldBeOk()
    }

    spendingWallet.fullScanCalls.shouldBe(2)
    spendingWallet.syncCalls.shouldBe(0)
  }

  test("Failed Psbt fails transaction") {
    addressService.result = Ok(someBitcoinAddress)
    spendingWallet.psbtResult = Err(Throwable("Failed to create Psbt"))
    spendingWalletProvider.walletResult = Ok(spendingWallet)

    val result = factory.createFullBalanceTransaction(
      account = FullAccountMock,
      claim = BeneficiaryLockedClaimBothDescriptorsFake
    )

    result.isErr.shouldBeTrue()
    result.error.message.shouldBe("Failed to create Psbt")
  }

  test("Failed Wallet Creation fails transaction") {
    addressService.result = Ok(someBitcoinAddress)
    spendingWallet.psbtResult = Ok(PsbtMock)
    spendingWalletProvider.walletResult = Err(Throwable("Failed to create Wallet"))

    val result = factory.createFullBalanceTransaction(
      account = FullAccountMock,
      claim = BeneficiaryLockedClaimBothDescriptorsFake
    )

    result.isErr.shouldBeTrue()
    result.error.message.shouldBe("Failed to create Wallet")
  }

  test("applies sweep tweaks when inheriting from private wallet to private wallet") {
    addressService.result = Ok(someBitcoinAddress)
    spendingWallet.psbtResult = Ok(PsbtMock)
    spendingWalletProvider.walletResult = Ok(spendingWallet)

    inheritanceCryptoFake.inheritanceMaterialPackageResult = Ok(
      DecryptInheritanceMaterialPackageOutput(
        inheritanceKeyset = InheritanceKeysetFake,
        descriptor = "fake-descriptor",
        serverRootXpub = "fake-sealed-server-root-xpub"
      )
    )

    val privateAccount = FullAccountMock.copy(
      keybox = FullAccountMock.keybox.withNewSpendingKeyset(PrivateSpendingKeysetMock)
    )

    val result = factory.createFullBalanceTransaction(
      account = privateAccount,
      claim = BeneficiaryLockedClaimBothDescriptorsFake
    )

    result.isOk.shouldBeTrue()
    result.getOrThrow().psbt.base64.shouldBe("sweep-tweaked-psbt")
  }

  test("applies migration tweaks when inheriting from legacy wallet to private wallet") {
    addressService.result = Ok(someBitcoinAddress)
    spendingWallet.psbtResult = Ok(PsbtMock)
    spendingWalletProvider.walletResult = Ok(spendingWallet)

    inheritanceCryptoFake.inheritanceMaterialPackageResult = Ok(
      DecryptInheritanceMaterialPackageOutput(
        inheritanceKeyset = InheritanceKeysetFake,
        descriptor = null,
        serverRootXpub = null
      )
    )

    val privateAccount = FullAccountMock.copy(
      keybox = FullAccountMock.keybox.withNewSpendingKeyset(PrivateSpendingKeysetMock)
    )

    val result = factory.createFullBalanceTransaction(
      account = privateAccount,
      claim = BeneficiaryLockedClaimNoSealedDescriptorFake
    )

    result.isOk.shouldBeTrue()
    result.getOrThrow().psbt.base64.shouldBe("migration-tweaked-psbt")
  }

  test("applies standard tweaks when inheriting from private wallet to legacy wallet") {
    addressService.result = Ok(someBitcoinAddress)
    spendingWallet.psbtResult = Ok(PsbtMock)
    spendingWalletProvider.walletResult = Ok(spendingWallet)

    inheritanceCryptoFake.inheritanceMaterialPackageResult = Ok(
      DecryptInheritanceMaterialPackageOutput(
        inheritanceKeyset = InheritanceKeysetFake,
        descriptor = "fake-descriptor",
        serverRootXpub = "fake-sealed-server-root-xpub"
      )
    )

    val result = factory.createFullBalanceTransaction(
      account = FullAccountMock,
      claim = BeneficiaryLockedClaimBothDescriptorsFake
    )

    result.isOk.shouldBeTrue()
    result.getOrThrow().psbt.base64.shouldBe("delegated-base-64")
  }

  test("applies no tweaks when inheriting from legacy wallet to legacy wallet") {
    addressService.result = Ok(someBitcoinAddress)
    spendingWallet.psbtResult = Ok(PsbtMock)
    spendingWalletProvider.walletResult = Ok(spendingWallet)

    inheritanceCryptoFake.inheritanceMaterialPackageResult = Ok(
      DecryptInheritanceMaterialPackageOutput(
        inheritanceKeyset = InheritanceKeysetFake,
        descriptor = null,
        serverRootXpub = null
      )
    )

    val result = factory.createFullBalanceTransaction(
      account = FullAccountMock,
      claim = BeneficiaryLockedClaimNoSealedDescriptorFake
    )

    result.isOk.shouldBeTrue()
    result.getOrThrow().psbt.shouldBe(PsbtMock)
  }

  test("uses Peek(0u) address index for private wallet") {
    addressService.result = Ok(someBitcoinAddress)
    spendingWallet.psbtResult = Ok(PsbtMock)
    spendingWalletProvider.walletResult = Ok(spendingWallet)

    val privateAccount = FullAccountMock.copy(
      keybox = FullAccountMock.keybox.withNewSpendingKeyset(PrivateSpendingKeysetMock)
    )

    val result = factory.createFullBalanceTransaction(
      account = privateAccount,
      claim = BeneficiaryLockedClaimBothDescriptorsFake
    )
    result.shouldBeOk().recipientAddress.shouldBe(someBitcoinAddress)
  }

  test("uses New address index for non-private wallet") {
    addressService.result = Ok(bitcoinAddressP2WPKH)
    spendingWallet.psbtResult = Ok(PsbtMock)
    spendingWalletProvider.walletResult = Ok(spendingWallet)

    val result = factory.createFullBalanceTransaction(
      account = FullAccountMock,
      claim = BeneficiaryLockedClaimBothDescriptorsFake
    )
    result.shouldBeOk().recipientAddress.shouldBe(bitcoinAddressP2WPKH)
  }
})
