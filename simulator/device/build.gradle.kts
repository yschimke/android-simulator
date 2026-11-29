// What an androidTest suite needs to play the devices around the app while it runs in the
// simulator (`--instrument`, `--android-test`): a JUnit 4 rule, `SimulatorDevice`, whose `usb`,
// `bluetooth` and `command` run the control channel's commands from inside the test. The test APK
// bundles it; the instrumentation runs in the simulator's JVM, so it reaches the simulator in
// process (`SimulatorHooks.command`, by reflection) and depends on nothing of the simulator's.
// Off the simulator (a device, an emulator) the rule skips its tests.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  id("composeai.maven-publishing")
  alias(libs.plugins.kotlin.jvm)
}

dependencies {
  // SimulatorDevice is a JUnit 4 TestRule.
  api(libs.junit)
  // The platform's org.json (android.jar's) at run time; this is its API to compile against.
  compileOnly(libs.json.org)

  testImplementation(kotlin("test"))
  testImplementation(libs.json.org)
}

composeAiMavenPublishing {
  coordinates(
    artifactId = "simulator-device",
    displayName = "Android Simulator — Device control for instrumentation tests",
    description =
      "A JUnit rule for androidTest suites run in the Robolectric Android simulator: attach USB " +
        "devices, connect Bluetooth ones and run any simulator command from inside the test.",
  )
  inceptionYear.set("2026")
}

kotlin {
  explicitApi()
  @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class) abiValidation()
}

tasks.named("check") { dependsOn("checkKotlinAbi") }
