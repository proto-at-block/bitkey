package build.wallet.nfc

import build.wallet.rust.firmware.CommandException
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeInstanceOf

/**
 * Pins how firmware command errors map to [NfcException] on Android. Shared code branches on these
 * types, so they must match `mapFirmwareCommandError` in the iOS app, which has the same cases in
 * `FirmwareCommandErrorMappingTests`.
 */
class NfcExceptionMappingTests : FunSpec({
  test("invalid state maps to a typed exception that keeps the device error as cause") {
    val device = CommandException.InvalidState("invalid state")

    val mapped = device.toNfcException()

    mapped.shouldBeInstanceOf<NfcException.CommandErrorInvalidState>()
    mapped.message.shouldBe("Device rejected the command: invalid state")
    mapped.cause.shouldBeSameInstanceAs(device)
  }

  test("confirmation mismatch maps to a typed exception that keeps the device error as cause") {
    val device = CommandException.ConfirmationMismatch("confirmation version mismatch")

    val mapped = device.toNfcException()

    mapped.shouldBeInstanceOf<NfcException.CommandErrorConfirmationMismatch>()
    mapped.message.shouldBe("Device rejected the command: confirmation mismatch")
    mapped.cause.shouldBeSameInstanceAs(device)
  }

  test("invalid arguments maps to a typed exception that keeps the device error as cause") {
    val device = CommandException.InvalidArguments("invalid arguments")

    val mapped = device.toNfcException()

    mapped.shouldBeInstanceOf<NfcException.CommandErrorInvalidArguments>()
    mapped.message.shouldBe("Command arguments rejected")
    mapped.cause.shouldBeSameInstanceAs(device)
  }

  test("typed device errors are still command errors for generic handling") {
    val mapped = CommandException.InvalidState("invalid state").toNfcException()

    mapped.shouldBeInstanceOf<NfcException.CommandError>()
  }

  test("other command errors stay a generic command error") {
    val mapped = CommandException.Timeout("timeout").toNfcException()

    mapped.shouldBeInstanceOf<NfcException.CommandError>()
    mapped.shouldNotBeInstanceOf<NfcException.CommandErrorInvalidState>()
    mapped.shouldNotBeInstanceOf<NfcException.CommandErrorConfirmationMismatch>()
    mapped.shouldNotBeInstanceOf<NfcException.CommandErrorInvalidArguments>()
  }

  test("existing typed mappings are unchanged") {
    CommandException.InProgress("in progress").toNfcException()
      .shouldBeInstanceOf<NfcException.ConfirmationPending>()
    CommandException.ConfirmationNotCompleted("not completed").toNfcException()
      .shouldBeInstanceOf<NfcException.ConfirmationNotCompleted>()
    CommandException.Unauthenticated("unauthenticated").toNfcException()
      .shouldBeInstanceOf<NfcException.CommandErrorUnauthenticated>()
  }

  test("errors that are not command errors are returned as they are") {
    val session = NfcException.CanBeRetried.TagLost()
    session.toNfcException().shouldBeSameInstanceAs(session)
  }
})
