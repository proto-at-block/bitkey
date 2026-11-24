package build.wallet.gradle.logic.reproducible

import build.wallet.gradle.logic.gradle.apply
import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.register

/**
 * Apply this plugin using `build.wallet.android.bugsnag` ID on an Android application project that
 * needs to support reproducible builds and Bugsnag.
 *
 * Bugsnag matches an app's R8 mapping by the build UUID that the Bugsnag SDK reads from the app's
 * manifest. Write the reproducible build ID there, so that the same ID can be used to upload the
 * mapping. Variants with "debug" in their name are skipped, as they were by the Bugsnag Gradle
 * plugin's default variant filter.
 */
internal class ReproducibleBugsnagAndroidPlugin : Plugin<Project> {
  override fun apply(target: Project) {
    with(target) {
      pluginManager.apply<ReproducibleBuildVariablesPlugin>()

      val buildId = extensions.getByType(ReproducibleBuildVariablesExtension::class.java)
        .variables.get().buildId

      extensions.getByType(ApplicationAndroidComponentsExtension::class.java).onVariants { variant ->
        if (variant.name.contains("debug", ignoreCase = true)) return@onVariants

        val injectBuildUuid =
          tasks.register<InjectBugsnagBuildUuidTask>(
            "injectBugsnagBuildUuid${variant.name.replaceFirstChar { it.uppercaseChar() }}"
          ) {
            buildUuid.set(buildId)
          }
        variant.artifacts.use(injectBuildUuid)
          .wiredWithFiles(
            InjectBugsnagBuildUuidTask::mergedManifest,
            InjectBugsnagBuildUuidTask::updatedManifest
          )
          .toTransform(SingleArtifact.MERGED_MANIFEST)
      }
    }
  }
}
