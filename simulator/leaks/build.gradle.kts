// The leak detector's heap analysis: Shark, LeakCanary's analyzer, over the simulator JVM's own
// heap dump. Staged as the distribution's `lib-leaks/` with its dependencies (Shark, Okio,
// Kotlin's standard library) and loaded by `:simulator-core`'s `LeakDetector` in a class loader of
// its own, never on the simulator's classpath: an app that bundles LeakCanary carries its own
// Shark, which the sandbox would otherwise serve in place of this one.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.testballoon)
}

dependencies {
  implementation(libs.shark.android)

  testImplementation(kotlin("test"))
  testImplementation(libs.testballoon.framework.core)
  testImplementation(libs.junit)
}
