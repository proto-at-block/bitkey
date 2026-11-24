package build.wallet.bitkey.f8e

import dev.zacsweers.redacted.annotations.Redacted
import kotlinx.datetime.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** The server's single active commitment for a private spending keyset. */
@Serializable
data class ChangeCommitment(
  @Redacted val root: String,
  @SerialName("range_start") val rangeStart: Long,
  @SerialName("range_end") val rangeEnd: Long,
  @SerialName("leaf_version") val leafVersion: Int,
  @SerialName("registered_at") val registeredAt: Instant,
) {
  init {
    require(root.length == 64 && root.all { it in '0'..'9' || it in 'a'..'f' }) {
      "Invalid change commitment root"
    }
    require(rangeStart >= 0 && rangeStart < rangeEnd && rangeEnd <= 0x80000000L) {
      "Invalid change commitment range"
    }
    require(leafVersion == 1) { "Unsupported change commitment leaf version" }
  }
}
