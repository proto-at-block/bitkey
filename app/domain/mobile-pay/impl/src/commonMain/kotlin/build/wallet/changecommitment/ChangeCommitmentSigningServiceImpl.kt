package build.wallet.changecommitment

import bitkey.verification.TxVerificationApproval
import build.wallet.account.AccountService
import build.wallet.account.AccountStatus.ActiveAccount
import build.wallet.bitcoin.AppPrivateKeyDao
import build.wallet.bitcoin.transactions.BitcoinWalletService
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitkey.account.FullAccount
import build.wallet.bitkey.f8e.ChangeCommitment
import build.wallet.bitkey.spending.SpendingKeyset
import build.wallet.chaincode.delegation.*
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.ensure
import build.wallet.ensureNotNull
import build.wallet.f8e.mobilepay.MobilePayChangeCommitmentError
import build.wallet.f8e.mobilepay.MobilePaySigningF8eClient
import build.wallet.feature.flags.ChangeCommitmentWindowSizeFeatureFlag
import build.wallet.keybox.KeyboxDao
import build.wallet.logging.LogLevel
import build.wallet.logging.logFailure
import com.github.michaelbull.result.*
import com.github.michaelbull.result.coroutines.coroutineBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

@BitkeyInject(AppScope::class)
class ChangeCommitmentSigningServiceImpl(
  private val accountService: AccountService,
  private val keyboxDao: KeyboxDao,
  private val appPrivateKeyDao: AppPrivateKeyDao,
  private val registrationService: ChangeCommitmentRegistrationService,
  private val tweakService: ChaincodeDelegationTweakService,
  private val changeCommitmentService: ChangeCommitmentService,
  private val signingClient: MobilePaySigningF8eClient,
  private val windowSizeFlag: ChangeCommitmentWindowSizeFeatureFlag,
  private val bitcoinWalletService: BitcoinWalletService,
) : ChangeCommitmentSigningService {
  // Do not queue a second send that could unexpectedly prompt for hardware after a first send.
  // Other devices can still replace the root; the bounded authoritative resync below handles that.
  private val operation = Mutex()

  override suspend fun sign(
    account: FullAccount,
    psbt: Psbt,
    grant: TxVerificationApproval?,
    authorize: ChangeCommitmentAuthorizer?,
  ): Result<Psbt, Error> = signWithBudget(account, psbt, grant, authorize, attachProofsInitially = true)

  override suspend fun signWithoutCommitment(
    account: FullAccount,
    psbt: Psbt,
    grant: TxVerificationApproval?,
  ): Result<Psbt, Error> =
    signWithBudget(account, psbt, grant, null, attachProofsInitially = false)

  private suspend fun signWithBudget(
    account: FullAccount,
    psbt: Psbt,
    grant: TxVerificationApproval?,
    authorize: ChangeCommitmentAuthorizer?,
    attachProofsInitially: Boolean,
  ): Result<Psbt, Error> {
    if (!operation.tryLock()) return Err(ChangeCommitmentRegistrationError.Busy)
    return try {
      signCurrent(account, psbt, grant, authorize, attachProofsInitially)
    } finally {
      operation.unlock()
    }
  }

  private suspend fun signCurrent(
    account: FullAccount,
    psbt: Psbt,
    grant: TxVerificationApproval?,
    authorize: ChangeCommitmentAuthorizer?,
    attachProofsInitially: Boolean,
  ): Result<Psbt, Error> = coroutineBinding {
    checkCurrent(account).bind()
    val original = account.keybox.activeSpendingKeyset
    val privateKey = ensureNotNull(
      appPrivateKeyDao.getAppSpendingPrivateKey(original.appKey)
        .mapError {
          ChaincodeDelegationError.AppSpendingPrivateKeyMissing(it, "Unable to load spending key")
        }.bind()
    ) { ChaincodeDelegationError.AppSpendingPrivateKeyMissing(null, "Missing spending key") }.key
    // The allocator has already run, including fee bumps. Never replace the transaction
    // here: only proprietary metadata changes, preserving outputs, partial signatures, and grant.
    val tweaked = tweakService.psbtWithTweaks(psbt, privateKey, original).bind()
    if (!attachProofsInitially) {
      val first = submit(account, tweaked, grant)
      if (first.isOk || !first.error.isProofRejection()) return@coroutineBinding first.bind()
    }
    val attempts = if (attachProofsInitially) 2 else 1
    val keys = ChangeCommitmentKeyset(
      original.f8eSpendingKeyset.keysetId, original.appKey.key,
      ensureNotNull(original.f8eSpendingKeyset.privateWalletRootXpub) {
        ChaincodeDelegationError.ServerRootXpubMissing(null, "Missing server root")
      }, original.hardwareKey.key
    )
    val indices = changeCommitmentService.changeOutputIndices(tweaked, keys).result.bind().indices
    var registeredOnce = false
    for (attempt in 0 until attempts) {
      checkCurrent(account).bind()
      var current = commitmentKeyset(
        account, indices, useLocal = attempt == 0 && attachProofsInitially
      ).bind()
      val active = current.f8eSpendingKeyset.changeCommitment
      if (active == null || !active.covers(indices)) {
        ensure(!registeredOnce) { ChangeCommitmentSigningError.RetryExhausted }
        val approve = ensureNotNull(authorize) { ChangeCommitmentSigningError.HardwareRequired }
        val window = replacementWindow(indices, active).bind()
        checkCurrent(account).bind()
        registeredOnce = true
        val registration = registrationService.register(
          ChangeCommitmentRegistrationRequest(
            accountId = account.accountId,
            f8eEnvironment = account.config.f8eEnvironment,
            appAuthKey = account.keybox.activeAppKeyBundle.authKey,
            hardwareType = account.config.hardwareType,
            spendingKeyset = current,
            window = window,
            hardwareAuthKey = account.keybox.activeHwKeyBundle.authKey
          ),
          authorize = approve
        )
        current = when {
          registration.isOk -> registration.value
          // Another authorized registration won the race. Prove its verified root if it covers
          // this exact transaction; never automatically ask for a second hardware approval.
          else -> when (val error = registration.error) {
            is ChangeCommitmentRegistrationError.Superseded -> error.authoritativeKeyset
            else -> Err(error).bind()
          }
        }
        persist(account, current).bind()
      }
      val commitment = ensureNotNull(current.f8eSpendingKeyset.changeCommitment) {
        ChangeCommitmentRegistrationError.Mismatch
      }
      ensure(commitment.covers(indices)) { ChangeCommitmentSigningError.RetryExhausted }
      // A covered local root may still have a cold native tree cache after app launch.
      val proved = withContext(Dispatchers.Default) {
        tweakService.psbtWithTweaksAndChangeProofs(
          psbt, privateKey, current,
          ChangeCommitmentState(
            commitment.root,
            ChangeCommitmentWindow(
              commitment.rangeStart, commitment.rangeEnd, commitment.leafVersion
            )
          )
        )
      }.bind()
      val signed = submit(account, proved, grant)
      if (signed.isOk) return@coroutineBinding signed.value
      // After normal HTTP retries, index limits, network failures and malformed details are
      // terminal. Only typed proof rejection can consume the remaining attempt with
      // authoritative metadata.
      ensure(signed.error.isProofRejection() && attempt < attempts - 1) { signed.error }
    }
    Err(ChangeCommitmentSigningError.RetryExhausted).bind()
  }

  private suspend fun commitmentKeyset(
    account: FullAccount,
    indices: List<Long>,
    useLocal: Boolean,
  ): Result<SpendingKeyset, Error> = coroutineBinding {
    val original = account.keybox.activeSpendingKeyset
    val local = original.f8eSpendingKeyset.changeCommitment
    // Native proof construction verifies a covered local root. Refresh on rejection or before
    // asking for hardware, so another device's registration can avoid an unnecessary tap.
    if (useLocal && local?.covers(indices) == true) return@coroutineBinding original
    val refreshed = registrationService.refresh(
      account.accountId, account.config.f8eEnvironment, original
    ).bind()
    if (refreshed != original) persist(account, refreshed).bind()
    refreshed
  }

  private suspend fun submit(
    account: FullAccount,
    psbt: Psbt,
    grant: TxVerificationApproval?,
  ): Result<Psbt, Error> = coroutineBinding {
    checkCurrent(account).bind()
    // F8e publishes the transaction when it signs it, so reserve its change first: if the app
    // never learns the outcome, the next send must not reuse that change address. Reserving here
    // rather than earlier means a failure before the request costs no change index.
    bitcoinWalletService.spendingWallet().value
      ?.reserveChange(psbt = psbt)
      ?.logFailure(logLevel = LogLevel.Warn) { "Failed to reserve Mobile Pay change" }
    signingClient.signWithSpecificKeyset(
      account.config.f8eEnvironment, account.accountId,
      account.keybox.activeSpendingKeyset.f8eSpendingKeyset.keysetId, psbt, grant
    ).bind()
  }

  private fun Error.isProofRejection(): Boolean =
    this is MobilePayChangeCommitmentError.InvalidProof ||
      this == MobilePayChangeCommitmentError.CommitmentRequired

  private suspend fun checkCurrent(
    account: FullAccount,
  ): Result<Unit, Error> = coroutineBinding {
    val status = accountService.accountStatus().first().bind()
    val current = (status as? ActiveAccount)?.account as? FullAccount
    ensure(current != null && current.sameIdentity(account)) {
      ChangeCommitmentSigningError.AccountChanged
    }
  }

  private suspend fun persist(
    account: FullAccount,
    keyset: SpendingKeyset,
  ): Result<Unit, Error> = coroutineBinding {
    checkCurrent(account).bind()
    ensure(keyset.withoutCommitment() == account.keybox.activeSpendingKeyset.withoutCommitment()) {
      ChangeCommitmentSigningError.AccountChanged
    }
    ensure(keyboxDao.updateChangeCommitmentMetadata(account.keybox.localId, keyset).bind()) {
      ChangeCommitmentSigningError.AccountChanged
    }
  }

  private fun replacementWindow(
    indices: List<Long>,
    previous: ChangeCommitment?,
  ): Result<ChangeCommitmentWindow, Error> {
    val count = ChangeCommitmentWindow.configuredSize(windowSizeFlag.flagValue().value.value)
      ?: return Err(ChangeCommitmentEnrollmentError.ConfigurationUnavailable)
    val first = indices.minOrNull() ?: 0L
    val last = indices.maxOrNull() ?: 0L
    if (first < 0 || last >= ChangeCommitmentWindow.NON_HARDENED_END || last - first >= count) {
      return Err(ChangeCommitmentSigningError.CoverageUnavailable)
    }
    // Preserve previous/pending coverage where a single supported window can contain both.
    // Otherwise explicitly replace coverage around all actual outputs, keeping some overlap.
    val earliest = previous?.rangeStart?.coerceAtMost(first) ?: 0L
    val latest = previous?.rangeEnd?.minus(1)?.coerceAtLeast(last) ?: last
    val start = if (latest - earliest < count) earliest else
      maxOf(first - count / 2, last - count + 1, 0)
    val boundedStart = start.coerceAtMost(ChangeCommitmentWindow.NON_HARDENED_END - count)
    return Ok(
      ChangeCommitmentWindow(
        boundedStart, boundedStart + count, ChangeCommitmentWindow.LEAF_VERSION
      )
    )
  }

  private fun ChangeCommitment.covers(indices: List<Long>): Boolean =
    indices.all { it >= rangeStart && it < rangeEnd }

  private fun SpendingKeyset.withoutCommitment() =
    copy(f8eSpendingKeyset = f8eSpendingKeyset.copy(changeCommitment = null))

  private fun FullAccount.sameIdentity(other: FullAccount): Boolean =
    accountId == other.accountId && config == other.config &&
      keybox.localId == other.keybox.localId &&
      keybox.activeAppKeyBundle == other.keybox.activeAppKeyBundle &&
      keybox.activeHwKeyBundle == other.keybox.activeHwKeyBundle &&
      keybox.activeSpendingKeyset.withoutCommitment() ==
      other.keybox.activeSpendingKeyset.withoutCommitment()
}
