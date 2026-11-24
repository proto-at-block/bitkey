package build.wallet.chaincode.delegation

import build.wallet.bitcoin.transactions.Psbt

class ChangeCommitmentServiceFake : ChangeCommitmentService {
  var changeOutputIndicesResult: ChaincodeDelegationResult<ChangeCommitmentChangeOutputs> =
    ChaincodeDelegationResult.Ok(ChangeCommitmentChangeOutputs(emptyList()))
  val changeOutputIndicesCalls = mutableListOf<Psbt>()

  override fun changeOutputIndices(
    psbt: Psbt,
    keyset: ChangeCommitmentKeyset,
  ): ChaincodeDelegationResult<ChangeCommitmentChangeOutputs> {
    changeOutputIndicesCalls += psbt
    return changeOutputIndicesResult
  }

  var changeCommitmentRootResult: ChaincodeDelegationResult<String> = ChaincodeDelegationResult.Ok("00".repeat(32))
  var psbtWithChangeProofsResult: ChaincodeDelegationResult<String> = ChaincodeDelegationResult.Ok("psbt-with-change-proofs")
  val changeProofCalls = mutableListOf<Triple<Psbt, ChangeCommitmentKeyset, ChangeCommitmentState>>()
  var cacheClearCount = 0

  override fun changeCommitmentRoot(
    keyset: ChangeCommitmentKeyset,
    window: ChangeCommitmentWindow,
  ): ChaincodeDelegationResult<String> = changeCommitmentRootResult

  override fun psbtWithChangeProofs(
    psbt: Psbt,
    keyset: ChangeCommitmentKeyset,
    commitment: ChangeCommitmentState,
  ): ChaincodeDelegationResult<String> {
    changeProofCalls += Triple(psbt, keyset, commitment)
    return psbtWithChangeProofsResult
  }

  override fun clearChangeCommitmentCache() {
    cacheClearCount++
  }

  fun reset() {
    changeOutputIndicesResult =
      ChaincodeDelegationResult.Ok(ChangeCommitmentChangeOutputs(emptyList()))
    changeOutputIndicesCalls.clear()
    changeCommitmentRootResult = ChaincodeDelegationResult.Ok("00".repeat(32))
    psbtWithChangeProofsResult = ChaincodeDelegationResult.Ok("psbt-with-change-proofs")
    changeProofCalls.clear()
    cacheClearCount = 0
  }
}
