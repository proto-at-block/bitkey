package build.wallet.gradle.logic.ksp

import build.wallet.gradle.logic.KotlinMultiplatformPlugin
import build.wallet.gradle.logic.android
import build.wallet.gradle.logic.gradle.kotlin
import build.wallet.gradle.logic.gradle.requirePlugin
import build.wallet.gradle.logic.gradle.sourceSets
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.dependencies
import org.gradle.kotlin.dsl.getByType
import com.google.devtools.ksp.gradle.KspExtension as GoogleKspExtension

/**
 * Configures platform-specific KSP code generation. Adds generated KSP code directories to
 * sources (for each added KSP target per available KMP target).
 *
 * See https://kotlinlang.org/docs/ksp-multiplatform.html.
 *
 * KSP processors can be configured using `buildLogic` DLS:
 *
 * ```kotlin
 * plugins {
 *   id("build.wallet.kmp")
 *   id("build.wallet.ksp")
 * }
 *
 * kotlin {
 *   allTargets()
 * }
 *
 * buildLogic {
 *   ksp {
 *     // Specify KSP processors
 *     processors(
 *       project.gradle.myCustomProcessor, // as project dep
 *       libs.externalProcessor.get(), // as lib dep
 *     )
 *
 *     // Optional: specify KSP targets. By default KSP is enabled for all available targets.
 *     targets(ios = true) // In this case, KSP is only enabled for iOS target.
 *   }
 * }
 * ```
 */
internal class KspPlugin : Plugin<Project> {
  override fun apply(target: Project) {
    target.run {
      pluginManager.requirePlugin(KotlinMultiplatformPlugin.ID)
      pluginManager.apply("com.google.devtools.ksp")

      val extension = extensions.create("kspExtension", KspExtension::class.java)

      // KMP targets are configured after project is evaluated by our KotlinMultiplatformExtension,
      // so we need to add KSP dependencies and generated source directories in `afterEvaluate` block.
      afterEvaluate {
        val processors = extension.processors.get()
        addProcessors(processors)
        addGeneratedDirs(processors)

        val ksp = extensions.getByType<GoogleKspExtension>()
        extension.args.get()
          .forEach { (key, value) ->
            ksp.arg(key, value)
          }
      }
    }
  }

  /**
   * Adds KSP-generated source directories to the project’s source sets.
   *
   * These generated sources need to be registered in the appropriate source sets (e.g., `jvmMain`,
   * `androidMain`, `iosMain`) so that they are available for compilation.
   */
  private fun Project.addGeneratedDirs(processors: Set<KspProcessorConfig>) {
    val hasAndroidSources = processors.any { it.android }
    val hasJvmSources = processors.any { it.jvm }
    val hasIosSources = processors.any { it.ios }

    val kspGeneratedDir = "${layout.buildDirectory.get()}/generated/ksp"
    kotlin {
      sourceSets {
        if (hasJvmSources) {
          findByName("jvmMain")?.apply {
            kotlin.srcDir("$kspGeneratedDir/jvm/jvmMain/kotlin")
          }
        }

        if (hasAndroidSources) {
          findByName("androidMain")?.apply {
            if (usesKmpAndroidLibrary) {
              kotlin.srcDir("$kspGeneratedDir/android/androidMain/kotlin")
            } else {
              // Add appropriate source directory based on Android build type (release or debug)
              project.android {
                // Not `sourceSets {}`: AGP 9 removed that overload, so the block would bind to the
                // enclosing Kotlin source sets.
                sourceSets.getByName("debug").kotlin.srcDir("$kspGeneratedDir/android/androidDebug/kotlin")
                sourceSets.getByName("release").kotlin.srcDir("$kspGeneratedDir/android/androidRelease/kotlin")
              }
            }
          }
        }

        if (hasIosSources) {
          findByName("iosMain")?.apply {
            kotlin.srcDir("$kspGeneratedDir/ios/iosMain/kotlin")
          }
          findByName("iosArm64Main")?.apply {
            kotlin.srcDir("$kspGeneratedDir/iosArm64/iosArm64Main/kotlin")
          }
          findByName("iosSimulatorArm64Main")?.apply {
            kotlin.srcDir("$kspGeneratedDir/iosSimulatorArm64/iosSimulatorArm64Main/kotlin")
          }
        }
      }
    }
  }

  /**
   * Adds KSP processors to the relevant targets.
   *
   * Dynamically identifies the available source sets (e.g., `jvmMain`, `androidMain`, `iosMain`)
   * and assigns the corresponding dependencies to them.
   */
  private fun Project.addProcessors(processors: Set<KspProcessorConfig>) {
    processors.forEach { processor ->
      kotlin {
        val kspTargets = buildList {
          sourceSets {
            if (processor.targets.jvm && findByName("jvmMain") != null) {
              jvmMain {
                add("kspJvm")
              }
            }

            if (processor.targets.android && findByName("androidMain") != null) {
              androidMain {
                val configurationNames = if (usesKmpAndroidLibrary) {
                  listOf("kspAndroid")
                } else {
                  listOf("kspAndroidRelease", "kspAndroidDebug")
                }
                configurationNames.forEach { name ->
                  checkNotNull(configurations.findByName(name)) {
                    "KSP configuration '$name' is missing in $path, so Android code generation would be skipped."
                  }
                  add(name)
                }
              }
            }

            if (processor.targets.ios) {
              if (findByName("kspIos") != null) {
                add("kspIos")
              }
              if (findByName("iosArm64Main") != null) {
                add("kspIosArm64")
              }
              if (findByName("iosSimulatorArm64Main") != null) {
                add("kspIosSimulatorArm64")
              }
            }
          }
        }

        project.dependencies {
          kspTargets.forEach { kspTarget ->
            processors.forEach { processor ->
              processor.deps.forEach { dep ->
                add(kspTarget, dep)
              }
            }
          }
        }

        if (usesKmpAndroidLibrary) {
          kspTargets.forEach { kspTarget -> addToProcessorClasspath(kspTarget) }
        }
      }
    }
  }
}

/**
 * KSP builds each compilation's processor classpath from the `ksp<Target>` configurations that
 * have dependencies when it configures the compilation. With `com.android.kotlin.multiplatform.library`
 * applied, that happens before [KspPlugin] adds processors in `afterEvaluate`, so every KSP task
 * would run without processors and generate nothing (google/ksp#2476).
 */
private fun Project.addToProcessorClasspath(kspConfiguration: String) {
  val classpath = when (kspConfiguration) {
    "kspAndroid" -> "kspAndroidMainProcessorClasspath"
    else -> "kspKotlin${kspConfiguration.removePrefix("ksp")}ProcessorClasspath"
  }
  configurations.named(classpath) {
    extendsFrom(configurations.getByName(kspConfiguration))
  }
}

/**
 * `com.android.kotlin.multiplatform.library` has a single Android variant, so KSP uses one
 * `kspAndroid` configuration instead of one per build type.
 */
private val Project.usesKmpAndroidLibrary: Boolean
  get() = pluginManager.hasPlugin("com.android.kotlin.multiplatform.library")
