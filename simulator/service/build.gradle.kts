import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.tasks.bundling.Compression
import org.gradle.api.tasks.bundling.Tar

// `:simulator-service` — the simulator as a hosted service (sim.coo.ee): registered apps run as
// phone, watch or paired sessions, streamed to a browser and driven over REST, every app JVM in
// `:simulator-launch`'s sandbox. As `simulator-service`, `sim-web` serves the pages, the API and
// GitHub sign-in (its own: `SimGithubAuth`); as `simulator-service runner`, `sim-run` runs the
// simulators and holds no secret. See `docs/SIMULATOR_SERVICE.md`.
//
// It lives here, beside `:simulator-launch`, so the jail and the one service that runs untrusted
// APKs in it are built, tested and released together: one release, one version, no pin between
// them.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.kotlin.serialization)
  application
}

application {
  mainClass.set("ee.schimke.composeai.simulator.service.SimulatorServiceMainKt")
  applicationName = "simulator-service"
}

dependencies {
  implementation(project(":simulator-launch"))
  implementation(project(":simulator-scenario"))
  implementation(libs.composeai.common.io)
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.ktor.server.core)
  implementation(libs.ktor.server.cio)
  implementation(libs.ktor.server.websockets)

  testImplementation(kotlin("test"))
  testImplementation(libs.okhttp)
  testImplementation(libs.ktor.server.test.host)
}

tasks.withType<Test>().configureEach {
  useJUnitPlatform()
  // The end-to-end test runs real simulators from a distribution named here (absent, it skips), on
  // the Java 21 named by SIMULATOR_E2E_JAVA when the build's own is older.
  for (name in listOf("SIMULATOR_E2E_DIR", "SIMULATOR_E2E_JAVA")) {
    System.getenv(name)?.let { environment(name, it) }
  }
}

/**
 * Keeps `:simulator-service` to the launcher, Ktor and its own sign-in: not the desktop CLI (with
 * its Tooling API, gRPC and live reload) and nothing of the preview server or its renderers. What
 * it runs is untrusted, so what it carries should be little.
 */
abstract class CheckSimulatorServiceBoundary : DefaultTask() {
  @get:Input abstract val resolvedComponents: SetProperty<String>

  @get:Input abstract val forbiddenPrefixes: ListProperty<String>

  @TaskAction
  fun check() {
    val hits =
      resolvedComponents
        .get()
        .filter { component -> forbiddenPrefixes.get().any { component.startsWith(it) } }
        .sorted()
    check(hits.isEmpty()) {
      ":simulator-service must stay free of :simulator-cli and the preview server's modules. " +
        "Found on runtimeClasspath: " +
        hits.joinToString(", ")
    }
  }
}

val checkSimulatorServiceBoundary =
  tasks.register<CheckSimulatorServiceBoundary>("checkSimulatorServiceBoundary") {
    resolvedComponents.set(
      configurations.named("runtimeClasspath").map { classpath ->
        classpath.incoming.resolutionResult.allComponents
          .mapNotNull {
            when (val id = it.id) {
              is ProjectComponentIdentifier -> id.projectPath
              is ModuleComponentIdentifier -> "${id.group}:${id.module}"
              else -> null
            }
          }
          .toSet()
      },
    )
    forbiddenPrefixes.set(
      listOf(
        ":simulator-cli",
        ":simulator-host",
        "org.gradle:gradle-tooling-api",
        "io.grpc:",
        "ee.schimke.composeai:serve-",
        "ee.schimke.composeai:render-",
        "ee.schimke.composeai:renderer-",
        "ee.schimke.composeai:daemon-",
        "ee.schimke.composeai:compose-preview-ui-builder",
        "ee.schimke.composeai:livery",
      ),
    )
  }

tasks.named("check") { dependsOn(checkSimulatorServiceBoundary) }

tasks.named<Tar>("distTar") {
  compression = Compression.GZIP
  archiveExtension.set("tar.gz")
}
