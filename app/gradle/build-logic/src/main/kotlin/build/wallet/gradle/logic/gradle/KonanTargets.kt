package build.wallet.gradle.logic.gradle

import org.gradle.api.Project

data class KonanTargets(
  val iosArm64: Boolean,
  val iosSimulatorArm64: Boolean,
)

/**
 * Return configuration of native targets for iOS: arm64 for real devices and for the simulator.
 *
 * There is no x64 (Intel) simulator target, because Navigation 3 doesn't publish artifacts for
 * it. Building for the iOS simulator needs an Apple silicon Mac.
 */
fun Project.konanTargetsForIOS(): KonanTargets {
  val skipRealDevice = project.iosSkipRealDevice()
  val skipSimulator = project.iosSkipSimulator()
  require(!skipSimulator || !skipRealDevice) {
    "Can't skip compiling binaries for both iOS real device AND simulator. Update your gradle.properties."
  }

  val enableAllTargets = iosEnableAllTargets()
  return KonanTargets(
    iosArm64 = !skipRealDevice || enableAllTargets,
    iosSimulatorArm64 = !skipSimulator || enableAllTargets
  )
}

/**
 * Determine if shared XC Framework should skip building binaries for real iOS device.
 */
private fun Project.iosSkipRealDevice(): Boolean {
  return project.property("build.wallet.kmp.iosSkipRealDevice") == "true"
}

/**
 * Determine if shared XC Framework should skip building binaries for simulator.
 */
private fun Project.iosSkipSimulator(): Boolean {
  return project.property("build.wallet.kmp.iosSkipSimulator") == "true"
}

/**
 * Determine if all iOS targets should be registered.
 * Overrides any other configuration.
 *
 * The primary use cases are generating and verifying lock files because these tasks must have access to all configurations.
 */
private fun Project.iosEnableAllTargets(): Boolean {
  return project.findProperty("build.wallet.kmp.iosEnableAllTargets") == "true"
}
