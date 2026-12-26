import org.gradle.api.tasks.bundling.Compression
import org.gradle.api.tasks.bundling.Tar

plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.kotlin.serialization)
  application
  alias(libs.plugins.testballoon)
}

// One distribution, two roles: `render-run serve` in the guest, `render-run exec` on the host as a
// render daemon's jailCommand.
application {
  mainClass.set("ee.schimke.composeai.renderrun.RenderRunMainKt")
  applicationName = "render-run"
}

dependencies {
  // The jail (Bubblewrap, SandboxPolicy) and nothing else of the simulator.
  implementation(project(":simulator-launch"))
  implementation(libs.kotlinx.serialization.json)

  testImplementation(kotlin("test"))
  testImplementation(libs.testballoon.framework.core)
}

tasks.named<Tar>("distTar") {
  compression = Compression.GZIP
  archiveExtension.set("tar.gz")
}
