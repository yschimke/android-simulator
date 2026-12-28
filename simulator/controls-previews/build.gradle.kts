// `@Preview`s of every simulator control panel — the built-in ones (Location, Health Services) and
// an example plugin's, with every kind of control — played as the desktop Controls window plays
// them. compose-preview renders them on each pull request
// (`.github/workflows/compose-preview.yml`),
// which picks this module up because it applies the Compose Multiplatform plugin.
@file:Suppress("DEPRECATION")

plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.jetbrains.compose)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.testballoon)
}

dependencies {
  implementation(project(":simulator-controls-player"))
  // `BuiltInControlPanels`: the built-in panels' controls, which need no Android to describe.
  implementation(project(":simulator-core"))
  // Each plugin's panel spec (`…ControlsSpec`, which needs no Android to load).
  implementation(project(":simulator-firebase"))
  implementation(project(":simulator-gms-ads"))
  implementation(project(":simulator-gms-auth"))
  implementation(project(":simulator-gms-cast"))
  implementation(project(":simulator-gms-home"))
  implementation(project(":simulator-gms-location"))
  implementation(project(":simulator-gms-maps"))
  implementation(project(":simulator-gms-nearby"))
  implementation(project(":simulator-gms-pay"))
  implementation(project(":simulator-gms-scanner"))
  implementation(project(":simulator-mlkit-genai"))
  implementation(project(":simulator-gms-utilities"))
  implementation(project(":simulator-health-connect"))
  implementation(project(":simulator-glasses"))
  implementation(project(":simulator-car"))
  implementation(project(":simulator-xr"))
  implementation(project(":simulator-mobile"))
  implementation(project(":simulator-play-billing"))
  implementation(project(":simulator-play-core"))
  implementation(project(":simulator-wear-complications"))
  implementation(project(":simulator-wear-surfaces"))
  // `ControlSpec.toJson` is written against Android's org.json; off Android this provides it.
  implementation(libs.json.org)
  implementation(compose.desktop.currentOs)
  implementation(libs.jetbrains.compose.ui.tooling.preview)

  testImplementation(kotlin("test"))
  testImplementation(libs.testballoon.framework.core)
}
