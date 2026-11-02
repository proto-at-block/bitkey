import core
import Foundation
import Shared

class FeeBumpVerifierImpl: Shared.FeeBumpVerifier {
    func verify(request: FeeBumpVerificationRequest) -> FeeBumpVerification {
        // Kotlin/Native exports PascalCase enum entries in lowercase.
        let rejection: FeeBumpRejection
        switch core.verifyFeeBump(request: request.toCore()) {
        case .approved: return FeeBumpVerificationApproved.shared
        case .malformedTransaction: rejection = .malformedtransaction
        case .txidMismatch: rejection = .txidmismatch
        case .duplicateInput: rejection = .duplicateinput
        case .invalidOutpoint: rejection = .invalidoutpoint
        case .notWalletInput: rejection = .notwalletinput
        case .nonEmptyScriptSig: rejection = .nonemptyscriptsig
        case .unexpectedWitnessShape: rejection = .unexpectedwitnessshape
        case .nonDefaultSighash: rejection = .nondefaultsighash
        case .invalidSignature: rejection = .invalidsignature
        case .missingData: rejection = .missingdata
        case .limitExceeded: rejection = .limitexceeded
        case .replacementRejected: rejection = .replacementrejected
        case .invalidDescriptor: rejection = .invaliddescriptor
        case .invalidRequest: rejection = .invalidrequest
        }
        return FeeBumpVerificationRejected(reason: rejection)
    }
}

private extension FeeBumpVerificationRequest {
    func toCore() -> FeeBumpRequest {
        return FeeBumpRequest(
            originalTxid: originalTxid,
            originalTx: originalTx.toData(),
            parentTxs: parentTxs.map { $0.toData() },
            descriptors: [
                walletDescriptor.receivingDescriptor.raw,
                walletDescriptor.changeDescriptor.raw,
            ],
            network: walletDescriptor.networkType.coreNetwork,
            replacement: replacementPsbt
        )
    }
}
