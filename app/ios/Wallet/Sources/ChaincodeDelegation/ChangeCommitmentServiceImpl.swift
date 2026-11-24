import core
import Foundation
import Shared

class ChangeCommitmentServiceImpl: Shared.ChangeCommitmentService {
    private let commitmentCache = core.ChangeCommitmentCache()

    func changeOutputIndices(
        psbt: Shared.Psbt,
        keyset: Shared.ChangeCommitmentKeyset
    ) -> ChaincodeDelegationResult<Shared.ChangeCommitmentChangeOutputs> {
        ChaincodeDelegationResult {
            let indices = try commitmentCache.changeIndices(psbt: psbt.base64, keyset: keyset.toCore())
            return Shared.ChangeCommitmentChangeOutputs(indices: indices.map { KotlinLong(value: Int64($0)) })
        }
    }

    func changeCommitmentRoot(
        keyset: Shared.ChangeCommitmentKeyset,
        window: Shared.ChangeCommitmentWindow
    ) -> ChaincodeDelegationResult<NSString> {
        guard window.isValid() else { return invalidWindow() }
        return ChaincodeDelegationResult {
            try commitmentCache.root(keyset: keyset.toCore(), window: window.toCore()) as NSString
        }
    }

    func psbtWithChangeProofs(
        psbt: Shared.Psbt,
        keyset: Shared.ChangeCommitmentKeyset,
        commitment: Shared.ChangeCommitmentState
    ) -> ChaincodeDelegationResult<NSString> {
        if !commitment.window.isValid() { return invalidWindow() }
        return ChaincodeDelegationResult {
            try commitmentCache.psbtWithProofs(
                psbt: psbt.base64,
                keyset: keyset.toCore(),
                state: core.ChangeCommitmentState(root: commitment.root, window: commitment.window.toCore())
            ) as NSString
        }
    }

    func clearChangeCommitmentCache() {
        commitmentCache.clear()
    }

    private func invalidWindow() -> ChaincodeDelegationResult<NSString> {
        commitmentCache.clear()
        return ChaincodeDelegationResultErr(error: Shared.ChaincodeDelegationError.ChangeCommitmentInvalidState(
            cause: nil, message: "Invalid change commitment range or version"
        ))
    }
}

private extension Shared.ChangeCommitmentKeyset {
    func toCore() -> core.ChangeCommitmentKeyset {
        core.ChangeCommitmentKeyset(
            keysetId: keysetId,
            appAccountDpub: appAccountDpub.dpub,
            serverRootXpub: serverRootXpub,
            hwDpub: hwAccountDpub.dpub
        )
    }
}

private extension Shared.ChangeCommitmentWindow {
    // Call only after isValid() so narrowing cannot wrap or trap.
    func toCore() -> core.ChangeCommitmentWindow {
        core.ChangeCommitmentWindow(
            rangeStart: UInt32(rangeStart), rangeEnd: UInt32(rangeEnd),
            leafVersion: UInt8(leafVersion), maxWindow: UInt32(supportedWindowSize)
        )
    }
}
