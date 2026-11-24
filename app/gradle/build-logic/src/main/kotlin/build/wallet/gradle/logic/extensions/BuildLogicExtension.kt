package build.wallet.gradle.logic.extensions

import build.wallet.gradle.logic.ksp.KspExtension
import com.android.build.api.dsl.LibraryExtension
import org.gradle.api.Action
import org.gradle.api.Project
import org.gradle.kotlin.dsl.findByType
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.newInstance
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

/**
 * Defines a DSL that enables declarative build configuration (specific to this project).
 *
 * ```kotlin
 * buildLogic {
 *   app { }
 *   compose { }
 * }
 * ```
 */
open class BuildLogicExtension(private val project: Project) {
  private val objects = project.objects

  private val app = objects.newInstance<AppExtension>()
  private val compose = objects.newInstance<ComposeExtension>()
  private val proto = objects.newInstance<ProtoExtension>()
  private val test = objects.newInstance<TestExtension>()

  fun app(action: Action<AppExtension>) {
    action.execute(app)
  }

  /**
   * Enables Android resources, which are disabled by default, for an Android library or a KMP
   * module with an Android target. KMP modules also need this to package `androidMain/assets` and
   * Compose resources.
   */
  fun androidResources() {
    val kotlin = project.extensions.findByType<KotlinMultiplatformExtension>()
    if (kotlin != null && !project.pluginManager.hasPlugin("com.android.library")) {
      kotlin.androidLibrary {
        androidResources.enable = true
      }
    } else {
      project.extensions.getByType<LibraryExtension>().buildFeatures.androidResources = true
    }
  }

  fun compose(action: Action<ComposeExtension>) {
    action.execute(compose)
  }

  fun proto(action: Action<ProtoExtension>) {
    action.execute(proto)
  }

  fun test(action: Action<TestExtension>) {
    action.execute(test)
  }

  fun ksp(action: Action<KspExtension>) {
    val extension = project.extensions.getByType<KspExtension>()
    action.execute(extension)
  }
}

fun Project.buildLogic(body: BuildLogicExtension.() -> Unit) {
  extensions.findByType<BuildLogicExtension>()?.let(body) ?: error(
    "Build logic extension is not created."
  )
}
