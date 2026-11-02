package build.wallet.bitcoin.transactions

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.ByteString.Companion.toByteString
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * A relay to the regtest Electrum backend that also reports a substitute transaction as
 * unconfirmed in the history of the given scripts, and serves it when asked.
 */
class SubstitutingElectrumProxy(
  private val upstreamPort: Int = 8101,
) : AutoCloseable {
  class Substitution(
    val txid: String,
    val transaction: ByteArray,
    scripts: List<ByteArray>,
  ) {
    val scriptHashes = scripts.map { it.toByteString().sha256().toByteArray().reversedArray().toHex() }.toSet()
  }

  @Volatile
  var substitution: Substitution? = null

  private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
  private val sockets = ConcurrentHashMap.newKeySet<Socket>()

  val port: Int get() = server.localPort

  init {
    thread(isDaemon = true, name = "substituting-electrum-proxy") {
      while (!server.isClosed) {
        val client = runCatching { server.accept() }.getOrNull() ?: break
        relay(client)
      }
    }
  }

  private fun relay(client: Socket) {
    val upstream = Socket(InetAddress.getLoopbackAddress(), upstreamPort)
    sockets += client
    sockets += upstream
    // The method and params of each request this connection sent, by request id.
    val requests = ConcurrentHashMap<String, JsonObject>()

    thread(isDaemon = true) {
      pump(client, upstream) { message ->
        message.requests().forEach { request ->
          request["id"]?.let { requests[it.toString()] = request }
        }
        message
      }
    }
    thread(isDaemon = true) {
      pump(upstream, client) { message ->
        when (message) {
          is JsonArray -> JsonArray(message.map { substitute(it.jsonObject, requests) })
          is JsonObject -> substitute(message, requests)
          else -> message
        }
      }
    }
  }

  private fun pump(
    from: Socket,
    to: Socket,
    transform: (JsonElement) -> JsonElement,
  ) {
    runCatching {
      val reader = BufferedReader(InputStreamReader(from.getInputStream()))
      val writer = PrintWriter(to.getOutputStream(), true)
      while (true) {
        val line = reader.readLine() ?: break
        writer.print(transform(Json.parseToJsonElement(line)).toString() + "\n")
        writer.flush()
      }
    }
    from.close()
    to.close()
  }

  private fun substitute(
    response: JsonObject,
    requests: Map<String, JsonObject>,
  ): JsonObject {
    val substitution = substitution ?: return response
    val id = response["id"] ?: return response
    val request = requests[id.toString()] ?: return response
    val method = request["method"]?.jsonPrimitive?.content
    val firstParam = request["params"]?.jsonArray?.firstOrNull()?.jsonPrimitive?.content
    val result = when {
      method == "blockchain.scripthash.get_history" && firstParam in substitution.scriptHashes -> {
        val history = response["result"]?.jsonArray ?: return response
        JsonArray(
          history + buildJsonObject {
            put("tx_hash", JsonPrimitive(substitution.txid))
            put("height", JsonPrimitive(0))
          }
        )
      }
      method == "blockchain.transaction.get" && firstParam == substitution.txid ->
        JsonPrimitive(substitution.transaction.toHex())
      else -> return response
    }
    return buildJsonObject {
      put("jsonrpc", JsonPrimitive("2.0"))
      put("id", id)
      put("result", result)
    }
  }

  override fun close() {
    server.close()
    sockets.forEach { it.close() }
  }
}

private fun JsonElement.requests(): List<JsonObject> =
  when (this) {
    is JsonArray -> map { it.jsonObject }
    is JsonObject -> listOf(this)
    else -> emptyList()
  }

internal fun ByteArray.toHex() = joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
