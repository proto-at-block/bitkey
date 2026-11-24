import core
import Foundation
import Shared

extension Shared.ChaincodeDelegationError {
    /**
     * Maps `ChaincodeDelegationError` type from `core` to KMP `Shared.ChaincodeDelegationError` type.
     */
    static func create(_ error: Error) -> Shared.ChaincodeDelegationError {
        if let commitmentError = error as? core.AppChangeCommitmentError {
            let throwable = NSErrorKt.asThrowable(error)
            switch commitmentError {
            case let .InvalidState(reason):
                return ChangeCommitmentInvalidState(cause: throwable, message: reason)
            case .RootMismatch:
                return ChangeCommitmentRootMismatch(cause: throwable, message: "Registered root differs from local tree")
            case let .OutOfWindow(index, rangeStart, rangeEnd):
                return ChangeCommitmentOutOfWindow(
                    index: Int64(index), rangeStart: Int64(rangeStart), rangeEnd: Int64(rangeEnd),
                    cause: throwable, message: "Change index is outside the registered range"
                )
            case let .InvalidOutput(reason):
                return ChangeCommitmentInvalidOutput(cause: throwable, message: reason)
            case let .Derivation(reason):
                return TweakComputation(cause: throwable, message: reason)
            }
        }
        guard let coreSigningError = error as? core.ChaincodeDelegationError else {
            return Unknown(cause: NSErrorKt.asThrowable(error), message: error.localizedDescription)
        }
        // Convert Swift Error to Kotlin Throwable.
        let throwable = NSErrorKt.asThrowable(error)

        switch coreSigningError {
        case let .KeyDerivation(reason: reason):
            return KeyDerivation(cause: throwable, message: reason)
        case let .TweakComputation(reason: reason):
            return TweakComputation(cause: throwable, message: reason)
        case let .InvalidPsbt(reason: reason):
            return InvalidPsbt(cause: throwable, message: reason)
        case let .UnknownKey(fingerprint: fingerprint):
            return UnknownKey(cause: throwable, message: "Unknown fingerprint: \(fingerprint)")
        case let .KeyMismatch(expected: expected, actual: actual):
            return KeyMismatch(
                cause: throwable,
                message: "Expected: \(expected), Actual: \(actual)"
            )
        }
    }
}
