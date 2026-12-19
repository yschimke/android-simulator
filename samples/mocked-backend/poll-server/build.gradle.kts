// The mocked backend's live poll (`samples/mocked-backend/README.md`): a Ktor server whose poll
// card is a real Compose composition, rc-players' `rcDocumentHost`. A vote recomposes it, closing
// the poll composes another layout, and each change reaches the app as an RC stream changeset over
// the stream's HTTP long-poll binding. Not published; run it with
// `:samples:mocked-backend:poll-server:run`.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.compose.compiler)
  application
}

dependencies {
  implementation(platform(libs.rc.players.bom))
  implementation(libs.rc.creation.bridge)
  implementation(libs.rc.player.edit.stream)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.ktor.server.core)
  implementation(libs.ktor.server.cio)

  testImplementation(kotlin("test"))
}

kotlin {
  compilerOptions { optIn.add("ee.schimke.composeai.rccreation.bridge.ExperimentalRcCreationApi") }
}

application {
  mainClass.set("ee.schimke.composeai.samples.pollserver.PollServerKt")
  applicationDefaultJvmArgs = listOf("-Djava.awt.headless=true")
}

tasks.withType<Test>().configureEach {
  useJUnitPlatform()
  jvmArgs("-Djava.awt.headless=true")
}
