// A simulator control panel, played: its Remote Compose document in rc-players' CMP player, with
// the
// panel's `rc:input` controls drawn by `controlInputComponents` so each value is sent once a person
// has finished with it. Used by the desktop Controls window (`:simulator-cli`) and the panel
// previews (`:simulator-controls-previews`).
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.testballoon)
}

dependencies {
  api(platform(libs.rc.players.bom))
  api(project(":simulator-controls-rc"))
  api(libs.rc.player.compose)
  api(libs.jetbrains.compose.foundation)

  testImplementation(kotlin("test"))
  testImplementation(libs.testballoon.framework.core)
  testRuntimeOnly(libs.skiko.runtime.linux.x64)
  testRuntimeOnly(libs.skiko.runtime.macos.arm64)
}

tasks.withType<Test>().configureEach {
  useJUnitPlatform()
  // `ControlPanelPlayerTest` writes the panel it draws here, to look at.
  systemProperty("controls.render.dir", layout.buildDirectory.dir("controls-render").get().asFile)
}
