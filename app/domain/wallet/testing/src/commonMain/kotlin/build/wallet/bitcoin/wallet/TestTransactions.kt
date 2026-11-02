package build.wallet.bitcoin.wallet

class TestTxIn(val prevTxid: ByteArray, val vout: Int, val witness: List<ByteArray>)

class TestTxOut(val value: Long, val script: ByteArray)

/**
 * Consensus-serializes a version 2 transaction that signals RBF on every input. Uses the segwit
 * encoding only when some input has a witness.
 */
fun serializeTestTransaction(
  inputs: List<TestTxIn>,
  outputs: List<TestTxOut>,
): ByteArray {
  val hasWitness = inputs.any { it.witness.isNotEmpty() }
  val bytes = mutableListOf<Byte>()
  fun le(value: Long, size: Int) = repeat(size) { bytes += (value shr (8 * it)).toByte() }
  fun varBytes(data: ByteArray) {
    check(data.size < 0xfd)
    bytes += data.size.toByte()
    bytes += data.toList()
  }

  le(2, 4)
  if (hasWitness) bytes += listOf(0x00, 0x01)
  bytes += inputs.size.toByte()
  inputs.forEach {
    bytes += it.prevTxid.toList()
    le(it.vout.toLong(), 4)
    varBytes(ByteArray(0))
    le(0xFFFFFFFDL, 4)
  }
  bytes += outputs.size.toByte()
  outputs.forEach {
    le(it.value, 8)
    varBytes(it.script)
  }
  if (hasWitness) {
    inputs.forEach { input ->
      bytes += input.witness.size.toByte()
      input.witness.forEach(::varBytes)
    }
  }
  le(0, 4)
  return bytes.toByteArray()
}
