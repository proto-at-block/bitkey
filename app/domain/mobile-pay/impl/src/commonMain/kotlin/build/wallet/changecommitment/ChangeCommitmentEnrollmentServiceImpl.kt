package build.wallet.changecommitment

import build.wallet.account.AccountService
import build.wallet.account.getActiveOrOnboardingAccountOrNull
import build.wallet.bitkey.account.FullAccount
import build.wallet.bitkey.keybox.Keybox
import build.wallet.chaincode.delegation.ChangeCommitmentWindow
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.ensure
import build.wallet.ensureNotNull
import build.wallet.feature.flags.ChangeCommitmentEnrollmentFeatureFlag
import build.wallet.feature.flags.ChangeCommitmentWindowSizeFeatureFlag
import build.wallet.keybox.KeyboxDao
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.coroutines.coroutineBinding
import com.github.michaelbull.result.recoverIf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

@BitkeyInject(AppScope::class)
class ChangeCommitmentEnrollmentServiceImpl(
  private val accountService: AccountService,
  private val keyboxDao: KeyboxDao,
  private val registrationService: ChangeCommitmentRegistrationService,
  private val enrollmentFeatureFlag: ChangeCommitmentEnrollmentFeatureFlag,
  private val windowSizeFeatureFlag: ChangeCommitmentWindowSizeFeatureFlag,
) : ChangeCommitmentEnrollmentService {
  override fun requiresEnrollment(keybox: Keybox): Flow<Result<Boolean, Error>> =
    enrollmentFeatureFlag.flagValue().map { flag ->
      val keyset = keybox.activeSpendingKeyset
      Ok(
        flag.value &&
          keyset.isPrivateWallet &&
          keyset.f8eSpendingKeyset.changeCommitment == null
      )
    }

  override suspend fun enroll(
    authorize: ChangeCommitmentAuthorizer,
    onProgress: (ChangeCommitmentRegistrationProgress) -> Unit,
  ): Result<Unit, Error> = coroutineBinding {
    // Dormant until server deployment, measured policy, and client integration are validated.
    if (!enrollmentFeatureFlag.flagValue().value.value) return@coroutineBinding
    val account = ensureNotNull(
      accountService.getActiveOrOnboardingAccountOrNull<FullAccount>().bind()
    ) {
      ChangeCommitmentEnrollmentError.MissingAccount
    }
    val original = account.keybox.activeSpendingKeyset
    if (!original.isPrivateWallet) return@coroutineBinding
    onProgress(ChangeCommitmentRegistrationProgress.RefreshingMetadata)
    val restored = registrationService.refresh(
      accountId = account.accountId,
      f8eEnvironment = account.config.f8eEnvironment,
      spendingKeyset = original
    ).bind()
    // A restored, verified root is authoritative. Never replace it merely because the local cache was lost.
    val enrolled = if (restored.f8eSpendingKeyset.changeCommitment != null) {
      restored
    } else {
      // A changed N affects only future registrations; it never shrinks a restored tree.
      val count = ensureNotNull(
        ChangeCommitmentWindow.configuredSize(windowSizeFeatureFlag.flagValue().value.value)
      ) {
        ChangeCommitmentEnrollmentError.ConfigurationUnavailable
      }
      registrationService.register(
        request = ChangeCommitmentRegistrationRequest(
          accountId = account.accountId,
          f8eEnvironment = account.config.f8eEnvironment,
          appAuthKey = account.keybox.activeAppKeyBundle.authKey,
          hardwareAuthKey = account.keybox.activeHwKeyBundle.authKey,
          hardwareType = account.config.hardwareType,
          spendingKeyset = restored,
          // Initial coverage does not select or reserve a BDK change index. The send
          // flow (BKW-2567) must prove the actual selected index and explicitly
          // renew coverage if needed. A server index-limit rejection is terminal.
          window = ChangeCommitmentWindow(0, count, ChangeCommitmentWindow.LEAF_VERSION)
        ),
        authorize = authorize,
        onProgress = onProgress
      ).recoverIf(
        predicate = { it is ChangeCommitmentRegistrationError.Superseded },
        transform = { (it as ChangeCommitmentRegistrationError.Superseded).authoritativeKeyset }
      ).bind()
    }
    ensure(enrolled.f8eSpendingKeyset.changeCommitment != null) {
      ChangeCommitmentRegistrationError.Mismatch
    }
    // Update only metadata and only if this remains the same active/onboarding keyset.
    // Whole-keybox writes here could resurrect a replaced keyset or stale auth keys.
    ensure(keyboxDao.updateChangeCommitmentMetadata(account.keybox.localId, enrolled).bind()) {
      ChangeCommitmentEnrollmentError.AccountChanged
    }
  }
}
