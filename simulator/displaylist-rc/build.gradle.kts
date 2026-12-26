// Experimental: displaylist/1 frames (`docs/design/SIMULATOR_DISPLAY_LISTS.md`) as Remote Compose
// documents, so any Remote Compose player can draw what the app drew. A document's images are
// URLs, addressed by their content, so a frame refers to the images earlier frames sent rather than
// carrying them, and the player's HTTP cache keeps them. Host-side, plain JVM: written with
// androidx's Remote Compose creation API, at the version the wear simulator plays.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.testballoon)
}

dependencies {
  api(libs.kotlinx.serialization.json)
  implementation(libs.compose.remote.creation.core)

  testImplementation(kotlin("test"))
  testImplementation(libs.testballoon.framework.core)
}

// `display_list_benchmark.py`'s converter: frames → documents and their images.
tasks.register<JavaExec>("displayListRc") {
  description =
    "Turns displaylist/1 frames into Remote Compose documents (args: out prefix frames…)."
  classpath = sourceSets["main"].runtimeClasspath
  mainClass.set("ee.schimke.composeai.simulator.displaylist.rc.MainKt")
}
