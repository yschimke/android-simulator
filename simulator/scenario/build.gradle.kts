// The scenario runner: `android-simulator --scenario`'s step interpreter (controls, taps on labels,
// waits, snapshots, expectations, groups), driving a simulator through a `Transport`. Shared by
// `:simulator-cli`, which runs it against a local launch, and `:simulator-service`, which runs it
// against a hosted session with every command checked by its control policy. The JDK and
// kotlinx-serialization only: nothing here launches, reads files it is not given, or opens sockets.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.testballoon)
}

dependencies {
  api(libs.kotlinx.serialization.json)

  testImplementation(kotlin("test"))
  testImplementation(libs.testballoon.framework.core)
}
