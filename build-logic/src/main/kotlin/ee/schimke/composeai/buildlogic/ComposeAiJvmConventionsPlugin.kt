package ee.schimke.composeai.buildlogic

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.named

class ComposeAiJvmConventionsPlugin : Plugin<Project> {
  override fun apply(project: Project) {
    project.pluginManager.withPlugin("java") {
      project.extensions.configure<JavaPluginExtension> {
        toolchain { languageVersion.set(JavaLanguageVersion.of(17)) }
      }
      // test-only: begin
      // `test` runs on the JUnit 6 platform. JUnit 4 tests keep running, on the vintage engine;
      // without it the platform leaves them out and still reports success. Other test tasks, such
      // as the `robolectricTest` suites, choose their own framework.
      val catalog = project.extensions.getByType<VersionCatalogsExtension>().named("libs")
      fun library(alias: String) = catalog.findLibrary(alias).get()
      project.dependencies.apply {
        add("testImplementation", platform(library("junit-bom")))
        add("testImplementation", library("junit-jupiter"))
        add("testRuntimeOnly", library("junit-vintage-engine"))
        add("testRuntimeOnly", library("junit-platform-launcher"))
      }
      project.tasks.named<Test>("test") { useJUnitPlatform() }
      // test-only: end
    }
  }
}
