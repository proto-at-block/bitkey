package build.wallet.firmware

import bitkey.account.HardwareType
import build.wallet.firmware.FirmwareMetadata.FirmwareSlot
import build.wallet.firmware.HwKeyConfig.DEV
import build.wallet.firmware.HwKeyConfig.PROD
import build.wallet.firmware.HwKeyConfig.UNKNOWN
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

enum class HwKeyConfig {
  DEV,
  PROD,
  UNKNOWN,
}

@Serializable
enum class McuRole {
  @SerialName("core")
  CORE,

  @SerialName("uxc")
  UXC,
}

@Serializable
enum class McuName {
  @SerialName("efr32")
  EFR32,

  @SerialName("stm32u5")
  STM32U5,
}

data class TemplateMatchStats(
  val passCount: Long,
  val firmwareVersion: String,
) {
  override fun toString(): String {
    return "passCount: $passCount, firmwareVersion: $firmwareVersion"
  }
}

data class BioMatchStats(
  val passCounts: List<TemplateMatchStats>,
  val failCount: Long,
) {
  override fun toString(): String {
    return passCounts.mapIndexed { index, templateMatchStats ->
      "passCounts[$index]: $templateMatchStats"
    }.joinToString(", ") + ", failCount: $failCount"
  }
}

data class McuInfo(
  val mcuRole: McuRole,
  val mcuName: McuName,
  val firmwareVersion: String,
  /** Per-MCU active slot for delta FWUP patch selection. Null for older firmware. */
  val activeSlot: FirmwareMetadata.FirmwareSlot? = null,
) {
  override fun toString(): String {
    val role = mcuRole.name
    val name = mcuName.name
    val slot = activeSlot?.name ?: "?"
    return "role: $role, name: $name, firmwareVersion: $firmwareVersion, activeSlot: $slot"
  }
}

/**
 * @version Firmware version number.
 * @serial Hardware's top-level (assembly) serial number.
 * @swType Firmware build variant.
 * @hwRevision Hardware variant (e.g. dvt, evt).
 * @activeSlot Active firmware slot (A or B).
 * @batteryCharge Battery state of charge in whole percent (the Rust layer truncates the firmware's
 *   millipercent value). W1 firmware 1.0.65 and below under-reports; see [batteryChargeForUninitializedModelGauge].
 * @vCell Battery voltage in millivolts.
 * @avgCurrentMa Average current draw in milliamps.
 * @batteryCycles Raw fuel gauge cycle counter (the MAX17262 Cycles register), in hundredths of a
 *   charge cycle. Use [batteryCycleCount] for the number of cycles.
 * @secureBootConfig Secure boot configuration.
 * @timeRetrieved Time this information was retrieved in Unix epoch seconds.
 * @bioMatchStats Fingerprint match statistics. This field SHOULD NOT be persisted. It should only be used for telemetry.
 * @mcuInfo Information about the MCUs present in the device.
 */
data class FirmwareDeviceInfo(
  val version: String,
  val serial: String,
  val swType: String,
  val hwRevision: String,
  val activeSlot: FirmwareSlot,
  val batteryCharge: Double,
  val vCell: Long,
  val avgCurrentMa: Long, // Signed
  val batteryCycles: Long,
  val secureBootConfig: SecureBootConfig,
  val timeRetrieved: Long,
  val bioMatchStats: BioMatchStats?,
  val mcuInfo: List<McuInfo>,
) {
  /**
   * Detects the hardware type from the hardware revision string.
   * Hardware revision format:
   * - W1: "{product}-{stage}" (e.g., "w1a-dvt")
   * - W3: "{product}-{mcu}-{stage}" (e.g., "w3a-core-evt")
   */
  fun hardwareType(): HardwareType {
    return when {
      hwRevision.startsWith("w3", ignoreCase = true) -> HardwareType.W3
      hwRevision.startsWith("w1", ignoreCase = true) -> HardwareType.W1
      else -> HardwareType.W1 // Default to W1 for unknown/legacy hardware
    }
  }

  // Transform a hwRevision like 'w1a-dvt' to 'dvt'.
  private fun hwRevisionWithoutProduct() = hwRevision.split("-").last()

  /**
   * Transform a W3 hwRevision like 'w3a-core-evt' to 'w3a-evt' (removes MCU part).
   * Format: {product}-{mcu}-{stage} → {product}-{stage}
   */
  private fun w3HwRevisionWithoutMcu(): String {
    val parts = hwRevision.split("-")
    return if (parts.size >= 3) {
      "${parts.first()}-${parts.last()}"
    } else {
      hwRevision // Fallback if format doesn't match
    }
  }

  /**
   * Determine the hardware key config (DEV/PROD) from the W3 serial number's
   * EIF (Engineering Information Field) at index 10.
   *
   * EIF-Based Firmware Update Selection (4-way split: DEV/PROD x FWUP/NO_FWUP):
   *   DEV fused, no firmware update:           1, 3, 4, 8, 9
   *   DEV fused, get customer FWUP:            (none)
   *   PROD fused, no firmware update (mfgtest): 5, A
   *   PROD fused, get customer FWUP:           2, 6, 7
   */
  private fun w3HwConfigFromSerial(): HwKeyConfig {
    if (serial.length <= 10) return UNKNOWN
    return when (serial[10].uppercaseChar()) {
      // PROD fused (customer FWUP: 2, 6, 7; mfgtest/no FWUP: 5, A)
      '2', '5', '6', '7', 'A' -> PROD
      // DEV fused: 1, 3, 4, 8, 9
      else -> DEV
    }
  }

  /**
   * Determine the hardware key config (DEV/PROD) from the W1 serial number's
   * engineering flag at index 10.
   *
   * For DVT: 8 || 9 == prod
   * For MP: 0 == prod
   * But, MP units may have FW with dvt in the name.
   */
  private fun w1HwConfigFromSerial(): HwKeyConfig {
    if (serial.length <= 10) return UNKNOWN
    return when (serial[10]) {
      '8', '9', '0' -> PROD
      else -> DEV
    }
  }

  private fun hwConfig(): HwKeyConfig =
    when (secureBootConfig) {
      SecureBootConfig.DEV -> DEV
      SecureBootConfig.PROD -> PROD
      else -> {
        // Fall back to checking the serial number for firmware versions
        // that don't report secureBootConfig.
        when {
          hardwareType() == HardwareType.W3 -> w3HwConfigFromSerial()
          hwRevision.contains("dvt") -> w1HwConfigFromSerial()
          swType.endsWith("-dev") -> DEV
          swType.endsWith("-prod") -> PROD
          else -> UNKNOWN
        }
      }
    }

  /**
   * Returns the hardware version string used for querying Memfault for firmware updates.
   * For W1: returns stage only (e.g., "dvt" or "dvt-prod") - preserves existing format
   * For W3: returns <product>-<stage>-<config> (e.g., "w3a-evt-dev" or "w3a-evt-prod")
   *         Input hwRevision is "w3a-core-evt", MCU part is stripped.
   */
  fun fwupHwVersion(): String {
    val base = if (hardwareType() == HardwareType.W3) w3HwRevisionWithoutMcu() else hwRevisionWithoutProduct()
    return when {
      hardwareType() == HardwareType.W3 -> when (hwConfig()) {
        PROD -> "$base-prod"
        DEV, UNKNOWN -> "$base-dev"
      }
      else -> when (hwConfig()) {
        PROD -> "$base-prod"
        DEV, UNKNOWN -> base
      }
    }
  }

  fun batteryChargeForUninitializedModelGauge(): Int {
    // The reported battery percent from firmware 1.0.65 and below is wrong for W1 hardware.
    //
    // This roughly corrects the reported battery charge to represent something closer to the actual
    // charge. Most importantly, this helps make it more clear in the UI that the battery is
    // actually full.
    //
    // W3 has a properly initialized model gauge, so no correction is needed.
    val charge = if (hardwareType() == HardwareType.W3) {
      batteryCharge
    } else {
      (batteryCharge * (100.0 / 85))
    }
    return charge.coerceAtMost(100.0).toInt()
  }

  /**
   * Charge cycles counted by the fuel gauge. The gauge counts in hundredths of a cycle, so a raw
   * [batteryCycles] of 400 is 4 cycles. Not a lifetime count: firmware resets it to 0 whenever the
   * fuel gauge power-on resets (e.g. after the battery fully drains).
   */
  fun batteryCycleCount(): Double = batteryCycles / 100.0

  fun mcuInfo(): String = mcuInfo.joinToString("/") { "${it.mcuRole}:${it.firmwareVersion}" }
}
