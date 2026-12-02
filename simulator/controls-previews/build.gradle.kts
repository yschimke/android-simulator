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
}

dependencies {
  implementation(project(":simulator-controls-player"))
  // `BuiltInControlPanels`: the built-in panels' controls, which need no Android to describe.
  implementation(project(":simulator-core"))
  // `ControlSpec.toJson` is written against Android's org.json; off Android this provides it.
  implementation(libs.json.org)
  implementation(compose.desktop.currentOs)
  implementation(libs.jetbrains.compose.ui.tooling.preview)
}
