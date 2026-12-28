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
  alias(libs.plugins.testballoon)
}

dependencies {
  api(libs.kotlinx.serialization.json)
  api(platform(libs.rc.players.bom))
  api(libs.rc.creation.bridge)
  api(libs.rc.player.protocol)
  implementation(libs.kotlinx.coroutines.core)

  testImplementation(kotlin("test"))
  testImplementation(libs.testballoon.framework.core)
}

// The panels here that draw themselves (`PanelDocuments`), captured at build time into
// `simulator-panels/<id>.rc` for the plugin that owns each panel to ship as a resource: the
// capture runs on this JVM with Compose and Skia, which the Android sandbox the plugin runs in
// doesn't have. A plugin module adds the `panelDocuments` output to its resources.
val panelDocumentsDir = layout.buildDirectory.dir("generated/panel-documents")
val capturePanelDocuments =
  tasks.register<JavaExec>("capturePanelDocuments") {
    description = "Captures the panels that draw themselves as Remote Compose documents."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("ee.schimke.composeai.simulator.controls.PanelDocumentsKt")
    jvmArgs("-Djava.awt.headless=true")
    val out = panelDocumentsDir
    outputs.dir(out)
    argumentProviders.add(CommandLineArgumentProvider { listOf(out.get().asFile.absolutePath) })
    doFirst { out.get().asFile.deleteRecursively() }
  }

configurations.create("panelDocuments") {
  isCanBeConsumed = true
  isCanBeResolved = false
  outgoing.artifact(panelDocumentsDir) { builtBy(capturePanelDocuments) }
}
