// The phone's status bar as a Remote Compose document drawn on the host, outside any app's
// sandbox (docs/design/SIMULATOR_SYSUI_WORLD.md, phase 2, step 6): the document, the named values
// a host sets on it from the device's world, and a headless renderer for screenshots. Host-side
// only, as `:simulator-controls-rc` is: shared by `:simulator-cli`'s screenshots and desktop
// window.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.testballoon)
}

dependencies {
  api(libs.kotlinx.serialization.json)
  api(platform(libs.rc.players.bom))
  api(libs.rc.creation.bridge)
  api(libs.rc.player.protocol)
  api(libs.rc.player.compose)
  api(libs.jetbrains.compose.foundation)
  implementation(libs.kotlinx.coroutines.core)

  testImplementation(kotlin("test"))
  testImplementation(libs.testballoon.framework.core)
  testRuntimeOnly(libs.skiko.runtime.linux.x64)
  testRuntimeOnly(libs.skiko.runtime.macos.arm64)
}

tasks.withType<Test>().configureEach {
  useJUnitPlatform()
  // `StatusBarRendererTest` writes the bars it draws here, to look at.
  systemProperty("sysui.render.dir", layout.buildDirectory.dir("sysui-render").get().asFile)
}
