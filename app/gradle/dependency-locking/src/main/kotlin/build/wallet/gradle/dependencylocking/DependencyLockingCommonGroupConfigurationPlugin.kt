package build.wallet.gradle.dependencylocking

import build.wallet.gradle.dependencylocking.extension.DependencyLockingExtension
import build.wallet.gradle.dependencylocking.extension.commonDependencyLockingGroups
import build.wallet.gradle.dependencylocking.util.ifMatches
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure

/**
 * Plugin to set up a common configuration for our custom Gradle dependency locking.
 */
class DependencyLockingCommonGroupConfigurationPlugin : Plugin<Project> {
  override fun apply(target: Project) {
    target.applyCommonLockingConfiguration()
  }

  private fun Project.applyCommonLockingConfiguration() {
    extensions.configure<DependencyLockingExtension> {
      configureGradleBuildscriptConfigurations()
      configureBuildConfigurations()
    }
  }

  private fun DependencyLockingExtension.configureGradleBuildscriptConfigurations() {
    project.buildscript.configurations.configureEach {
      ifMatches { nameIs("classpath") } then {
        dependencyLockingGroup.set(commonDependencyLockingGroups.gradlePlugins)
      }
    }
  }

  private fun DependencyLockingExtension.configureBuildConfigurations() {
    project.configurations.configureEach {
      ifMatches {
        nameContains("compilerPlugin")
        nameContains("kotlinInternal")
        nameContains("swiftExport")
        nameIs(
          "kotlinBuildToolsApiClasspath",
          "kotlinCompilerClasspath",
          "kotlinKlibCommonizerClasspath",
          "kotlin-extension",
          "kotlinBouncyCastleConfiguration"
        )
      } then {
        dependencyLockingGroup.set(commonDependencyLockingGroups.kotlinCompiler)
      }

      ifMatches {
        nameEndsWith(
          "runtimeClasspath",
          "compileClasspath",
          "compilationApi",
          "Klibraries",
          "metadata",
          "frameworkExport",
          "CInterop",
          "kspClasspath",
          "ProcessorClasspath",
          "layoutlibRuntime",
          "DependenciesMetadata"
        )
        nameEndsWith("BenchmarkGenerateCP")
        nameContains("PluginClasspath")
        nameContains("protoSource") // Wire 5.x: protoSource, protoSource2, etc.
        nameContains("swiftPMDependencies") // Kotlin 2.4 SwiftPM import metadata
        nameIs(
          "androidApis",
          "protoPath",
          "protoProjectDependenciesJvm",
          "nativePlatform",
          "androidTestUtil"
        )
      } then {
        dependencyLockingGroup.set(commonDependencyLockingGroups.buildClasspath)
      }

      ifMatches {
        nameContains("annotationProcessor")
        nameIs("coreLibraryDesugaring", "androidJdkImage", "composeMappingProducerClasspath")
      } then {
        dependencyLockingGroup.set(commonDependencyLockingGroups.buildToolchain)
      }

      ifMatches {
        nameContains("kotlinScript")
      } then {
        dependencyLockingGroup.set(commonDependencyLockingGroups.kotlinScript)
      }

      ifMatches {
        // Linter does not affect the build
        nameContains("lint")
        nameIs("detekt", "detektPlugins")
      } then {
        isLocked.set(false)
      }

      ifMatches {
        // AGP's Unified Test Platform classpaths, which aren't part of the app.
        nameContains("_internal-unified-test")
        nameIs("unified-test-platform-gradle-work-action")
        // KGP pins this to its own Kotlin version and only ABI validation, which we don't use, reads it.
        nameIs("kotlinNativeBundleConfiguration", "kotlinAbiValidationCompatClasspath")
        nameEndsWith(
          "DependencySources",
          "COMPOSE_SKIKO_JS_WASM_RUNTIME",
          "layoutlibResources"
        )
        nameContains("composeHotReload")
      } then {
        isLocked.set(false)
      }

      // Gobley creates internal configurations for managing Rust build artifacts
      // (e.g., "linuxArm64RustRuntimeAndroidUnitTestDebug", "uniFfiConfiguration").
      // These contain no actual Maven/Gradle dependencies - Rust deps are locked via Cargo.lock.
      // Scoped to :rust:bdk-ffi to avoid accidentally excluding unrelated configurations.
      if (project.path == ":rust:bdk-ffi") {
        ifMatches {
          nameContains("Rust")
          nameContains("uniFfi")
        } then {
          isLocked.set(false)
        }
      }
    }
  }
}
