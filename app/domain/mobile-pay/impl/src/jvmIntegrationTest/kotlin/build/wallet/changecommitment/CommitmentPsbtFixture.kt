package build.wallet.changecommitment

import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.decodeHex

/** Minimal fixture editor: never allocates a wallet index or implements proof construction. */
internal data class CommitmentPsbtFixture(
  val globals: Map<ByteString, ByteString>,
  val inputs: List<Map<ByteString, ByteString>>,
  val outputs: List<Map<ByteString, ByteString>>,
) {
  val unsignedTransaction: ByteString get() = globals.getValue("00".decodeHex())

  fun serialize(): String = Buffer().apply {
    write("70736274ff".decodeHex())
    (listOf(globals) + inputs + outputs).forEach { map ->
      map.forEach { (key, value) ->
        compactSize(key.size)
        write(key)
        compactSize(value.size)
        write(value)
      }
      writeByte(0)
    }
  }.readByteString().base64()

  fun withInputSignature(publicKey: ByteString, signature: ByteString): CommitmentPsbtFixture = copy(
    inputs = inputs.mapIndexed { index, input ->
      if (index == 0) input + (Buffer().writeByte(2).write(publicKey).readByteString() to signature)
      else input
    }
  )

  /** Reorders existing outputs and changes a value like a reconstructed fee-bump transaction. */
  fun reorderedWithFeeBump(): CommitmentPsbtFixture {
    val transaction = Buffer().write(unsignedTransaction)
    val version = transaction.readByteString(4)
    val count = transaction.compactSize()
    val ins = (0 until count).map { transaction.input() }
    val outCount = transaction.compactSize()
    val outs = (0 until outCount).map {
      val amount = transaction.readLongLe()
      val script = transaction.readByteString(transaction.compactSize().toLong())
      amount to script
    }.reversed()
    val locktime = transaction.readByteString(4)
    check(transaction.exhausted())
    val updated = Buffer().apply {
      write(version)
      compactSize(ins.size)
      ins.forEach { write(it) }
      compactSize(outs.size)
      outs.forEachIndexed { index, (amount, script) ->
        writeLongLe(if (index == 0) amount - 100 else amount)
        compactSize(script.size)
        write(script)
      }
      write(locktime)
    }.readByteString()
    return copy(globals = globals + ("00".decodeHex() to updated), outputs = outputs.reversed())
  }

  companion object {
    val proofKey: ByteString = "fc044343445401".decodeHex()

    fun parse(base64: String): CommitmentPsbtFixture {
      val source = Buffer().write(requireNotNull(base64.decodeBase64()))
      check(source.readByteString(5) == "70736274ff".decodeHex())
      val globals = source.map()
      val tx = Buffer().write(globals.getValue("00".decodeHex()))
      tx.skip(4)
      val inputCount = tx.compactSize()
      repeat(inputCount) { tx.input() }
      val outputCount = tx.compactSize()
      return CommitmentPsbtFixture(
        globals, List(inputCount) { source.map() }, List(outputCount) { source.map() }
      ).also { check(source.exhausted()) }
    }

    private fun Buffer.map(): Map<ByteString, ByteString> = buildMap {
      while (true) {
        val size = compactSize()
        if (size == 0) break
        val key = readByteString(size.toLong())
        put(key, readByteString(compactSize().toLong()))
      }
    }

    private fun Buffer.input(): ByteString = Buffer().apply {
      write(this@input.readByteString(36))
      val scriptSize = this@input.compactSize()
      compactSize(scriptSize)
      write(this@input.readByteString(scriptSize.toLong()))
      write(this@input.readByteString(4))
    }.readByteString()

    private fun Buffer.compactSize(): Int = when (val first = readByte().toInt() and 255) {
      253 -> readShortLe().toInt() and 65535
      254 -> readIntLe().also { check(it >= 0) }
      255 -> error("Fixture is too large")
      else -> first
    }

    private fun Buffer.compactSize(size: Int) {
      if (size < 253) writeByte(size) else {
        check(size <= 65535)
        writeByte(253)
        writeShortLe(size)
      }
    }
  }
}
