package build.wallet.chaincode.delegation

import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.rust.core.ChangeCommitmentCache
import build.wallet.rust.core.ChangeCommitmentKeyset as CoreChangeCommitmentKeyset
import build.wallet.rust.core.ChangeCommitmentState as CoreChangeCommitmentState
import build.wallet.rust.core.ChangeCommitmentWindow as CoreChangeCommitmentWindow

@BitkeyInject(AppScope::class)
class ChangeCommitmentServiceImpl : ChangeCommitmentService {
  private val commitmentCache = ChangeCommitmentCache()

  override fun changeOutputIndices(
    psbt: build.wallet.bitcoin.transactions.Psbt,
    keyset: ChangeCommitmentKeyset,
  ): ChaincodeDelegationResult<ChangeCommitmentChangeOutputs> =
    runCatchingChaincodeDelegationError {
      ChangeCommitmentChangeOutputs(
        commitmentCache.changeIndices(psbt.base64, keyset.toCore()).map { it.toLong() }
      )
    }

  override fun changeCommitmentRoot(
    keyset: ChangeCommitmentKeyset,
    window: ChangeCommitmentWindow,
  ): ChaincodeDelegationResult<String> {
    if (!window.isValid()) return invalidWindow()
    return runCatchingChaincodeDelegationError {
      commitmentCache.root(keyset.toCore(), window.toCore())
    }
  }

  override fun psbtWithChangeProofs(
    psbt: build.wallet.bitcoin.transactions.Psbt,
    keyset: ChangeCommitmentKeyset,
    commitment: ChangeCommitmentState,
  ): ChaincodeDelegationResult<String> {
    if (!commitment.window.isValid()) return invalidWindow()
    return runCatchingChaincodeDelegationError {
      commitmentCache.psbtWithProofs(
        psbt = psbt.base64,
        keyset = keyset.toCore(),
        state = CoreChangeCommitmentState(commitment.root, commitment.window.toCore())
      )
    }
  }

  override fun clearChangeCommitmentCache() = commitmentCache.clear()

  private fun invalidWindow(): ChaincodeDelegationResult<String> {
    commitmentCache.clear()
    return ChaincodeDelegationResult.Err(
      ChaincodeDelegationError.ChangeCommitmentInvalidState(null, "Invalid change commitment range or version")
    )
  }

  private fun ChangeCommitmentKeyset.toCore() = CoreChangeCommitmentKeyset(
    keysetId = keysetId,
    appAccountDpub = appAccountDpub.dpub,
    serverRootXpub = serverRootXpub,
    hwDpub = hwAccountDpub.dpub
  )

  private fun ChangeCommitmentWindow.toCore() = CoreChangeCommitmentWindow(
    rangeStart = rangeStart.toUInt(),
    rangeEnd = rangeEnd.toUInt(),
    leafVersion = leafVersion.toUByte(),
    maxWindow = ChangeCommitmentWindow.SUPPORTED_WINDOW_SIZE.toUInt()
  )
}
