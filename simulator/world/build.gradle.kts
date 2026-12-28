// The device's world: the system services every app on a simulated device shares, served from a
// process of its own over the device bus (`docs/design/SIMULATOR_WORLD.md`). An app's simulator JVM
// reaches them through `ServiceManager`, as a device's apps reach `system_server` through the
// binder,
// and the parcels cross as typed items (`binder-wire/1`) that need no Android to read.
//
// Plain Kotlin on the JDK and kotlinx-serialization's JSON: no Android, no Robolectric, so the same
// world can be hosted by the CLI, by the simulator service, or ported to another runtime.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.testballoon)
}

dependencies {
  implementation(libs.kotlinx.serialization.json)

  testImplementation(kotlin("test"))
  testImplementation(libs.testballoon.framework.core)
  testImplementation(libs.junit)
  // The CLI's hub, which the world joins as one more node.
  testImplementation(project(":simulator-launch"))
}
