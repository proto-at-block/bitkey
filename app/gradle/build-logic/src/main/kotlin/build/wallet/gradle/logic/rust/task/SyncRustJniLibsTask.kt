package build.wallet.gradle.logic.rust.task

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import javax.inject.Inject

/**
 * Gathers the per-ABI Rust output directories of one Rust profile into the directory AGP packages
 * as `jniLibs` for the matching build type.
 */
@DisableCachingByDefault(because = "Copies files")
internal abstract class SyncRustJniLibsTask : DefaultTask() {
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val libraries: ConfigurableFileCollection

  @get:OutputDirectory
  abstract val outputDirectory: DirectoryProperty

  @get:Inject
  protected abstract val fileSystemOperations: FileSystemOperations

  init {
    group = "Rust"
    description = "Gather Rust native libraries for packaging"
  }

  @TaskAction
  fun runTask() {
    fileSystemOperations.sync {
      from(libraries)
      into(outputDirectory)
    }
  }
}
