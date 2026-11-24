package build.wallet.recovery

import app.cash.turbine.Turbine
import bitkey.account.AccountConfigServiceFake
import build.wallet.auth.AccountAuthenticatorMock
import build.wallet.auth.AuthTokensServiceFake
import build.wallet.bitcoin.AppPrivateKeyDaoFake
import build.wallet.bitcoin.balance.BitcoinBalance
import build.wallet.bitcoin.keys.DescriptorPublicKeyMock
import build.wallet.bitcoin.wallet.SpendingWalletMock
import build.wallet.coroutines.turbine.turbines
import build.wallet.f8e.recovery.LegacyRemoteKeyset
import build.wallet.f8e.recovery.ListKeysetsF8eClientMock
import build.wallet.f8e.recovery.ListKeysetsResponse
import build.wallet.keybox.KeyboxDaoMock
import build.wallet.keybox.wallet.KeysetWalletProviderMock
import build.wallet.platform.random.UuidGeneratorFake
import build.wallet.recovery.OrphanedKeysState.OrphanedKeysFound
import build.wallet.testing.shouldBeOk
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe

class OrphanedKeyRecoveryServiceImplTests : FunSpec({
  val dpub = DescriptorPublicKeyMock(identifier = "orphaned-spending-key").dpub
  // 33-byte compressed public keys and 32-byte private keys, hex encoded.
  val globalAuthPublicKey = "02" + "11".repeat(32)
  val recoveryAuthPublicKey = "03" + "22".repeat(32)
  val authPrivateKey = "aa".repeat(32)
  val xprv = "tprv" + "x".repeat(107)
  val mnemonic = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

  val orphanedKeyDetectionService =
    OrphanedKeyDetectionServiceMock { Turbine() }.apply {
      orphanedKeysStateFlow.value = OrphanedKeysFound(
        entries = listOf(
          KeychainScanner.KeychainEntry(key = "secret-key:$dpub", value = xprv),
          KeychainScanner.KeychainEntry(key = "mnemonic:$dpub", value = mnemonic),
          KeychainScanner.KeychainEntry(key = globalAuthPublicKey, value = authPrivateKey),
          KeychainScanner.KeychainEntry(key = recoveryAuthPublicKey, value = authPrivateKey)
        )
      )
    }
  val accountAuthenticator = AccountAuthenticatorMock { Turbine() }
  val listKeysetsF8eClient =
    ListKeysetsF8eClientMock().apply {
      result = Ok(
        ListKeysetsResponse(
          keysets = listOf(
            LegacyRemoteKeyset(
              keysetId = "keyset-id",
              networkType = "SIGNET",
              appDescriptor = dpub,
              hardwareDescriptor = DescriptorPublicKeyMock(identifier = "hardware-key").dpub,
              serverDescriptor = DescriptorPublicKeyMock(identifier = "server-key").dpub
            )
          ),
          wrappedSsek = null,
          descriptorBackups = emptyList(),
          activeKeysetId = "keyset-id"
        )
      )
    }
  val watchingWallet = SpendingWalletMock(turbines::create)

  val service = OrphanedKeyRecoveryServiceImpl(
    orphanedKeyDetectionService = orphanedKeyDetectionService,
    keychainParser = KeychainParser(),
    accountAuthenticator = accountAuthenticator,
    accountConfigService = AccountConfigServiceFake(),
    listKeysetsF8eClient = listKeysetsF8eClient,
    appPrivateKeyDao = AppPrivateKeyDaoFake(),
    keyboxDao = KeyboxDaoMock(turbines::create),
    uuidGenerator = UuidGeneratorFake(),
    keysetWalletProvider = KeysetWalletProviderMock(defaultWallet = watchingWallet),
    authTokensService = AuthTokensServiceFake()
  )

  beforeTest {
    // The first key authenticates as the global key. The second key fails the global attempt and
    // then authenticates as the recovery key.
    accountAuthenticator.authResults = mutableListOf(
      accountAuthenticator.defaultAuthResult,
      accountAuthenticator.defaultErrorAuthResult,
      accountAuthenticator.defaultAuthResult
    )
    watchingWallet.reset()
    watchingWallet.balanceFlow.value = BitcoinBalance.ZeroBalance
  }

  test("discovery full scans the selected keyset's wallet before reading its balance") {
    val accounts = service.discoverRecoverableAccounts().shouldBeOk()

    accounts.shouldHaveSize(1)
    accounts.single().balance.shouldBe(BitcoinBalance.ZeroBalance)
    // A plain sync of the reused watching wallet would only check already revealed addresses.
    watchingWallet.syncCalls.awaitItem().shouldBe(SpendingWalletMock.FullScan)
  }

  test("discovery returns no balance when the full scan fails") {
    // A wallet whose scan failed never publishes a balance.
    watchingWallet.balanceFlow.value = null
    watchingWallet.fullScanResult = Err(Error("scan failed"))

    val accounts = service.discoverRecoverableAccounts().shouldBeOk()

    accounts.single().balance.shouldBe(null)
    watchingWallet.syncCalls.awaitItem().shouldBe(SpendingWalletMock.FullScan)
  }
})
