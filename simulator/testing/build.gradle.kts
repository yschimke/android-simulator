// What a JVM test needs to drive an app in the simulator: a session started from APKs
// (`:simulator-launch`'s AppSimulatorLauncher), the control channel's commands with UI helpers
// (find by text or description, tap the n-th match, wait for text, scroll to it), the events and
// the app's errors, device peers (a Bluetooth LE peripheral the test plays), and a JUnit rule.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  id("composeai.maven-publishing")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.testballoon)
}

dependencies {
  api(project(":simulator-launch"))
  api(libs.kotlinx.serialization.json)
  // SimulatorRule is a JUnit 4 TestRule.
  api(libs.junit)

  testImplementation(kotlin("test"))
  testImplementation(libs.testballoon.framework.core)
}

composeAiMavenPublishing {
  coordinates(
    artifactId = "simulator-testing",
    displayName = "Android Simulator — Testing",
    description =
      "Drive an app in the Robolectric Android simulator from JVM tests: UI helpers over the " +
        "control channel, events and app errors, a Bluetooth LE peripheral the test plays, and a " +
        "JUnit rule.",
  )
  inceptionYear.set("2026")
}

kotlin {
  explicitApi()
  @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class) abiValidation()
}

tasks.named("check") { dependsOn("checkKotlinAbi") }

// `-PsimulatorTestApk=<apk>` runs SimulatorIntegrationTest against a real app (Cadence's flow), and
// `-PsimulatorTestBrowserApk=<apk>` BrowserIntegrationTest (Terrazzo's sign-in); without them the
// tests are skipped. They need a simulator here: ANDROID_SIMULATOR_HOME (an android-simulator
// distribution), Java 21 and an android.jar.
tasks.test {
  providers.gradleProperty("simulatorTestApk").orNull?.let {
    systemProperty("simulator.test.apk", it)
    outputs.upToDateWhen { false }
  }
  providers.gradleProperty("simulatorTestBrowserApk").orNull?.let {
    systemProperty("simulator.test.browserApk", it)
    outputs.upToDateWhen { false }
  }
}
