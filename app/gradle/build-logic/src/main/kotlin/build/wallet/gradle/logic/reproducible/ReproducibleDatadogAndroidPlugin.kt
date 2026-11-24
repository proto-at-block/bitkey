package build.wallet.gradle.logic.reproducible

import build.wallet.gradle.logic.gradle.apply
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import com.datadog.gradle.plugin.DdAndroidGradlePlugin
import com.datadog.gradle.plugin.GenerateBuildIdTask
import com.datadog.gradle.plugin.InjectBuildIdToAssetsTask
import com.datadog.gradle.plugin.MappingFileUploadTask
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.withType

/**
 * Apply this plugin using `build.wallet.android.datadog` ID on an Android application project that
 * needs to support reproducible builds and Datadog.
 *
 * Datadog matches an app's R8 mapping by the build ID stored in its `datadog.buildId` asset, and
 * its plugin generates a random ID for every build. That makes no two builds of a commit identical,
 * so write the reproducible build ID instead.
 */
internal class ReproducibleDatadogAndroidPlugin : Plugin<Project> {
  override fun apply(target: Project) {
    with(target) {
      pluginManager.apply<DdAndroidGradlePlugin>()
      pluginManager.apply<ReproducibleBuildVariablesPlugin>()

      val buildId = extensions.getByType(ReproducibleBuildVariablesExtension::class.java)
        .variables.get().buildId

      tasks.withType<GenerateBuildIdTask>().configureEach {
        // The plugin currently reruns this task in every build. Declaring the ID keeps it from being
        // skipped with a stale ID if a plugin update makes it up-to-date-able or cacheable.
        inputs.property("reproducibleBuildId", buildId)
        doLast {
          buildIdFile.get().asFile.writeText(buildId)
        }
      }

      // Fail rather than ship a random ID if a plugin update moves where the shipped ID comes from.
      tasks.withType<InjectBuildIdToAssetsTask>().configureEach {
        doLast {
          val injectedBuildId = outputAssets.file(BUILD_ID_FILE_NAME).get().asFile.readText()
          if (injectedBuildId != buildId) {
            throw GradleException(
              "Datadog injected build ID $injectedBuildId instead of the reproducible build ID $buildId."
            )
          }
        }
      }

      configureMappingUpload()
    }
  }

  /**
   * Release workflows build the app in Docker and upload its mapping from the host afterwards, with
   * only the build outputs copied back. Upload that mapping, rather than letting the task run R8
   * again on the host, and regenerate the reproducible build ID it's filed under.
   */
  private fun Project.configureMappingUpload() {
    extensions.getByType(ApplicationAndroidComponentsExtension::class.java).onVariants { variant ->
      val variantName = variant.name.replaceFirstChar { it.uppercaseChar() }
      tasks.withType<MappingFileUploadTask>().matching { it.name == "uploadMapping$variantName" }.configureEach {
        mappingFile.set(layout.buildDirectory.file("outputs/mapping/${variant.name}/mapping.txt"))
        dependsOn("generateBuildId$variantName")

        // The default source roots include generated sources such as BuildConfig, whose location
        // can't be resolved until they're generated, so the configuration cache can't store the
        // task. Only checked-in sources map to the repository, so list just those.
        sourceSetRoots.empty()
        listOfNotNull(variant.sources.java, variant.sources.kotlin).forEach { sources ->
          sourceSetRoots.addAll(sources.static.map { dirs -> dirs.map { it.asFile } })
        }
      }
    }
  }

  private companion object {
    // Matches `GenerateBuildIdTask.BUILD_ID_FILE_NAME`, which the Datadog plugin keeps internal.
    const val BUILD_ID_FILE_NAME = "datadog.buildId"
  }
}
