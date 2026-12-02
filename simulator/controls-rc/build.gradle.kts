// A control panel (`controls`: Health Services' steps, the device's location, a plugin's own) as a
// Remote Compose document, written with rc-players' Compose Multiplatform creation API
// (`rc-creation-bridge`'s `RemoteInput`). Host-side only: shared by `:simulator-cli`, whose desktop
// Controls window plays it with rc-players' CMP player, and `:simulator-service`, whose page plays
// it with the TypeScript player. Nothing here runs inside the Android sandbox.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.compose.compiler)
}

dependencies {
  api(libs.kotlinx.serialization.json)
  api(libs.rc.creation.bridge)
  api(libs.rc.player.protocol)
  implementation(libs.kotlinx.coroutines.core)

  testImplementation(kotlin("test"))
}

tasks.withType<Test>().configureEach { useJUnitPlatform() }
