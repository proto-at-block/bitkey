package build.wallet.gradle.logic.reproducible

import com.android.build.api.dsl.ApplicationBuildType
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import org.gradle.api.Project
import org.gradle.api.tasks.TaskProvider
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.register

fun ApplicationBuildType.reproducibleBuildVariables(project: Project) {
  val buildTypeName = name
  val capitalizedBuildTypeName = buildTypeName.replaceFirstChar { it.uppercase() }

  val generateVariablesTask =
    project.configureGenerateVariablesTask(
      capitalizedBuildTypeName,
      buildTypeName
    )

  project.addToJavaResources(buildTypeName, generateVariablesTask)
}

private fun Project.configureGenerateVariablesTask(
  capitalizedBuildTypeName: String,
  buildTypeName: String,
): TaskProvider<GenerateReproducibleBuildVariablesFileTask> =
  project.tasks.register<GenerateReproducibleBuildVariablesFileTask>(
    "generateReproducibleBuildVariables$capitalizedBuildTypeName"
  ) {
    outputDirectory.set(
      project.layout.buildDirectory.dir("reproducible-build-variables/$buildTypeName")
    )
  }

/**
 * Packages the generated `reproducible-build-variables.json` at the root of the build type's
 * Java resources, where the verification scripts read it (`base/root/` in the AAB).
 */
private fun Project.addToJavaResources(
  buildTypeName: String,
  generateVariablesTask: TaskProvider<GenerateReproducibleBuildVariablesFileTask>,
) {
  val androidComponents = extensions.getByType<ApplicationAndroidComponentsExtension>()
  androidComponents.onVariants(androidComponents.selector().withBuildType(buildTypeName)) { variant ->
    variant.sources.resources?.addGeneratedSourceDirectory(
      generateVariablesTask,
      GenerateReproducibleBuildVariablesFileTask::outputDirectory
    )
  }
}
