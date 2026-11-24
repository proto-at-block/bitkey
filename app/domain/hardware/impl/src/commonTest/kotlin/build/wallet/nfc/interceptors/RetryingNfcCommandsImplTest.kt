package build.wallet.nfc.interceptors

import build.wallet.bitcoin.descriptor.BitcoinMultiSigDescriptorBuilderMock
import build.wallet.bitcoin.wallet.SpendingWalletFake
import build.wallet.bitcoin.wallet.SpendingWalletV2ProviderMock
import build.wallet.coroutines.turbine.turbines
import build.wallet.database.BitkeyDatabaseProviderImpl
import build.wallet.encrypt.MessageSignerFake
import build.wallet.encrypt.SignatureUtilsMock
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.flags.Bdk2FeatureFlag
import build.wallet.firmware.McuRole
import build.wallet.fwup.FwupFinishResponseStatus
import build.wallet.fwup.FwupMode
import build.wallet.money.display.BitcoinDisplayUnit
import build.wallet.nfc.BitkeyW1CommandsFake
import build.wallet.nfc.FakeHardwareKeyStoreFake
import build.wallet.nfc.FakeHardwareSpendingWalletProvider
import build.wallet.nfc.FakeHardwareStatesDaoImpl
import build.wallet.nfc.NfcException.CanBeRetried
import build.wallet.nfc.NfcSession
import build.wallet.nfc.NfcSessionFake
import build.wallet.nfc.W3NfcCommandsMock
import build.wallet.nfc.platform.BatchSweepRoundStatus
import build.wallet.nfc.platform.BatchSweepSignature
import build.wallet.nfc.platform.BatchSweepStatus
import build.wallet.nfc.platform.BatchSweepTransferResult
import build.wallet.nfc.platform.ConfirmationHandles
import build.wallet.nfc.platform.HwDisplayPreference
import build.wallet.nfc.platform.NfcCommands
import build.wallet.nfc.platform.SweepSigningContext
import build.wallet.nfc.platform.SweepXpub
import build.wallet.nfc.platform.W3NfcCommands
import build.wallet.sqldelight.inMemorySqlDriver
import com.github.michaelbull.result.Ok
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8

class RetryingNfcCommandsImplTest : FunSpec({
  val sqlDriver = inMemorySqlDriver()
  val databaseProvider = BitkeyDatabaseProviderImpl(sqlDriver.factory)
  val fakeHardwareStatesDao = FakeHardwareStatesDaoImpl(databaseProvider)
  val messageSigner = MessageSignerFake()
  val signatureUtils = SignatureUtilsMock()
  val fakeHardwareKeyStore = FakeHardwareKeyStoreFake()
  val featureFlagDao = FeatureFlagDaoFake()
  val fakeHardwareSpendingWalletProvider = FakeHardwareSpendingWalletProvider(
    spendingWalletProvider = { Ok(SpendingWalletFake()) },
    spendingWalletV2Provider = SpendingWalletV2ProviderMock(),
    bdk2FeatureFlag = Bdk2FeatureFlag(featureFlagDao),
    descriptorBuilder = BitcoinMultiSigDescriptorBuilderMock(),
    fakeHardwareKeyStore = fakeHardwareKeyStore
  )

  test("fwupFinish should treat iOS 'Tag response error / no response' as success") {
    var callCount = 0
    val baseCommands = BitkeyW1CommandsFake(
      messageSigner,
      signatureUtils,
      fakeHardwareKeyStore,
      fakeHardwareSpendingWalletProvider,
      fakeHardwareStatesDao
    )

    val mockCommands = object : NfcCommands by baseCommands {
      override suspend fun fwupFinish(
        session: NfcSession,
        appPropertiesOffset: UInt,
        signatureOffset: UInt,
        fwupMode: FwupMode,
        mcuRole: McuRole,
      ): FwupFinishResponseStatus {
        callCount++
        // Simulate iOS detecting device reset before reading response
        throw CanBeRetried.TransceiveFailure("Tag response error / no response", null)
      }
    }

    val session = NfcSessionFake()

    val interceptorFunc = retryCommands()
    var result: FwupFinishResponseStatus? = null
    val effect: NfcEffect = { _, commands ->
      result = commands.fwupFinish(session, 0u, 0u, FwupMode.Delta, McuRole.CORE)
    }

    interceptorFunc.invoke(effect)(session, mockCommands)

    // Should return WillApplyPatch instead of throwing
    result shouldBe FwupFinishResponseStatus.WillApplyPatch
    callCount shouldBe 1
  }

  test("fwupFinish should still throw for other TransceiveFailure errors") {
    var callCount = 0
    val baseCommands = BitkeyW1CommandsFake(
      messageSigner,
      signatureUtils,
      fakeHardwareKeyStore,
      fakeHardwareSpendingWalletProvider,
      fakeHardwareStatesDao
    )

    val mockCommands = object : NfcCommands by baseCommands {
      override suspend fun fwupFinish(
        session: NfcSession,
        appPropertiesOffset: UInt,
        signatureOffset: UInt,
        fwupMode: FwupMode,
        mcuRole: McuRole,
      ): FwupFinishResponseStatus {
        callCount++
        // Simulate different error that should not be treated as success
        throw CanBeRetried.TransceiveFailure("Some other NFC error", null)
      }
    }

    val session = NfcSessionFake()

    val interceptorFunc = retryCommands()
    val effect: NfcEffect = { _, commands ->
      commands.fwupFinish(session, 0u, 0u, FwupMode.Delta, McuRole.CORE)
    }

    shouldThrow<CanBeRetried.TransceiveFailure> {
      interceptorFunc.invoke(effect)(session, mockCommands)
    }

    // Verify fwupFinish was called exactly once (no retry)
    callCount shouldBe 1
  }

  test("fwupFinish should throw for TransceiveFailure with null message") {
    var callCount = 0
    val baseCommands = BitkeyW1CommandsFake(
      messageSigner,
      signatureUtils,
      fakeHardwareKeyStore,
      fakeHardwareSpendingWalletProvider,
      fakeHardwareStatesDao
    )

    val mockCommands = object : NfcCommands by baseCommands {
      override suspend fun fwupFinish(
        session: NfcSession,
        appPropertiesOffset: UInt,
        signatureOffset: UInt,
        fwupMode: FwupMode,
        mcuRole: McuRole,
      ): FwupFinishResponseStatus {
        callCount++
        // Simulate TransceiveFailure with null message - should not be treated as success
        throw CanBeRetried.TransceiveFailure(null, null)
      }
    }

    val session = NfcSessionFake()

    val interceptorFunc = retryCommands()
    val effect: NfcEffect = { _, commands ->
      commands.fwupFinish(session, 0u, 0u, FwupMode.Delta, McuRole.CORE)
    }

    shouldThrow<CanBeRetried.TransceiveFailure> {
      interceptorFunc.invoke(effect)(session, mockCommands)
    }

    // Verify fwupFinish was called exactly once (no retry)
    callCount shouldBe 1
  }

  test("version command should retry on TransceiveFailure") {
    var callCount = 0
    val baseCommands = BitkeyW1CommandsFake(
      messageSigner,
      signatureUtils,
      fakeHardwareKeyStore,
      fakeHardwareSpendingWalletProvider,
      fakeHardwareStatesDao
    )

    val mockCommands = object : NfcCommands by baseCommands {
      override suspend fun version(session: NfcSession): UShort {
        callCount++
        if (callCount == 1) {
          throw CanBeRetried.TransceiveFailure("Temporary NFC failure", null)
        }
        return 100u
      }
    }

    val session = NfcSessionFake()

    val interceptorFunc = retryCommands()
    var result: UShort = 0u
    val effect: NfcEffect = { _, commands ->
      result = commands.version(session)
    }

    interceptorFunc.invoke(effect)(session, mockCommands)

    result shouldBe 100u
    callCount shouldBe 2 // Should have retried once
  }

  context("batch sweep commands") {
    val session = NfcSessionFake()
    val sweepContext = SweepSigningContext(
      oldAccountIndex = 3u,
      oldAppXpub = SweepXpub(pubkey = "app-pubkey".encodeUtf8(), chaincode = "app-chaincode".encodeUtf8()),
      oldServerXpub = SweepXpub(
        pubkey = "server-pubkey".encodeUtf8(),
        chaincode = "server-chaincode".encodeUtf8()
      )
    )
    val supportedStatus = BatchSweepStatus.Supported(
      BatchSweepRoundStatus(
        protocolVersion = 1u,
        maxTransactions = 64u,
        batchStored = false,
        numTransactions = 0u,
        nextSequenceId = 0u,
        approved = false,
        approvalMsRemaining = 0u,
        numSigned = 0u,
        roundHash = ByteString.EMPTY
      )
    )
    val signatures = listOf(
      BatchSweepSignature(
        txIndex = 4u,
        pubkey = "pubkey".encodeUtf8(),
        signature = "signature".encodeUtf8()
      )
    )

    val displayPreference = HwDisplayPreference(BitcoinDisplayUnit.Satoshi)

    val w3Commands = W3NfcCommandsMock { name -> turbines.create("w3-$name") }

    fun device() = BatchSweepFlakyW3Commands(
      base = w3Commands,
      status = supportedStatus,
      signatures = signatures
    )

    suspend fun <T> runWithRetries(
      commands: W3NfcCommands,
      block: suspend (W3NfcCommands) -> T,
    ): T {
      var result: Result<T>? = null
      val effect: NfcEffect = { _, wrapped ->
        result = try {
          Result.success(block(wrapped as W3NfcCommands))
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          Result.failure(e)
        }
      }
      retryCommands().invoke(effect)(session, commands)
      return result!!.getOrThrow()
    }

    test("status is retried after a retryable NFC error") {
      val device = device()

      runWithRetries(device) { it.batchSweepGetStatus(session) } shouldBe supportedStatus
      device.calls["status"] shouldBe 2
      device.arguments["status"] shouldBe listOf(listOf(session), listOf(session))
    }

    test("get signatures is retried after a retryable NFC error") {
      val device = device()

      runWithRetries(device) {
        it.batchSweepGetSignatures(session, startIndex = 4u, count = 7u)
      } shouldBe signatures
      device.calls["getSignatures"] shouldBe 2
      // Both attempts forward the same arguments in the same order.
      device.arguments["getSignatures"] shouldBe
        listOf(listOf(session, 4u, 7u), listOf(session, 4u, 7u))
    }

    test("start is sent once") {
      val device = device()

      shouldThrow<CanBeRetried.TransceiveFailure> {
        runWithRetries(device) {
          it.batchSweepStart(
            session = session,
            sweepContext = sweepContext,
            numTransactions = 2u,
            payloadSize = 302u,
            displayPreference = displayPreference
          )
        }
      }
      device.calls["start"] shouldBe 1
      device.arguments["start"] shouldBe
        listOf(listOf(session, sweepContext, 2u, 302u, displayPreference))
    }

    test("transfer is sent once") {
      val device = device()

      shouldThrow<CanBeRetried.TransceiveFailure> {
        runWithRetries(device) {
          it.batchSweepTransfer(session, sequenceId = 5u, chunkData = "chunk".encodeUtf8())
        }
      }
      device.calls["transfer"] shouldBe 1
      device.arguments["transfer"] shouldBe listOf(listOf(session, 5u, "chunk".encodeUtf8()))
    }

    test("finalize is sent once") {
      val device = device()

      shouldThrow<CanBeRetried.TransceiveFailure> {
        runWithRetries(device) {
          it.batchSweepFinalize(session, commitmentHash = "hash".encodeUtf8())
        }
      }
      device.calls["finalize"] shouldBe 1
      device.arguments["finalize"] shouldBe listOf(listOf(session, "hash".encodeUtf8()))
    }
  }
})

/**
 * W3 commands whose batch sweep commands lose the first response, as when the device leaves the
 * NFC field, and answer every later call. Counts the calls to each command and records the
 * arguments of every call, in parameter order, so tests can check what the wrapper forwarded.
 */
private class BatchSweepFlakyW3Commands(
  base: W3NfcCommands,
  private val status: BatchSweepStatus,
  private val signatures: List<BatchSweepSignature>,
) : W3NfcCommands by base {
  val calls = mutableMapOf<String, Int>()
  val arguments = mutableMapOf<String, List<List<Any?>>>()

  private fun <T> answer(
    command: String,
    received: List<Any?>,
    value: T,
  ): T {
    val count = (calls[command] ?: 0) + 1
    calls[command] = count
    arguments[command] = arguments[command].orEmpty() + listOf(received)
    if (count == 1) throw CanBeRetried.TransceiveFailure("Lost response", null)
    return value
  }

  override suspend fun batchSweepGetStatus(session: NfcSession) = answer("status", listOf(session), status)

  override suspend fun batchSweepStart(
    session: NfcSession,
    sweepContext: SweepSigningContext,
    numTransactions: UInt,
    payloadSize: UInt,
    displayPreference: HwDisplayPreference?,
  ) = answer(
    "start",
    listOf(session, sweepContext, numTransactions, payloadSize, displayPreference),
    Unit
  )

  override suspend fun batchSweepTransfer(
    session: NfcSession,
    sequenceId: UInt,
    chunkData: ByteString,
  ): BatchSweepTransferResult = answer(
    "transfer",
    listOf(session, sequenceId, chunkData),
    BatchSweepTransferResult.Success
  )

  override suspend fun batchSweepFinalize(
    session: NfcSession,
    commitmentHash: ByteString,
  ) = answer(
    "finalize",
    listOf(session, commitmentHash),
    ConfirmationHandles(responseHandle = emptyList(), confirmationHandle = emptyList())
  )

  override suspend fun batchSweepGetSignatures(
    session: NfcSession,
    startIndex: UInt,
    count: UInt,
  ) = answer(
    "getSignatures",
    listOf(session, startIndex, count),
    signatures
  )
}
