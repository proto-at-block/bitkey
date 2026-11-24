package build.wallet.keybox

import app.cash.turbine.Turbine
import app.cash.turbine.plusAssign
import build.wallet.bitkey.app.AppAuthPublicKeys
import build.wallet.bitkey.hardware.AppGlobalAuthKeyHwSignature
import build.wallet.bitkey.hardware.HwAuthPublicKey
import build.wallet.bitkey.keybox.Keybox
import build.wallet.bitkey.keybox.KeyboxMock
import build.wallet.bitkey.keybox.withNewSpendingKeyset
import build.wallet.bitkey.spending.SpendingKeyset
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.flatMapBoth
import com.github.michaelbull.result.get
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

class KeyboxDaoMock(
  turbine: (name: String) -> Turbine<Unit>,
  private val defaultActiveKeybox: Keybox? = null,
  private val defaultOnboardingKeybox: Keybox? = null,
) : KeyboxDao {
  val clearCalls = turbine("clear calls KeyboxDaoMock")
  val rotateAuthKeysCalls = turbine("rotate auth keys calls")

  val activeKeybox = MutableStateFlow<Result<Keybox?, Error>>(Ok(defaultActiveKeybox))
  val onboardingKeybox =
    MutableStateFlow<Result<Keybox?, Error>>(Ok(defaultOnboardingKeybox))

  var rotateKeyboxResult: Result<Keybox, Error> = Ok(KeyboxMock)
  var lastNewHwAuthPublicKey: HwAuthPublicKey? = null

  var saveKeyboxAsActiveResult: Result<Unit, Error> = Ok(Unit)
  var keyset: SpendingKeyset? = null

  override fun activeKeybox(): Flow<Result<Keybox?, Error>> = activeKeybox

  override fun onboardingKeybox(): Flow<Result<Keybox?, Error>> = onboardingKeybox

  override suspend fun getActiveOrOnboardingKeybox(): Result<Keybox?, Error> {
    val activeKeyboxResult = activeKeybox().first()
    return activeKeyboxResult.flatMapBoth(
      success = { activeKeybox ->
        when (activeKeybox) {
          null -> onboardingKeybox().first()
          else -> activeKeyboxResult
        }
      },
      failure = { activeKeyboxResult }
    )
  }

  override suspend fun activateNewKeyboxAndCompleteOnboarding(
    keybox: Keybox,
  ): Result<Unit, Error> {
    this.activeKeybox.value = Ok(keybox)
    this.onboardingKeybox.value = Ok(value = null)
    return Ok(Unit)
  }

  override suspend fun rotateKeyboxAuthKeys(
    keyboxToRotate: Keybox,
    appAuthKeys: AppAuthPublicKeys,
    newHwAuthPublicKey: HwAuthPublicKey?,
  ): Result<Keybox, Error> {
    rotateAuthKeysCalls += Unit
    lastNewHwAuthPublicKey = newHwAuthPublicKey
    return rotateKeyboxResult.also {
      if (it.isOk) {
        activeKeybox.value = Ok(it.value)
      }
    }
  }

  override suspend fun saveKeyboxAndBeginOnboarding(keybox: Keybox): Result<Unit, Error> {
    this.onboardingKeybox.value = Ok(keybox)
    return Ok(Unit)
  }

  override suspend fun saveKeyboxAsActive(keybox: Keybox): Result<Unit, Error> {
    return saveKeyboxAsActiveResult.also {
      if (it.isOk) {
        this.activeKeybox.value = Ok(keybox)
      }
    }
  }

  override suspend fun updateAppGlobalAuthKeyHwSignature(
    keybox: Keybox,
    signature: AppGlobalAuthKeyHwSignature,
  ): Result<Keybox, Error> {
    val updated = keybox.copy(appGlobalAuthKeyHwSignature = signature)
    activeKeybox.value = Ok(updated)
    return Ok(updated)
  }

  override suspend fun updateChangeCommitmentMetadata(
    keyboxId: String,
    keyset: SpendingKeyset,
  ): Result<Boolean, Error> {
    val target = if (activeKeybox.value.get() != null) activeKeybox else onboardingKeybox
    val current = target.value.get() ?: return Ok(false)
    val existing = current.activeSpendingKeyset
    val sameKeyset = current.localId == keyboxId &&
      existing.localId == keyset.localId &&
      existing.appKey == keyset.appKey &&
      existing.hardwareKey == keyset.hardwareKey &&
      existing.f8eSpendingKeyset.copy(changeCommitment = null) ==
      keyset.f8eSpendingKeyset.copy(changeCommitment = null)
    if (!sameKeyset) return Ok(false)

    val updated = existing.copy(
      f8eSpendingKeyset = existing.f8eSpendingKeyset.copy(
        changeCommitment = keyset.f8eSpendingKeyset.changeCommitment
      )
    )
    target.value = Ok(current.withNewSpendingKeyset(updated))
    return Ok(true)
  }

  override suspend fun clear(): Result<Unit, Error> {
    clearCalls += Unit
    activeKeybox.value = Ok(null)
    return Ok(Unit)
  }

  fun reset() {
    onboardingKeybox.value = Ok(defaultOnboardingKeybox)
    activeKeybox.value = Ok(defaultActiveKeybox)
    keyset = null
    rotateKeyboxResult = Ok(KeyboxMock)
    saveKeyboxAsActiveResult = Ok(Unit)
    lastNewHwAuthPublicKey = null
  }
}
