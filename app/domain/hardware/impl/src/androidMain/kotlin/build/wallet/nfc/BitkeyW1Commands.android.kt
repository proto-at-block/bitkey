package build.wallet.nfc

import bitkey.data.PrivateData
import build.wallet.bitcoin.BitcoinNetworkType
import build.wallet.bitcoin.keys.DescriptorPublicKey
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitkey.hardware.HwAuthPublicKey
import build.wallet.bitkey.hardware.HwSpendingPublicKey
import build.wallet.bitkey.spending.SpendingKeyset
import build.wallet.catchingResult
import build.wallet.crypto.SealedData
import com.github.michaelbull.result.getOrElse
import build.wallet.crypto.SymmetricKey
import build.wallet.crypto.SymmetricKeyImpl
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.di.Impl
import build.wallet.encrypt.Secp256k1PublicKey
import build.wallet.firmware.*
import build.wallet.firmware.BioMatchStats
import build.wallet.firmware.CoredumpFragment
import build.wallet.firmware.EnrolledFingerprints
import build.wallet.firmware.EventFragment
import build.wallet.firmware.FingerprintEnrollmentResult
import build.wallet.firmware.FingerprintEnrollmentStatus.*
import build.wallet.firmware.FingerprintHandle
import build.wallet.firmware.FirmwareFeatureFlag
import build.wallet.firmware.FirmwareFeatureFlagCfg
import build.wallet.firmware.FirmwareMetadata
import build.wallet.firmware.FirmwareMetadata.FirmwareSlot
import build.wallet.firmware.McuInfo
import build.wallet.firmware.McuName
import build.wallet.firmware.McuRole
import build.wallet.firmware.TemplateMatchStats
import build.wallet.firmware.UnlockInfo
import build.wallet.firmware.UnlockMethod
import build.wallet.fwup.FwupFinishResponseStatus
import build.wallet.fwup.FwupMode
import build.wallet.grants.Grant
import build.wallet.grants.GrantAction
import build.wallet.grants.GrantRequest
import build.wallet.logging.NFC_TAG
import build.wallet.logging.logDebug
import build.wallet.logging.logWarn
import build.wallet.nfc.platform.ConfirmationHandles
import build.wallet.nfc.platform.ConfirmationResult
import build.wallet.nfc.platform.HardwareInteraction
import build.wallet.nfc.platform.HwDisplayPreference
import build.wallet.nfc.platform.KeysetRepairRotateHwKeyParams
import build.wallet.nfc.platform.KeysetRepairRotateHwKeyResult
import build.wallet.nfc.platform.NfcCommands
import build.wallet.nfc.platform.SweepSigningContext
import build.wallet.nfc.platform.confirmationResultMapper
import build.wallet.rust.firmware.*
import build.wallet.rust.firmware.FirmwareSlot.A
import build.wallet.rust.firmware.FirmwareSlot.B
import build.wallet.rust.firmware.SecureBootConfig
import build.wallet.toByteString
import build.wallet.toUByteList
import io.ktor.utils.io.CancellationException
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import kotlin.reflect.KClass
import build.wallet.rust.firmware.CoredumpFragment as CoreCoredumpFragment
import build.wallet.rust.firmware.EnrolledFingerprints as CoreEnrolledFingerprints
import build.wallet.rust.firmware.EventFragment as CoreEventFragment
import build.wallet.rust.firmware.FingerprintEnrollmentResult as CoreFingerprintEnrollmentResult
import build.wallet.rust.firmware.FingerprintEnrollmentStatus as CoreFingerprintEnrollmentStatus
import build.wallet.rust.firmware.FingerprintHandle as CoreFingerprintHandle
import build.wallet.rust.firmware.FirmwareFeatureFlag as CoreFirmwareFeatureFlag
import build.wallet.rust.firmware.FirmwareFeatureFlagCfg as CoreFirmwareFeatureFlagCfg
import build.wallet.rust.firmware.FirmwareMetadata as CoreFirmwareMetadata
import build.wallet.rust.firmware.McuName as CoreMcuName
import build.wallet.rust.firmware.McuRole as CoreMcuRole
import build.wallet.rust.firmware.UnlockInfo as CoreUnlockInfo
import build.wallet.rust.firmware.UnlockMethod as CoreUnlockMethod

@Suppress("LargeClass")
@Impl
@BitkeyInject(AppScope::class)
class BitkeyW1Commands(
  private val clock: Clock,
) : NfcCommands {
  override suspend fun fwupStart(
    session: NfcSession,
    patchSize: UInt?,
    fwupMode: FwupMode,
    mcuRole: McuRole,
    version: String,
    deferCommit: Boolean,
  ): HardwareInteraction<Boolean> {
    val result = executeCommand(
      session = session,
      generateCommand = {
        FwupStart(
          patchSize,
          fwupMode.toCoreFwupMode(),
          mcuRole.toCoreMcuRole(),
          version,
          deferCommit
        )
      },
      getNext = { command, data -> command.next(data) },
      getResponse = { state: FwupStartResultState.Data -> state.response },
      generateResult = { state: FwupStartResultState.Result -> state.value }
    )
    return when (result) {
      is FwupStartResult.Success -> HardwareInteraction.Completed(result.value)
      is FwupStartResult.ConfirmationPending -> {
        val handles = ConfirmationHandles(
          responseHandle = result.responseHandle,
          confirmationHandle = result.confirmationHandle
        )
        HardwareInteraction.RequiresConfirmation(
          handles = handles,
          mapResult = confirmationResultMapper<Boolean> { confirmResult ->
            when (confirmResult) {
              is ConfirmationResult.FwupStart ->
                HardwareInteraction.Completed(confirmResult.success)
              else -> throw confirmResult.unexpectedResultException(
                "fwupStart expected FwupStart result"
              )
            }
          }
        )
      }
    }
  }

  override suspend fun fwupTransfer(
    session: NfcSession,
    sequenceId: UInt,
    fwupData: List<UByte>,
    offset: UInt,
    fwupMode: FwupMode,
    mcuRole: McuRole,
  ) = executeCommand(
    session = session,
    generateCommand = {
      FwupTransfer(sequenceId, fwupData, offset, fwupMode.toCoreFwupMode(), mcuRole.toCoreMcuRole())
    },
    getNext = { command, data -> command.next(data) },
    getResponse = { state: BooleanState.Data -> state.response },
    generateResult = { state: BooleanState.Result -> state.value }
  )

  override suspend fun fwupFinish(
    session: NfcSession,
    appPropertiesOffset: UInt,
    signatureOffset: UInt,
    fwupMode: FwupMode,
    mcuRole: McuRole,
  ) = executeCommand(
    session = session,
    generateCommand = {
      FwupFinish(
        appPropertiesOffset,
        signatureOffset,
        fwupMode.toCoreFwupMode(),
        mcuRole.toCoreMcuRole()
      )
    },
    getNext = { command, data -> command.next(data) },
    getResponse = { state: FwupFinishRspStatusState.Data -> state.response },
    generateResult = { state: FwupFinishRspStatusState.Result ->
      state.value.toFwupFinishResponseStatus()
    }
  )

  override suspend fun getAuthenticationKey(session: NfcSession) =
    HwAuthPublicKey(
      Secp256k1PublicKey(
        executeCommand(
          session = session,
          generateCommand = ::GetAuthenticationKey,
          getNext = { command, data -> command.next(data) },
          getResponse = { state: PublicKeyState.Data -> state.response },
          generateResult = { state: PublicKeyState.Result -> state.value }
        )
      )
    )

  override suspend fun getCoredumpCount(session: NfcSession) =
    executeCommand(
      session = session,
      generateCommand = ::GetCoredumpCount,
      getNext = { command, data -> command.next(data) },
      getResponse = { state: U16State.Data -> state.response },
      generateResult = { state: U16State.Result -> state.value.toInt() }
    )

  override suspend fun getCoredumpFragment(
    session: NfcSession,
    offset: Int,
    mcuRole: McuRole,
  ) = executeCommand(
    session = session,
    generateCommand = { GetCoredumpFragment(offset.toUInt(), mcuRole.toCoreMcuRole()) },
    getNext = { command, data -> command.next(data) },
    getResponse = { state: CoredumpFragmentState.Data -> state.response },
    generateResult = { state: CoredumpFragmentState.Result ->
      state.value.toCoredumpFragment()
    }
  )

  override suspend fun getDeviceInfo(session: NfcSession) =
    executeCommand(
      session = session,
      generateCommand = ::GetDeviceInfo,
      getNext = { command, data -> command.next(data) },
      getResponse = { state: DeviceInfoState.Data -> state.response },
      generateResult = { state: DeviceInfoState.Result ->
        state.value.toFirmwareDeviceInfo(now = clock.now())
      }
    )

  override suspend fun getEvents(
    session: NfcSession,
    mcuRole: McuRole,
  ) = executeCommand(
    session = session,
    generateCommand = { GetEvents(mcuRole.toCoreMcuRole()) },
    getNext = { command, data -> command.next(data) },
    getResponse = { state: EventFragmentState.Data -> state.response },
    generateResult = { state: EventFragmentState.Result ->
      state.value.toEventFragment()
    }
  )

  override suspend fun getFirmwareFeatureFlags(session: NfcSession) =
    executeCommand(
      session = session,
      generateCommand = ::GetFirmwareFeatureFlags,
      getNext = { command, data -> command.next(data) },
      getResponse = { state: FirmwareFeatureFlagsState.Data -> state.response },
      generateResult = { state: FirmwareFeatureFlagsState.Result ->
        convertFirmwareFeatureFlags(state.value)
      }
    )

  override suspend fun getFingerprintEnrollmentStatus(
    session: NfcSession,
    isEnrollmentContextAware: Boolean,
  ) = executeCommand(
    session = session,
    generateCommand = {
      GetFingerprintEnrollmentStatus(isEnrollmentContextAware = isEnrollmentContextAware)
    },
    getNext = { command, data -> command.next(data) },
    getResponse = { state: FingerprintEnrollmentResultState.Data -> state.response },
    generateResult = { state: FingerprintEnrollmentResultState.Result ->
      state.value.toFingerprintEnrollmentResult()
    }
  )

  override suspend fun deleteFingerprint(
    session: NfcSession,
    index: Int,
  ): Boolean =
    executeCommand(
      session = session,
      generateCommand = { DeleteFingerprint(index.toUInt()) },
      getNext = { command, data -> command.next(data) },
      getResponse = { state: BooleanState.Data -> state.response },
      generateResult = { state: BooleanState.Result -> state.value }
    )

  override suspend fun getUnlockMethod(session: NfcSession) =
    executeCommand(
      session = session,
      generateCommand = ::GetUnlockMethod,
      getNext = { command, data -> command.next(data) },
      getResponse = { state: UnlockInfoState.Data -> state.response },
      generateResult = { state: UnlockInfoState.Result ->
        state.value.toUnlockInfo()
      }
    )

  override suspend fun cancelFingerprintEnrollment(session: NfcSession): Boolean =
    executeCommand(
      session = session,
      generateCommand = ::CancelFingerprintEnrollment,
      getNext = { command, data -> command.next(data) },
      getResponse = { state: BooleanState.Data -> state.response },
      generateResult = { state: BooleanState.Result -> state.value }
    )

  override suspend fun getEnrolledFingerprints(session: NfcSession): EnrolledFingerprints =
    executeCommand(
      session = session,
      generateCommand = ::GetEnrolledFingerprints,
      getNext = { command, data -> command.next(data) },
      getResponse = { state: EnrolledFingerprintsState.Data -> state.response },
      generateResult = { state: EnrolledFingerprintsState.Result ->
        state.value.toEnrolledFingerprints()
      }
    )

  override suspend fun setFingerprintLabel(
    session: NfcSession,
    fingerprintHandle: FingerprintHandle,
  ): Boolean =
    executeCommand(
      session = session,
      generateCommand = {
        SetFingerprintLabel(
          fingerprintHandle.index.toUInt(),
          fingerprintHandle.label
        )
      },
      getNext = { command, data -> command.next(data) },
      getResponse = { state: BooleanState.Data -> state.response },
      generateResult = { state: BooleanState.Result -> state.value }
    )

  override suspend fun getFirmwareMetadata(
    session: NfcSession,
    mcuRole: McuRole,
  ) = executeCommand(
    session = session,
    generateCommand = { GetFirmwareMetadata(mcuRole.toCoreMcuRole()) },
    getNext = { command, data -> command.next(data) },
    getResponse = { state: FirmwareMetadataState.Data -> state.response },
    generateResult = { state: FirmwareMetadataState.Result ->
      state.value.toFirmwareMetadata()
    }
  )

  override suspend fun getInitialSpendingKey(
    session: NfcSession,
    network: BitcoinNetworkType,
  ): HwSpendingKeyResult {
    val result = getInitialSpendingPublicKeyInternal(session, network)
    return result.toHwSpendingKeyResult(fetchAttestationCertChain(session, result))
  }

  override suspend fun getInitialSpendingPublicKey(
    session: NfcSession,
    network: BitcoinNetworkType,
  ): HwSpendingPublicKey {
    return getInitialSpendingPublicKeyInternal(session, network).toHwSpendingPublicKey()
  }

  private suspend fun getInitialSpendingPublicKeyInternal(
    session: NfcSession,
    network: BitcoinNetworkType,
  ): SpendingKeyResult {
    val result = executeCommand(
      session = session,
      generateCommand = { GetInitialSpendingKey(network = network.toBtcNetwork()) },
      getNext = { command, data -> command.next(data) },
      getResponse = { state: SpendingKeyResultState.Data -> state.response },
      generateResult = { state: SpendingKeyResultState.Result -> state.value }
    )
    return result
  }

  override suspend fun getNextSpendingKey(
    session: NfcSession,
    existingDescriptorPublicKeys: List<HwSpendingPublicKey>,
    network: BitcoinNetworkType,
  ): HwSpendingKeyResult {
    val result = executeCommand(
      session = session,
      generateCommand = {
        GetNextSpendingKey(
          existing = existingDescriptorPublicKeys.map { it.key.dpub },
          network = network.toBtcNetwork()
        )
      },
      getNext = { command, data -> command.next(data) },
      getResponse = { state: SpendingKeyResultState.Data -> state.response },
      generateResult = { state: SpendingKeyResultState.Result -> state.value }
    )
    return result.toHwSpendingKeyResult(fetchAttestationCertChain(session, result))
  }

  /**
   * Fetch the device identity + batch certs needed to validate the spending-key
   * attestation signature. Returns an empty list only when firmware didn't
   * attest the key (pre-attestation firmware). If firmware did attest the key,
   * failures fetching the cert chain are surfaced so the caller can retry the
   * NFC flow instead of silently dropping proof.
   */
  private suspend fun fetchAttestationCertChain(
    session: NfcSession,
    result: SpendingKeyResult,
  ): List<String> {
    val signature = result.attestationSignature
    if (signature.isNullOrEmpty()) return emptyList()
    return catchingResult {
      val identityCert = getCert(session, FirmwareCertType.IDENTITY)
      val batchCert = getCert(session, FirmwareCertType.BATCH)
      check(identityCert.isNotEmpty() && batchCert.isNotEmpty()) {
        "Spending key attestation present but identity/batch cert was empty."
      }
      listOf(identityCert, batchCert).map { it.toUByteArray().toByteArray().toByteString().base64() }
    }.getOrElse { e ->
      if (e !is CancellationException) {
        logWarn(throwable = e) { "Failed to fetch attestation cert chain for an attested spending key." }
      }
      throw e
    }
  }

  override suspend fun lockDevice(session: NfcSession) =
    executeCommand(
      session = session,
      generateCommand = ::LockDevice,
      getNext = { command, data -> command.next(data) },
      getResponse = { state: BooleanState.Data -> state.response },
      generateResult = { state: BooleanState.Result -> state.value }
    )

  override suspend fun queryAuthentication(session: NfcSession) =
    executeCommand(
      session = session,
      generateCommand = ::QueryAuthentication,
      getNext = { command, data -> command.next(data) },
      getResponse = { state: BooleanState.Data -> state.response },
      generateResult = { state: BooleanState.Result -> state.value }
    )

  override suspend fun showConfirmationScreen(
    session: NfcSession,
    lockOnDismiss: Boolean,
  ) = executeCommand(
    session = session,
    generateCommand = { ShowConfirmationScreen(lockOnDismiss) },
    getNext = { command, data -> command.next(data) },
    getResponse = { state: BooleanState.Data -> state.response },
    generateResult = { state: BooleanState.Result -> state.value }
  )

  /**
   * Seal any string. This command intentionally calls `SealKey` with the string as a UByte List.
   */
  override suspend fun sealData(
    session: NfcSession,
    unsealedData: ByteString,
  ) = executeCommand(
    session = session,
    generateCommand = { SealKey(unsealedData.toUByteList()) },
    getNext = { command, data -> command.next(data) },
    getResponse = { state: BytesState.Data -> state.response },
    generateResult = { state: BytesState.Result -> state.value.toByteString() }
  )

  /**
   * Unseal any data. This command intentionally calls `UnsealKey` with the data as UByte List.
   */
  override suspend fun unsealData(
    session: NfcSession,
    sealedData: SealedData,
  ) = executeCommand(
    session = session,
    generateCommand = { UnsealKey(sealedData.toUByteList()) },
    getNext = { command, data -> command.next(data) },
    getResponse = { state: BytesState.Data -> state.response },
    generateResult = { state: BytesState.Result -> state.value.toByteString() }
  )

  override suspend fun signChallenge(
    session: NfcSession,
    challenge: ByteString,
  ) = executeCommand(
    session = session,
    generateCommand = {
      SignChallenge(challenge.toUByteList(), session.parameters.asyncNfcSigning)
    },
    getNext = { command, data -> command.next(data) },
    getResponse = { state: SignatureState.Data -> state.response },
    generateResult = { state: SignatureState.Result -> state.value }
  )

  override suspend fun signTransaction(
    session: NfcSession,
    psbt: Psbt,
    spendingKeyset: SpendingKeyset,
    displayPreference: HwDisplayPreference?,
    allowUnfinalized: Boolean,
  ) = HardwareInteraction.Completed(
    result = executeCommand(
      session = session,
      generateCommand = {
        SignTransaction(
          psbt.base64,
          spendingKeyset.hardwareKey.key.origin.fingerprint,
          session.parameters.asyncNfcSigning
        )
      },
      getNext = { command, data -> command.next(data) },
      getResponse = { state: PartiallySignedTransactionState.Data -> state.response },
      generateResult = { state: PartiallySignedTransactionState.Result ->
        psbt.copy(base64 = state.value)
      }
    )
  )

  override suspend fun sweepTransaction(
    session: NfcSession,
    psbt: Psbt,
    spendingKeyset: SpendingKeyset,
    sweepContext: SweepSigningContext,
    displayPreference: HwDisplayPreference?,
  ): HardwareInteraction<Psbt> {
    // W1's PSBT-based signing carries derivation paths per-input, so spending
    // from any account "just works" through [signTransaction]. Sweep routing
    // is a W3-only concept introduced to compensate for W3's compact
    // non-PSBT protocol.
    throw NfcException.CommandError(
      message = "sweepTransaction is not supported on W1 hardware. Use signTransaction instead."
    )
  }

  override suspend fun startFingerprintEnrollment(
    session: NfcSession,
    fingerprintHandle: FingerprintHandle,
  ) = executeCommand(
    session = session,
    generateCommand = {
      StartFingerprintEnrollment(
        fingerprintHandle.index.toUInt(),
        fingerprintHandle.label
      )
    },
    getNext = { command, data -> command.next(data) },
    getResponse = { state: BooleanState.Data -> state.response },
    generateResult = { state: BooleanState.Result -> state.value }
  )

  override suspend fun version(session: NfcSession) =
    executeCommand(
      session = session,
      generateCommand = ::Version,
      getNext = { command, data -> command.next(data) },
      getResponse = { state: U16State.Data -> state.response },
      generateResult = { state: U16State.Result -> state.value }
    )

  override suspend fun wipeDevice(session: NfcSession): HardwareInteraction<Boolean> {
    val result = executeCommand(
      session = session,
      generateCommand = ::WipeState,
      getNext = { command, data -> command.next(data) },
      getResponse = { state: WipeStateResultState.Data -> state.response },
      generateResult = { state: WipeStateResultState.Result -> state.value }
    )
    return when (result) {
      is WipeStateResult.Success -> HardwareInteraction.Completed(result.value)
      is WipeStateResult.ConfirmationPending -> {
        val handles = ConfirmationHandles(
          responseHandle = result.responseHandle,
          confirmationHandle = result.confirmationHandle
        )
        HardwareInteraction.RequiresConfirmation(
          handles = handles,
          mapResult = confirmationResultMapper<Boolean> { confirmResult ->
            when (confirmResult) {
              is ConfirmationResult.WipeDevice ->
                HardwareInteraction.Completed(confirmResult.success)
              else -> throw confirmResult.unexpectedResultException(
                "wipeDevice expected WipeDevice result"
              )
            }
          }
        )
      }
    }
  }

  @OptIn(PrivateData::class)
  override suspend fun eekRestorationUnsealSymmetricKey(
    session: NfcSession,
    sealedKey: SealedData,
  ): HardwareInteraction<SymmetricKey> =
    HardwareInteraction.Completed(
      SymmetricKeyImpl(unsealData(session, sealedKey))
    )

  @OptIn(PrivateData::class)
  override suspend fun keysetRepairUnsealSymmetricKey(
    session: NfcSession,
    sealedKey: SealedData,
  ): HardwareInteraction<SymmetricKey> =
    HardwareInteraction.Completed(
      SymmetricKeyImpl(unsealData(session, sealedKey))
    )

  override suspend fun keysetRepairRotateHwKey(
    session: NfcSession,
    params: KeysetRepairRotateHwKeyParams,
  ): HardwareInteraction<KeysetRepairRotateHwKeyResult> {
    val spendingKeyResult = getNextSpendingKey(
      session = session,
      existingDescriptorPublicKeys = params.existingHwSpendingKeys,
      network = params.network
    )
    val signedAccessToken = signChallenge(session, params.accessToken.raw.encodeUtf8())
    return HardwareInteraction.Completed(
      KeysetRepairRotateHwKeyResult(
        hwSpendingKey = spendingKeyResult.publicKey,
        signedAccessToken = signedAccessToken,
        hwSpendingKeyProof = spendingKeyResult.toSpendingKeyProof()
      )
    )
  }

  override suspend fun getCert(
    session: NfcSession,
    certType: FirmwareCertType,
  ) = executeCommand(
    session = session,
    generateCommand = { GetCert(certType.toCoreCertType()) },
    getNext = { command, data -> command.next(data) },
    getResponse = { state: BytesState.Data -> state.response },
    generateResult = { state: BytesState.Result -> state.value }
  )

  override suspend fun signVerifyAttestationChallenge(
    session: NfcSession,
    deviceIdentityDer: List<UByte>,
    challenge: List<UByte>,
  ) = executeCommand(
    session = session,
    generateCommand = { SignVerifyAttestationChallenge(deviceIdentityDer, challenge) },
    getNext = { command, data -> command.next(data) },
    getResponse = { state: BooleanState.Data -> state.response },
    generateResult = { state: BooleanState.Result -> state.value }
  )

  override suspend fun getGrantRequest(
    session: NfcSession,
    action: GrantAction,
  ): GrantRequest {
    when (action) {
      GrantAction.FINGERPRINT_RESET -> {
        return executeCommand(
          session = session,
          generateCommand = { FingerprintResetRequest() },
          getNext = { command, data -> command.next(data) },
          getResponse = { state: BytesState.Data -> state.response },
          generateResult = { state: BytesState.Result ->
            GrantRequest.fromBytes(state.value.toByteString())
              ?: throw NfcException.CommandError("Failed to parse GrantRequest from device response")
          }
        )
      }
      else -> {
        throw NfcException.CommandError("Unsupported GrantAction: $action")
      }
    }
  }

  override suspend fun provideGrant(
    session: NfcSession,
    grant: Grant,
  ): Boolean {
    return try {
      executeCommand(
        session = session,
        generateCommand = {
          val grantPayload = grant.toBytes()
            ?: throw NfcException.CommandError("Failed to serialize Grant for device command")
          FingerprintResetFinalize(grantPayload = grantPayload.toUByteList())
        },
        getNext = { command, data -> command.next(data) },
        getResponse = { state: BooleanState.Data -> state.response },
        generateResult = { state: BooleanState.Result -> state.value }
      )
    } catch (expected: NfcException.CommandErrorFileNotFound) {
      // Newer firmware: grant was already consumed
      return false
    } catch (e: NfcException.CommandError) {
      return if (e.cause is CommandException.GeneralCommandException &&
        e.cause?.message == "command was unsuccessful: general error"
      ) {
        // fallback for older firmware
        false
      } else {
        // rethrow other command errors
        throw e
      }
    }
  }

  override suspend fun provisionAppAuthKey(
    session: NfcSession,
    appAuthKey: ByteString,
  ) = executeCommand(
    session = session,
    generateCommand = {
      ProvisionAppAuthKey(
        pubkey = appAuthKey.toUByteList()
      )
    },
    getNext = { command, data -> command.next(data) },
    getResponse = { state: BooleanState.Data -> state.response },
    generateResult = { state: BooleanState.Result -> state.value }
  )

  override suspend fun getConfirmationResult(
    session: NfcSession,
    handles: ConfirmationHandles,
  ): ConfirmationResult =
    executeCommand(
      session = session,
      generateCommand = {
        GetConfirmationResult(
          responseHandle = handles.responseHandle,
          confirmationHandle = handles.confirmationHandle
        )
      },
      getNext = { command, data -> command.next(data) },
      getResponse = { state: ConfirmedCommandResultState.Data -> state.response },
      generateResult = { state: ConfirmedCommandResultState.Result ->
        when (val result = state.value) {
          is ConfirmedCommandResult.WipeState ->
            ConfirmationResult.WipeDevice(result.success)
          is ConfirmedCommandResult.FwupStart ->
            ConfirmationResult.FwupStart(result.success)
          is ConfirmedCommandResult.SignActionProof ->
            ConfirmationResult.SignActionProof(result.signature.toByteString().hex())
          is ConfirmedCommandResult.DeriveChangeCommitment ->
            ConfirmationResult.DeriveChangeCommitment(
              root = result.root,
              rangeStart = result.rangeStart,
              rangeEnd = result.rangeEnd,
              signature = result.signature
            )
          is ConfirmedCommandResult.SignTx ->
            ConfirmationResult.SignTx(
              result.signatures.map { sig ->
                ConfirmationResult.InputSignature(
                  inputIndex = sig.inputIndex,
                  publicKey = sig.publicKey,
                  signature = sig.signature
                )
              }
            )
          is ConfirmedCommandResult.SignStreamReady ->
            ConfirmationResult.SignStreamReady(result.numInputs)
          is ConfirmedCommandResult.LostAppRecoverySsek ->
            ConfirmationResult.LostAppRecoverySsek(result.ssek)
          is ConfirmedCommandResult.LostAppRecoverySignChallenge ->
            ConfirmationResult.LostAppRecoverySignChallenge(result.signature)
          is ConfirmedCommandResult.RotateAppAuthKeys ->
            ConfirmationResult.RotateAppAuthKeys(
              actionProofSignature = result.actionProofSignature,
              hwSignedAccountId = result.hwSignedAccountId,
              appAuthKeySignature = result.appAuthKeySignature,
              hwAuthPublicKey = result.hwAuthPublicKey
            )
          is ConfirmedCommandResult.SignChallengeAndSealSeks ->
            ConfirmationResult.SignChallengeAndSealSeks(
              signature = result.signature,
              sealedCsek = result.sealedCsek,
              sealedSsek = result.sealedSsek
            )
          is ConfirmedCommandResult.RecoveryAuthorizeLostApp ->
            ConfirmationResult.RecoveryAuthorizeLostApp(
              descriptorBackupsSignature = result.descriptorBackupsSignature,
              activateKeysetSignature = result.activateKeysetSignature,
              unsealedDdkData = result.unsealedDdkData,
              unsealedSsek = result.unsealedSsek
            )
          is ConfirmedCommandResult.RecoveryAuthorizeLostHw ->
            ConfirmationResult.RecoveryAuthorizeLostHw(
              descriptorBackupsSignature = result.descriptorBackupsSignature,
              activateKeysetSignature = result.activateKeysetSignature,
              sealedDdkData = result.sealedDdkData
            )
          is ConfirmedCommandResult.UpgradeAuthorizeW3 ->
            ConfirmationResult.UpgradeAuthorizeW3(
              descriptorBackupsSignature = result.descriptorBackupsSignature,
              activateKeysetSignature = result.activateKeysetSignature,
              sealedDdkData = result.sealedDdkData,
              unsealedSsek = result.unsealedSsek.takeIf { it.isNotEmpty() }
            )
          is ConfirmedCommandResult.UpgradeRotateAppAuthKeys ->
            ConfirmationResult.UpgradeRotateAppAuthKeys(
              hwSignedAccountId = result.hwSignedAccountId,
              appAuthKeySignature = result.appAuthKeySignature,
              hwAuthPublicKey = result.hwAuthPublicKey
            )
          is ConfirmedCommandResult.EekRestorationUnsealSymmetricKey ->
            ConfirmationResult.EekRestorationUnsealSymmetricKey(result.unsealedKey)
          is ConfirmedCommandResult.KeysetRepairUnsealSymmetricKey ->
            ConfirmationResult.KeysetRepairUnsealSymmetricKey(result.unsealedKey)
          is ConfirmedCommandResult.KeysetRepairRotateHwKey ->
            ConfirmationResult.KeysetRepairRotateHwKey(
              spendingKeyDpub = result.spendingKeyDpub,
              accessTokenSignature = result.accessTokenSignature
            )
          is ConfirmedCommandResult.FullAccountCloudBackupRestoration ->
            ConfirmationResult.FullAccountCloudBackupRestoration
          is ConfirmedCommandResult.BatchSweepApproved ->
            ConfirmationResult.BatchSweepApproved(result.numTransactions)
        }
      }
    )
}

/**
 * Commands that are executed frequently and should not produce start/success/failure logs.
 */
private val QUIET_NFC_COMMANDS: Set<KClass<*>> = setOf(
  SignTxRequest::class,
  SignStreamStart::class,
  SignStreamTransfer::class,
  SignStreamFinalize::class,
  SignTransaction::class,
  BatchSweepTransfer::class,
  BatchSweepGetSignatures::class
)

@Suppress(
  "TooGenericExceptionCaught",
  "ThrowsCount"
) // TODO: remove when metrics is done by an observer
internal suspend inline fun <
  CommandT : Any,
  StateT,
  reified DataStateT,
  reified ResultStateT,
  ReturnT,
> executeCommand(
  session: NfcSession,
  crossinline generateCommand: () -> CommandT,
  crossinline getNext: (CommandT, List<UByte>) -> StateT,
  crossinline getResponse: (DataStateT) -> List<UByte>,
  crossinline generateResult: (ResultStateT) -> ReturnT,
): ReturnT {
  val command = generateCommand()
  val commandName = command::class.simpleName
  val isQuiet = command::class in QUIET_NFC_COMMANDS
  var data = emptyList<UByte>()

  logNfcCommand(isQuiet) { "NFC Command $commandName started" }

  while (true) {
    try {
      when (val state = getNext(command, data)) {
        is DataStateT -> data = session.transceiveWithChaining(getResponse(state))

        is ResultStateT -> {
          logNfcCommand(isQuiet) { "NFC Command $commandName succeeded" }
          return generateResult(state)
        }
      }
    } catch (e: CancellationException) {
      // Cancellations are expected, rethrow to ensure structured cancellation.
      throw e
    } catch (e: Throwable) {
      logNfcCommandWarn(isQuiet, e) { "NFC Command $commandName failed" }
      throw e.toNfcException()
    }
  }
}

/**
 * Maps a failure of a firmware command to the [NfcException] shared code handles. Anything that is
 * not a [CommandException], like a session failure that is already an [NfcException], is returned
 * as is.
 *
 * Keep in step with `IOCommand.transceive` in the iOS app, which maps the same errors.
 */
internal fun Throwable.toNfcException(): Throwable =
  when (this) {
    is CommandException.InProgress -> NfcException.ConfirmationPending()
    is CommandException.UserDenied -> NfcException.UserDenied()
    is CommandException.Unauthenticated -> NfcException.CommandErrorUnauthenticated()
    is CommandException.SealCsekResponseUnsealException -> NfcException.CommandErrorSealCsekResponseUnsealException()
    is CommandException.FeatureNotSupported -> NfcException.FeatureNotSupported()
    is CommandException.FileNotFound -> NfcException.CommandErrorFileNotFound()
    is CommandException.DescriptorNotLoaded -> NfcException.DescriptorNotLoaded()
    is CommandException.ConfirmationNotCompleted -> NfcException.ConfirmationNotCompleted()
    is CommandException.InvalidState -> NfcException.CommandErrorInvalidState(cause = this)
    is CommandException.ConfirmationMismatch -> NfcException.CommandErrorConfirmationMismatch(cause = this)
    is CommandException.InvalidArguments -> NfcException.CommandErrorInvalidArguments(cause = this)
    is CommandException -> NfcException.CommandError(cause = this)
    else -> this
  }

internal fun BitcoinNetworkType.toBtcNetwork() =
  when (this) {
    BitcoinNetworkType.BITCOIN -> BtcNetwork.BITCOIN
    BitcoinNetworkType.TESTNET -> BtcNetwork.TESTNET
    BitcoinNetworkType.SIGNET -> BtcNetwork.SIGNET
    BitcoinNetworkType.REGTEST -> BtcNetwork.REGTEST
  }

private fun CoreFingerprintEnrollmentResult.toFingerprintEnrollmentResult() =
  FingerprintEnrollmentResult(
    status =
      when (status) {
        CoreFingerprintEnrollmentStatus.STATUS_UNSPECIFIED -> UNSPECIFIED
        CoreFingerprintEnrollmentStatus.INCOMPLETE -> INCOMPLETE
        CoreFingerprintEnrollmentStatus.COMPLETE -> COMPLETE
        CoreFingerprintEnrollmentStatus.NOT_IN_PROGRESS -> NOT_IN_PROGRESS
      },
    passCount = passCount,
    failCount = failCount,
    diagnostics = diagnostics?.let {
      FingerprintEnrollmentDiagnostics(
        fingerCoverageValid = it.fingerCoverageValid,
        fingerCoverage = it.fingerCoverage.toInt(),
        commonModeNoiseValid = it.commonModeNoiseValid,
        commonModeNoise = it.commonModeNoise.toInt(),
        imageQualityValid = it.imageQualityValid,
        imageQuality = it.imageQuality.toInt(),
        sensorCoverageValid = it.sensorCoverageValid,
        sensorCoverage = it.sensorCoverage.toInt(),
        templateDataUpdateValid = it.templateDataUpdateValid,
        templateDataUpdate = it.templateDataUpdate.toInt()
      )
    }
  )

private fun CoreFirmwareMetadata.toFirmwareMetadata() =
  FirmwareMetadata(
    activeSlot =
      when (activeSlot) {
        A -> FirmwareSlot.A
        B -> FirmwareSlot.B
      },
    gitId = gitId,
    gitBranch = gitBranch,
    version = version,
    build = build,
    timestamp = Instant.fromEpochMilliseconds(timestamp.toLong()),
    hash = hash.toByteString(),
    hwRevision = hwRevision
  )

private fun DeviceInfo.toFirmwareDeviceInfo(now: Instant) =
  FirmwareDeviceInfo(
    version = version,
    serial = serial,
    swType = swType,
    hwRevision = hwRevision,
    activeSlot = FirmwareSlot.valueOf(activeSlot.name),
    batteryCharge = batteryCharge.toDouble(),
    vCell = vcell.toLong(),
    avgCurrentMa = avgCurrentMa.toLong(),
    batteryCycles = batteryCycles.toLong(),
    secureBootConfig =
      when (secureBootConfig) {
        null -> build.wallet.firmware.SecureBootConfig.NOT_SET
        SecureBootConfig.DEV -> build.wallet.firmware.SecureBootConfig.DEV
        SecureBootConfig.PROD -> build.wallet.firmware.SecureBootConfig.PROD
      },
    timeRetrieved = now.epochSeconds,
    bioMatchStats = bioMatchStats?.let {
      BioMatchStats(
        passCounts = it.passCounts.map { passCount ->
          TemplateMatchStats(
            passCount = passCount.passCount.toLong(),
            firmwareVersion = passCount.firmwareVersion
          )
        },
        failCount = it.failCount.toLong()
      )
    },
    mcuInfo = deviceInfoMcus?.mcus?.map { info ->
      McuInfo(
        mcuRole =
          when (info.role) {
            CoreMcuRole.CORE -> McuRole.CORE
            CoreMcuRole.UXC -> McuRole.UXC
          },
        mcuName =
          when (info.name) {
            CoreMcuName.EFR32 -> McuName.EFR32
            CoreMcuName.STM32U5 -> McuName.STM32U5
          },
        firmwareVersion = info.firmwareVersion,
        activeSlot = info.activeSlot?.let { slot ->
          when (slot) {
            build.wallet.rust.firmware.FirmwareSlot.A -> FirmwareSlot.A
            build.wallet.rust.firmware.FirmwareSlot.B -> FirmwareSlot.B
          }
        }
      )
    }.orEmpty()
  )

private fun CoreEventFragment.toEventFragment() =
  EventFragment(
    fragment = fragment,
    remainingSize = remainingSize,
    mcuRole =
      when (mcuRole) {
        CoreMcuRole.CORE -> McuRole.CORE
        CoreMcuRole.UXC -> McuRole.UXC
        else -> null
      }
  )

private fun CoreCoredumpFragment.toCoredumpFragment() =
  CoredumpFragment(
    data = data,
    offset = offset,
    complete = complete,
    coredumpsRemaining = coredumpsRemaining,
    mcuRole =
      when (mcuRole) {
        CoreMcuRole.CORE -> McuRole.CORE
        CoreMcuRole.UXC -> McuRole.UXC
        else -> null
      },
    mcuName =
      when (mcuName) {
        CoreMcuName.EFR32 -> McuName.EFR32
        CoreMcuName.STM32U5 -> McuName.STM32U5
        else -> null
      }
  )

private fun FwupMode.toCoreFwupMode() =
  when (this) {
    FwupMode.Normal -> build.wallet.rust.firmware.FwupMode.NORMAL
    FwupMode.Delta -> build.wallet.rust.firmware.FwupMode.DELTA
  }

private fun McuRole.toCoreMcuRole() =
  when (this) {
    McuRole.CORE -> CoreMcuRole.CORE
    McuRole.UXC -> CoreMcuRole.UXC
  }

private fun FwupFinishRspStatus.toFwupFinishResponseStatus() =
  when (this) {
    FwupFinishRspStatus.ERROR -> FwupFinishResponseStatus.Error
    FwupFinishRspStatus.SIGNATURE_INVALID -> FwupFinishResponseStatus.SignatureInvalid
    FwupFinishRspStatus.SUCCESS -> FwupFinishResponseStatus.Success
    FwupFinishRspStatus.UNAUTHENTICATED -> FwupFinishResponseStatus.Unauthenticated
    FwupFinishRspStatus.UNSPECIFIED -> FwupFinishResponseStatus.Unspecified
    FwupFinishRspStatus.VERSION_INVALID -> FwupFinishResponseStatus.VersionInvalid
    FwupFinishRspStatus.WILL_APPLY_PATCH -> FwupFinishResponseStatus.WillApplyPatch
    FwupFinishRspStatus.CONFIRMATION_MISMATCH -> FwupFinishResponseStatus.ConfirmationMismatch
  }

private fun CoreFirmwareFeatureFlag.toFeatureFlag() =
  when (this) {
    CoreFirmwareFeatureFlag.TELEMETRY -> FirmwareFeatureFlag.TELEMETRY
    CoreFirmwareFeatureFlag.DEVICE_INFO_FLAG -> FirmwareFeatureFlag.DEVICE_INFO_FLAG
    CoreFirmwareFeatureFlag.RATE_LIMIT_TEMPLATE_UPDATE -> FirmwareFeatureFlag.RATE_LIMIT_TEMPLATE_UPDATE
    CoreFirmwareFeatureFlag.UNLOCK -> FirmwareFeatureFlag.UNLOCK
    CoreFirmwareFeatureFlag.MULTIPLE_FINGERPRINTS -> FirmwareFeatureFlag.MULTIPLE_FINGERPRINTS
    CoreFirmwareFeatureFlag.IMPROVED_FINGERPRINT_ENROLLMENT -> FirmwareFeatureFlag.IMPROVED_FINGERPRINT_ENROLLMENT
    CoreFirmwareFeatureFlag.ASYNC_SIGNING -> FirmwareFeatureFlag.ASYNC_SIGNING
    CoreFirmwareFeatureFlag.SIGNING_OPTIMIZATIONS -> FirmwareFeatureFlag.SIGNING_OPTIMIZATIONS
    CoreFirmwareFeatureFlag.FINGERPRINT_RESET -> FirmwareFeatureFlag.FINGERPRINT_RESET
  }

private fun convertFirmwareFeatureFlags(firmwareFeatureFlags: List<CoreFirmwareFeatureFlagCfg>) =
  firmwareFeatureFlags.map { FirmwareFeatureFlagCfg(it.flag.toFeatureFlag(), it.enabled) }

private fun FirmwareCertType.toCoreCertType() =
  when (this) {
    FirmwareCertType.BATCH -> CertType.BATCH_CERT
    FirmwareCertType.IDENTITY -> CertType.DEVICE_HOST_CERT
  }

@OptIn(ExperimentalUnsignedTypes::class)
private fun SpendingKeyResult.toHwSpendingKeyResult(certChain: List<String>) =
  HwSpendingKeyResult(
    publicKey = HwSpendingPublicKey(key = DescriptorPublicKey(dpub)),
    attestationSignature = attestationSignature
      ?.toUByteArray()?.toByteArray()?.toByteString()?.base64(),
    certChain = certChain
  )

private fun SpendingKeyResult.toHwSpendingPublicKey() =
  HwSpendingPublicKey(key = DescriptorPublicKey(dpub))

private fun CoreEnrolledFingerprints.toEnrolledFingerprints() =
  EnrolledFingerprints(
    maxCount = maxCount.toInt(),
    fingerprintHandles = fingerprints.map { it.toFingerprintHandle() }
  )

private fun CoreFingerprintHandle.toFingerprintHandle() =
  FingerprintHandle(
    index = index.toInt(),
    label = label
  )

private fun CoreUnlockInfo.toUnlockInfo() =
  UnlockInfo(
    unlockMethod = method.toUnlockMethod(),
    fingerprintIdx = fingerprintIndex?.toInt()
  )

private fun CoreUnlockMethod.toUnlockMethod() =
  when (this) {
    CoreUnlockMethod.UNSPECIFIED -> UnlockMethod.UNSPECIFIED
    CoreUnlockMethod.BIOMETRICS -> UnlockMethod.BIOMETRICS
    CoreUnlockMethod.UNLOCK_SECRET -> UnlockMethod.UNLOCK_SECRET
  }

private inline fun logNfcCommand(
  isQuiet: Boolean,
  message: () -> String,
) {
  if (!isQuiet) {
    logDebug(tag = NFC_TAG, message = message)
  }
}

private inline fun logNfcCommandWarn(
  isQuiet: Boolean,
  throwable: Throwable,
  message: () -> String,
) {
  if (!isQuiet) {
    logWarn(tag = NFC_TAG, throwable = throwable, message = message)
  }
}
