package build.wallet.gradle.logic.reproducible

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/**
 * Adds the build UUID that the Bugsnag SDK reports, and that Bugsnag matches to an uploaded R8
 * mapping, to the merged manifest.
 */
internal abstract class InjectBugsnagBuildUuidTask : DefaultTask() {
  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val mergedManifest: RegularFileProperty

  @get:Input
  abstract val buildUuid: Property<String>

  @get:OutputFile
  abstract val updatedManifest: RegularFileProperty

  init {
    description = "Adds the reproducible build ID to the merged manifest as the Bugsnag build UUID."
  }

  @TaskAction
  fun runTask() {
    val buildUuid = buildUuid.get()
    val document =
      DocumentBuilderFactory.newInstance()
        .apply { isNamespaceAware = true }
        .newDocumentBuilder()
        .parse(mergedManifest.get().asFile)
    val application = document.getElementsByTagName("application").item(0) as Element

    val declaredBuildUuids =
      application.getElementsByTagName("meta-data").let { metaData ->
        (0 until metaData.length)
          .map { metaData.item(it) as Element }
          .filter { it.getAttributeNS(ANDROID_NAMESPACE, "name") == BUILD_UUID_KEY }
          .map { it.getAttributeNS(ANDROID_NAMESPACE, "value") }
      }
    if (declaredBuildUuids.any { it != buildUuid }) {
      throw GradleException(
        "The manifest declares Bugsnag build UUID $declaredBuildUuids instead of the reproducible " +
          "build ID $buildUuid."
      )
    }

    if (declaredBuildUuids.isEmpty()) {
      application.appendChild(
        document.createElement("meta-data").apply {
          setAttributeNS(ANDROID_NAMESPACE, "android:name", BUILD_UUID_KEY)
          setAttributeNS(ANDROID_NAMESPACE, "android:value", buildUuid)
        }
      )
    }

    // Indents like the Bugsnag Gradle plugin did, so that the manifest keeps the same line numbers
    // as before, and so the same bytes in the app.
    TransformerFactory.newInstance().newTransformer()
      .apply {
        setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes")
        setOutputProperty(OutputKeys.INDENT, "yes")
        setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "2")
      }
      .transform(DOMSource(document), StreamResult(updatedManifest.get().asFile))
  }

  private companion object {
    const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"

    // Matches `ManifestConfigLoader.BUILD_UUID` in the Bugsnag SDK, which only reads the UUID from here.
    const val BUILD_UUID_KEY = "com.bugsnag.android.BUILD_UUID"
  }
}
