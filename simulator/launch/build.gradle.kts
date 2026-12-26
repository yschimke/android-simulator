// What launching a simulator JVM takes, shared by `android-simulator` (`:simulator-cli`) and hosts
// that launch simulators themselves through `AppSimulatorLauncher` (`:simulator-service`, the
// hosted
// simulator): the converted-APK cache, the converter's invocation, the simulator JVM's command
// line,
// and the Wearable Data Layer hub that pairs two.
//
// Kept apart from `:simulator-cli` because that module carries the Gradle Tooling API, gRPC and
// Ktor for live reload and the virtual adb device, none of which a published library may drag onto
// a server's classpath. This one needs the JDK, kotlinx-serialization and the shared cache dir.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  id("composeai.maven-publishing")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.testballoon)
}

dependencies {
  implementation(libs.composeai.common.io)
  // `AppSimulatorSession.command` takes and returns kotlinx.serialization JSON.
  api(libs.kotlinx.serialization.json)

  testImplementation(kotlin("test"))
  testImplementation(libs.testballoon.framework.core)
  testImplementation(libs.junit)
  testImplementation(libs.truth)
}

composeAiMavenPublishing {
  coordinates(
    artifactId = "simulator-launch",
    displayName = "Android Simulator — Launch",
    description =
      "AppSimulatorLauncher, which runs a phone, a watch or a paired pair of the Robolectric " +
        "Android simulator from a host process, and the converted-APK cache, converter " +
        "invocation, JVM command line and Wearable Data Layer hub it shares with android-simulator.",
  )
  inceptionYear.set("2026")
}

kotlin {
  // A published contract hosts and `:simulator-cli` both compile against.
  explicitApi()

  @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class) abiValidation()
}

// `checkKotlinAbi` is not wired into `check` by the Kotlin Gradle plugin; wire it so the gate runs.
tasks.named("check") { dependsOn("checkKotlinAbi") }
