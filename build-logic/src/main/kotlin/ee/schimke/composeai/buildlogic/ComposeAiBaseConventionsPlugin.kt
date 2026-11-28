package ee.schimke.composeai.buildlogic

import com.ncorti.ktfmt.gradle.KtfmtExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.getByType

class ComposeAiBaseConventionsPlugin : Plugin<Project> {
  override fun apply(project: Project) {
    project.pluginManager.apply("com.ncorti.ktfmt.gradle")
    project.extensions.configure<KtfmtExtension>("ktfmt") { googleStyle() }

    val bom =
      project.extensions
        .getByType<VersionCatalogsExtension>()
        .named("libs")
        .findLibrary("composeai-contracts-bom")
        .get()
    project.configurations.all {
      if (name == "api" || name == "implementation") {
        project.dependencies.add(name, project.dependencies.platform(bom))
      }
    }
  }
}
