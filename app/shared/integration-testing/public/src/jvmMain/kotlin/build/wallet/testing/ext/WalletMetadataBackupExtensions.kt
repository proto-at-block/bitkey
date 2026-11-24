package build.wallet.testing.ext

import build.wallet.cloud.backup.csek.SealedSsek
import build.wallet.feature.setFlagValue
import build.wallet.testing.AppTester
import com.github.michaelbull.result.getOrThrow
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

/** Turns on wallet metadata sync, which is off unless transaction notes or coin control is on. */
suspend fun AppTester.enableWalletMetadataSync() {
  transactionNotesFeatureFlag.setFlagValue(true)
}

/**
 * Runs a wallet metadata sync pass for the active account, then returns the SSEK its F8e backup
 * is sealed under.
 */
suspend fun AppTester.syncWalletMetadataBackup(): SealedSsek {
  walletMetadataServerBackupService.syncPendingBackups().getOrThrow()
  return walletMetadataBackupF8eClient
    .get(
      f8eEnvironment = initialF8eEnvironment,
      accountId = getActiveFullAccount().accountId
    ).getOrThrow()
    .shouldNotBeNull()
    .sealedSsek
}

/** The SSEK the active account's descriptor backups are sealed under on F8e. */
suspend fun AppTester.descriptorBackupSealedSsek(): SealedSsek =
  listKeysetsF8eClient
    .listKeysets(
      f8eEnvironment = initialF8eEnvironment,
      fullAccountId = getActiveFullAccount().accountId
    ).getOrThrow()
    .wrappedSsek
    .shouldNotBeNull()

/**
 * Runs a sync pass and checks that the wallet metadata backup is sealed under the same SSEK as
 * the descriptor backups. Returns that SSEK.
 */
suspend fun AppTester.verifyWalletMetadataBackupSealedUnderDescriptorSsek(): SealedSsek {
  val descriptorSsek = descriptorBackupSealedSsek()
  syncWalletMetadataBackup().shouldBe(descriptorSsek)
  return descriptorSsek
}
