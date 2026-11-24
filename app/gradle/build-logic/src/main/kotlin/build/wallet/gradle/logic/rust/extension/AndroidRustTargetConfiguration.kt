package build.wallet.gradle.logic.rust.extension

import build.wallet.gradle.logic.androidLib
import build.wallet.gradle.logic.gradle.libs
import build.wallet.gradle.logic.extensions.isCi
import build.wallet.gradle.logic.rust.task.BaseCompileRustTask
import build.wallet.gradle.logic.rust.task.CompileRustForAndroidTask
import build.wallet.gradle.logic.rust.task.GenerateKotlinRustBindingsTask
import build.wallet.gradle.logic.rust.task.SyncRustJniLibsTask
import build.wallet.gradle.logic.rust.util.RustCompilationProfile
import build.wallet.gradle.logic.rust.util.RustTarget
import build.wallet.gradle.logic.rust.util.withName
import com.android.build.api.variant.LibraryAndroidComponentsExtension
import org.gradle.api.Project
import org.gradle.api.file.RegularFile
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.TaskProvider
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.register
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import javax.inject.Inject

abstract class AndroidRustTargetConfiguration
  @Inject
  constructor(
    project: Project,
    extension: KotlinMultiplatformRustExtension,
    objects: ObjectFactory,
  ) : BaseTargetConfiguration(project, extension) {
    val apiLevel: Property<Int> = objects.property(Int::class.java)

    fun arm32() {
      configureAndroidTarget(RustTarget.AndroidArm32)
    }

    fun arm64() {
      configureAndroidTarget(RustTarget.AndroidArm64)
    }

    fun x64() {
      configureAndroidTarget(RustTarget.AndroidX64)
    }

    override val kmpTargetName: String = "android"

    override val compileRustTaskClass: Class<out BaseCompileRustTask> =
      CompileRustForAndroidTask::class.java

    override val supportedProfiles: List<RustCompilationProfile> =
      listOf(
        RustCompilationProfile.Debug,
        RustCompilationProfile.Release
      )

    private val syncJniLibsTasks =
      mutableMapOf<RustCompilationProfile, TaskProvider<SyncRustJniLibsTask>>()

    private val enabledAndroidTargets: Set<RustTarget> by lazy {
      androidRustTargetsFromProperty()
    }

    private fun configureAndroidTarget(target: RustTarget) {
      if (target in enabledAndroidTargets) {
        configureTarget(target)
      } else {
        project.logger.info(
          "Skipping Rust Android target ${target.flavorName}; not enabled by $ANDROID_RUST_TARGETS_PROPERTY."
        )
      }
    }

    private fun androidRustTargetsFromProperty(): Set<RustTarget> {
      val configuredTargets =
        project.findProperty(ANDROID_RUST_TARGETS_PROPERTY)
          ?.toString()
          ?.trim()

      val requestedAndroidRustTargets = project.requestedAndroidRustTargets()

      return when {
        project.isCi() -> ALL_ANDROID_RUST_TARGETS
        configuredTargets.isNullOrEmpty() -> ALL_ANDROID_RUST_TARGETS
        else -> parseAndroidRustTargets(configuredTargets) + requestedAndroidRustTargets
      }
    }

    private fun parseAndroidRustTargets(value: String): Set<RustTarget> {
      val targets =
        value
          .split(",")
          .map { it.trim() }
          .filter { it.isNotEmpty() }

      require(targets.isNotEmpty()) {
        "$ANDROID_RUST_TARGETS_PROPERTY must be one of: all, arm32, arm64, x64, or a comma-separated subset."
      }

      return targets
        .flatMap { target ->
          when (target.lowercase()) {
            "all" -> ALL_ANDROID_RUST_TARGETS
            "arm32", "armeabi-v7a" -> listOf(RustTarget.AndroidArm32)
            "arm64", "arm64-v8a" -> listOf(RustTarget.AndroidArm64)
            "x64", "x86_64" -> listOf(RustTarget.AndroidX64)
            else -> error(
              "Unsupported $ANDROID_RUST_TARGETS_PROPERTY value: $target. " +
                "Expected one of: all, arm32, arm64, x64, or a comma-separated subset."
            )
          }
        }
        .toSet()
    }

    private fun Project.requestedAndroidRustTargets(): Set<RustTarget> =
      gradle.startParameter.taskNames
        .map { it.substringAfterLast(":").lowercase() }
        .flatMap { taskName ->
          ALL_ANDROID_RUST_TARGETS.filter { target ->
            taskName.requestsAndroidRustTarget(target)
          }
        }
        .toSet()

    private fun String.requestsAndroidRustTarget(target: RustTarget): Boolean {
      val targetName = target.flavorName.lowercase()

      return startsWith("compilerust$targetName") ||
        startsWith("setuprusttoolchain$targetName")
    }

    override fun onFirstTarget() {
      project.extensions.configure(KotlinMultiplatformExtension::class.java) {
        sourceSets.withName("androidMain").configureEach {
          dependencies {
            api(project.libs.jvm.jna.asProvider().get()) {
              artifact {
                name = "jna"
                type = "aar"
              }
            }
          }
        }
      }

      project.androidLib {
        ndkVersion = project.libs.versions.android.ndk.get()
      }

      supportedProfiles.forEach { profile ->
        syncJniLibsTasks[profile] =
          project.tasks.register<SyncRustJniLibsTask>("syncRust${profile.flavorName}JniLibs") {
            outputDirectory.set(
              project.layout.buildDirectory.dir("rust/jniLibs/${profile.outputDirectoryName}")
            )
          }
      }

      // The `debug` build type packages the Rust `Debug` profile libraries and `release` the
      // `Release` ones. The app's other build types fall back to `release`.
      project.extensions.getByType<LibraryAndroidComponentsExtension>().onVariants { variant ->
        val profile = supportedProfiles.single { it.outputDirectoryName == variant.buildType }
        variant.sources.jniLibs?.addGeneratedSourceDirectory(
          syncJniLibsTasks.getValue(profile),
          SyncRustJniLibsTask::outputDirectory
        )
      }
    }

    override fun configureCompileRustTask(
      profile: RustCompilationProfile,
      task: TaskProvider<out BaseCompileRustTask>,
    ) {
      task.configure {
        this as CompileRustForAndroidTask

        apiLevel.set(this@AndroidRustTargetConfiguration.apiLevel)
        ndkDirectory.set(
          project.extensions.getByType<LibraryAndroidComponentsExtension>()
            .sdkComponents.sdkDirectory
            .map { it.dir("ndk/${project.libs.versions.android.ndk.get()}").asFile }
        )
      }

      syncJniLibsTasks.getValue(profile).configure {
        libraries.from(task.flatMap { it.outputDirectory })
      }
    }

    override fun configureGenerateKotlinRustBindingsTask(
      task: TaskProvider<GenerateKotlinRustBindingsTask>,
    ) {
      project.extensions.configure(KotlinMultiplatformExtension::class.java) {
        sourceSets.withName("androidMain").configureEach {
          kotlin.srcDir(task.flatMap { it.outputDirectory })
        }
      }
    }

    override fun getOutputLibraryFile(
      compileRustTask: BaseCompileRustTask,
      target: RustTarget,
    ): Provider<RegularFile> =
      compileRustTask.outputDirectory
        .dir(CompileRustForAndroidTask.getOutputLibraryDirectory(target))
        .map {
          it.file(
            BaseCompileRustTask.getLibraryFileName(extension.libraryName.get(), target)
          )
        }
  }

private const val ANDROID_RUST_TARGETS_PROPERTY = "build.wallet.rust.androidTargets"

private val ALL_ANDROID_RUST_TARGETS =
  setOf(
    RustTarget.AndroidArm32,
    RustTarget.AndroidArm64,
    RustTarget.AndroidX64
  )
