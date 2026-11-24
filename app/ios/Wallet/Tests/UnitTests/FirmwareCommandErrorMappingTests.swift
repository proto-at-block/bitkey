import firmware
import Shared
@testable import Wallet
import XCTest

/// Pins how firmware command errors map to `NfcException` on iOS. Shared code branches on these
/// types, so they must match `toNfcException` in the Android `BitkeyW1Commands.android.kt`, which
/// has the same cases in `NfcExceptionMappingTests`.
class FirmwareCommandErrorMappingTests: XCTestCase {

    private func kotlinException(_ error: Error) -> NfcException? {
        (error as NSError).userInfo["KotlinException"] as? NfcException
    }

    func testInvalidStateMapsToTypedException() throws {
        let mapped = mapFirmwareCommandError(CommandError.InvalidState(message: "invalid state"))
        let exception = try XCTUnwrap(kotlinException(mapped) as? NfcException
            .CommandErrorInvalidState)
        XCTAssertEqual(exception.message, "Device rejected the command: invalid state")
        XCTAssertNotNil(exception.cause)
    }

    func testConfirmationMismatchMapsToTypedException() throws {
        let mapped = mapFirmwareCommandError(
            CommandError.ConfirmationMismatch(message: "confirmation version mismatch")
        )
        let exception = try XCTUnwrap(
            kotlinException(mapped) as? NfcException.CommandErrorConfirmationMismatch
        )
        XCTAssertEqual(exception.message, "Device rejected the command: confirmation mismatch")
        XCTAssertNotNil(exception.cause)
    }

    func testInvalidArgumentsMapsToTypedException() throws {
        let mapped = mapFirmwareCommandError(CommandError
            .InvalidArguments(message: "invalid arguments"))
        let exception = try XCTUnwrap(kotlinException(mapped) as? NfcException
            .CommandErrorInvalidArguments)
        XCTAssertEqual(exception.message, "Command arguments rejected")
        XCTAssertNotNil(exception.cause)
    }

    func testTypedExceptionsAreStillCommandErrors() {
        let mapped = mapFirmwareCommandError(CommandError.InvalidState(message: "invalid state"))
        XCTAssertNotNil(kotlinException(mapped) as? NfcException.CommandError)
    }

    func testOtherCommandErrorsStayGeneric() throws {
        let mapped = mapFirmwareCommandError(CommandError.Timeout(message: "timeout"))
        let exception = try XCTUnwrap(kotlinException(mapped) as? NfcException.CommandError)
        XCTAssertFalse(exception is NfcException.CommandErrorInvalidState)
        XCTAssertFalse(exception is NfcException.CommandErrorConfirmationMismatch)
        XCTAssertFalse(exception is NfcException.CommandErrorInvalidArguments)
    }

    func testConfirmationNotCompletedStaysTypedAsBefore() {
        let mapped = mapFirmwareCommandError(
            CommandError.ConfirmationNotCompleted(message: "confirmation not completed on device")
        )
        XCTAssertNotNil(kotlinException(mapped) as? NfcException.ConfirmationNotCompleted)
    }

    func testNonFirmwareErrorsAreReturnedAsIs() {
        let original = NSError(domain: "test", code: 1)
        XCTAssertTrue(mapFirmwareCommandError(original) as NSError === original)
    }
}
