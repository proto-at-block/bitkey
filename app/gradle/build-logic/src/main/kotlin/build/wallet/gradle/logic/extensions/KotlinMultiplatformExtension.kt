@file:Suppress("UnstableApiUsage")
@file:OptIn(ExperimentalKotlinGradlePluginApi::class)

package build.wallet.gradle.logic.extensions

import build.wallet.gradle.logic.ANDROID_PACKAGING_EXCLUDES
import build.wallet.gradle.logic.AndroidLibPlugin
import build.wallet.gradle.logic.KotlinBasePlugin
import build.wallet.gradle.logic.gradle.addDependency
import build.wallet.gradle.logic.gradle.apply
import build.wallet.gradle.logic.gradle.configureJvmTestLogging
import build.wallet.gradle.logic.gradle.kotlin
import build.wallet.gradle.logic.gradle.libs
import build.wallet.gradle.logic.gradle.optimalTargetsForIOS
import build.wallet.gradle.logic.gradle.propagateKotestSystemProperties
import build.wallet.gradle.logic.gradle.sourceSets
import build.wallet.gradle.logic.structure.isFakeModule
import build.wallet.gradle.logic.structure.isImplModule
import build.wallet.gradle.logic.structure.isPublicModule
import build.wallet.gradle.logic.structure.namespace
import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.internal.tasks.testing.filter.DefaultTestFilter
import org.gradle.api.plugins.ExtensionAware
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.creating
import org.gradle.kotlin.dsl.getValue
import org.gradle.kotlin.dsl.getting
import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.KotlinSourceSet
import org.jetbrains.kotlin.gradle.plugin.KotlinSourceSetTree.Companion.integrationTest
import org.jetbrains.kotlin.gradle.plugin.KotlinSourceSetTree.Companion.main
import org.jetbrains.kotlin.gradle.plugin.KotlinSourceSetTree.Companion.test
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeOutputKind
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaDuration

fun KotlinMultiplatformExtension.allTargets() = targets(android = true, ios = true, jvm = true)

fun KotlinMultiplatformExtension.targets(
  android: Boolean = false,
  ios: Boolean = false,
  jvm: Boolean = false,
) {
  require(android || ios || jvm) { "Expected at lease one target to be configured" }
  applyHierarchyTemplate {
    withSourceSetTree(main, test, integrationTest)
    withCompilations { true }
    common {
      if (jvm || android) {
        group("commonJvm") {
          if (jvm) withJvm()
          // Matches both `androidTarget()` and the `com.android.kotlin.multiplatform.library` target.
          if (android) withCompilations { it.target.platformType == KotlinPlatformType.androidJvm }
        }
      }
      if (ios) group("ios") { withIos() }
    }
  }
  val project = metadata().project

  if (android) configureAndroidTarget(project)
  if (jvm) configureJvmTarget()
  if (ios) configureIosTarget(project)

  with(project) {
    configureDependencies()

    if (!isUmbrellaXcFramework) {
      pluginManager.apply<KotlinBasePlugin>()
      configureTests()
    }
  }
}

/**
 * Configure JVM target.
 */
private fun KotlinMultiplatformExtension.configureJvmTarget() {
  jvm {
    val integrationTest by compilations.creating {
      val main by this@jvm.compilations.getting
      associateWith(main)

      defaultSourceSet {
        dependencies {
          implementation(kotlin("test-junit"))
        }
      }
    }

    testRuns.create("integrationTest") {
      // This assigns this test run with the `integrationTest` compilation (by default it's assigned to the `test` compilation)
      setExecutionSourceFrom(integrationTest)

      executionTask.configure {
        // Set a tight timeout for running integration tests to hopefully catch any hanging tests.
        // This timeout is applied per module only guards the test execution itself, not the compilation.
        // The canceled task will show as canceled in the build scan.
        timeout.set(20.minutes.toJavaDuration())

        // Here we give our custom `KotlinJvmTest` the name of its assigned compilation.
        // Note: It might seem like you can just do `setCompilationName(integrationTest.name)` and even IntelliJ will agree.
        //   But then the compilation fails that `setCompilationName` doesn't exist.
        //   I think it's because IDEA considers our KotlinJvmTest for resolution, but compilation then runs againts the original one.
        javaClass.getMethod("setCompilationName", String::class.java)
          .invoke(this, integrationTest.name)

        // Run tests in parallel by default, and allow setting the property
        // -Pbitkey.integrationTest.maxParallelForks=1 to override it
        maxParallelForks =
          (project.findProperty("bitkey.integrationTest.maxParallelForks") as? String)?.toInt()
            ?: (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1)
      }
    }
  }

  sourceSets {
    jvmTest {
      project.configureJUnit(sourceSet = this)
    }

    jvmIntegrationTest {
      project.configureJUnit(sourceSet = this)
    }
  }
}

private fun Project.configureJUnit(sourceSet: KotlinSourceSet) {
  sourceSet.apply {
    tasks.withType<Test>().configureEach {
      configureJvmTestLogging()
      useJUnitPlatform()
      // Fail any test that takes longer than this timeout duration to run.
      // This is to safeguard against very slow tests or tests that are hanging.
      systemProperty(
        "kotest.framework.timeout",
        // TODO: ideally we would use different timeouts for different test types
        //       but our current setup doesn't allow for such flexibility.
        //       Kotest system property `kotest.framework.timeout` is global and applies to all tests.
        5.minutes.inWholeMilliseconds
      )
      propagateKotestSystemProperties()
    }

    hideCompilerWarnings()

    dependencies {
      implementation(libs.jvm.test.kotest.junit)
    }
  }
}

/**
 * Configure Android target.
 *
 * Modules use the `com.android.kotlin.multiplatform.library` target, except modules that apply
 * `build.wallet.android.lib` themselves. Those keep `androidTarget()` and the Android library
 * plugin's build types.
 */
private fun KotlinMultiplatformExtension.configureAndroidTarget(project: Project) {
  if (project.pluginManager.hasPlugin("com.android.library")) {
    configureLegacyAndroidTarget(project)
  } else {
    configureAndroidLibraryTarget(project)
  }
}

private fun KotlinMultiplatformExtension.configureLegacyAndroidTarget(project: Project) {
  project.pluginManager.apply<AndroidLibPlugin>()

  androidTarget()

  sourceSets {
    androidUnitTest {
      project.configureJUnit(sourceSet = this)
    }
  }
}

private fun KotlinMultiplatformExtension.configureAndroidLibraryTarget(project: Project) {
  project.pluginManager.apply("com.android.kotlin.multiplatform.library")

  val libs = project.libs
  androidLibrary {
    namespace = "build.wallet.${project.namespace}"
    compileSdk = libs.versions.android.sdk.compile.get().toInt()
    minSdk = libs.versions.android.sdk.min.get().toInt()
    buildToolsVersion = libs.versions.android.build.tools.get()
    enableCoreLibraryDesugaring = true
    // Most of the modules do not use Resources - disable by default.
    // Resources can be enabled with `buildLogic { androidResources() }`.
    androidResources.enable = false
    packaging.resources.excludes += ANDROID_PACKAGING_EXCLUDES

    withHostTest {
      // Return default values when mockable Android APIs are called instead of throwing.
      isReturnDefaultValues = true
    }
    if (project.file("src/androidDeviceTest").exists()) {
      withDeviceTest {
        instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
      }
    }
  }
  project.dependencies.addDependency("coreLibraryDesugaring", libs.android.tools.desugarJdkLibs)

  sourceSets.matching { it.name == "androidHostTest" }.configureEach {
    project.configureJUnit(sourceSet = this)
  }
}

/**
 * Configures the `com.android.kotlin.multiplatform.library` target.
 */
internal fun KotlinMultiplatformExtension.androidLibrary(
  configure: KotlinMultiplatformAndroidLibraryTarget.() -> Unit,
) = (this as ExtensionAware).extensions.configure(KotlinMultiplatformAndroidLibraryTarget::class.java, configure)

/**
 * Configure iOS Native target.
 */
private fun KotlinMultiplatformExtension.configureIosTarget(project: Project) {
  val targets = optimalTargetsForIOS(project)

  sourceSets {
    targets.forEach { target ->
      target.linkSqlite()
    }
  }

  // Gradle 9 fails if test tasks discover no tests. Some modules have commonTest
  // source sets with test utilities but no actual test classes. Disable the strict
  // check to allow these modules to pass.
  // https://docs.gradle.org/current/userguide/upgrading_major_version_9.html
  project.tasks.withType<KotlinNativeTest>().configureEach {
    filter.isFailOnNoMatchingTests = false
    // KotlinNativeTest extends AbstractTestTask which has this property in Gradle 9+
    @Suppress("UnstableApiUsage")
    failOnNoDiscoveredTests.set(false)
  }

  // Disable K/N tests for :bugsnag modules due to a Bugsnag linking issue.
  // TODO(W-4864): re-enable tests in :bugsnag modules.
  val isBugsnagModule = project.name.startsWith("bugsnag")
  if (!isBugsnagModule) {
    project.tasks.register("iosTest") {
      description = "Executes Kotlin/Native unit tests for all available targets."
      group = "Verification"

      project.tasks.findByName("iosSimulatorArm64Test")?.let {
        dependsOn(it)
      }
    }
  }
}

/**
 * Manually linking Sqlite3 binaries.
 *
 * https://github.com/touchlab/SQLiter/issues/88
 * https://github.com/touchlab/SQLiter/issues/77
 */
private fun KotlinNativeTarget.linkSqlite() {
  binaries.configureEach {
    // App builds use SQLCipher
    if (outputKind == NativeOutputKind.TEST) {
      linkerOpts += "-lsqlite3"
    }
  }
}

private fun Project.configureDependencies() {
  kotlin {
    sourceSets {
      commonMain.apply {
        dependencies {
          api(libs.kmp.kotlin.coroutines)

          if (isFakeModule()) {
            api(libs.kmp.test.kotlin.coroutines)
            api(libs.kmp.test.turbine)
          }
        }
      }
    }
  }
}

private fun Project.configureTests() {
  val shouldConfigureTests = isPublicModule() || isImplModule()
  // Only apply tests in :public and :impl modules (skip :fake and :testing)
  if (!shouldConfigureTests) return

  configureKotestNativeTests()

  kotlin {
    sourceSets {
      val commonTest by getting
      listOfNotNull<KotlinSourceSet>(commonTest, findByName("commonIntegrationTest"))
        .forEach { testSourceSet ->
          testSourceSet.apply {
            dependencies {
              implementation(libs.kmp.kotlin.reflection)
              implementation(libs.kmp.test.kotest.assertions)
              implementation(libs.kmp.test.kotest.framework.engine)
              implementation(libs.kmp.test.kotest.property)
              implementation(libs.kmp.test.kotlin.coroutines)
              implementation(libs.kmp.test.turbine)
            }
          }
        }
    }
  }
}

/**
 * Kotest discovers Kotlin/Native specs with its KSP processor, so wire it into each iOS test
 * compilation. The Kotest Gradle plugin would do the same, but it also forwards `--tests` filters on
 * JVM and Android test tasks in a form that drops wildcard support, so we don't apply it.
 */
private fun Project.configureKotestNativeTests() {
  pluginManager.apply(libs.plugins.ksp)

  kotlin {
    targets.withType<KotlinNativeTarget>().configureEach {
      val target = this
      val kspConfigurationName = "ksp${target.name.replaceFirstChar { it.uppercase() }}Test"
      configurations.matching { it.name == kspConfigurationName }.configureEach {
        dependencies.addLater(libs.kmp.test.kotest.symbol.processor)
      }

      // iOS test tasks don't fail when they discover no tests (see configureIosTarget), so a broken
      // processor setup would let them pass without running anything. Fail instead when the
      // target's test sources declare Kotest specs but the run produced no test reports.
      val testSources = files(
        provider {
          target.compilations.getByName("test").allKotlinSourceSets.map { it.kotlin.sourceDirectories }
        }
      ).asFileTree.matching { include("**/*.kt") }

      tasks.withType<KotlinNativeTest>()
        .matching { it.name == "${target.name}Test" }
        .configureEach {
          val junitXmlDir = reports.junitXml.outputLocation
          val taskPath = path
          val projectPath = project.path
          val targetName = target.name
          doLast {
            val isFiltered = filter.includePatterns.isNotEmpty() ||
              (filter as? DefaultTestFilter)?.commandLineIncludePatterns.orEmpty().isNotEmpty()
            if (isFiltered) return@doLast

            val declaresSpecs = testSources.any { it.readText().contains("io.kotest.core.spec.style.") }
            val reportedTests = junitXmlDir.get().asFile
              .listFiles { file -> file.extension == "xml" }
              .orEmpty()
              .isNotEmpty()
            if (declaresSpecs && !reportedTests) {
              throw GradleException(
                "$taskPath ran no tests, but $projectPath declares Kotest specs for $targetName. " +
                  "Check that the Kotest KSP processor is wired into this target."
              )
            }
          }
        }
    }
  }
}

fun Project.hideCompilerWarnings() {
  tasks.withType<KotlinJvmCompile>().configureEach {
    compilerOptions {
      freeCompilerArgs.add("-nowarn")
    }
  }
}

internal val Project.isUmbrellaXcFramework: Boolean
  get() = name == "xc-framework"
