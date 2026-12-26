import javax.inject.Inject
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
  alias(libs.plugins.testballoon)
}

// The pages' footer and `/api/status` report this as the service's version.
tasks.named<Jar>("jar") {
  manifest { attributes("Implementation-Version" to project.version.toString()) }
}

application {
  mainClass.set("ee.schimke.composeai.simulator.service.SimulatorServiceMainKt")
  applicationName = "simulator-service"
}

dependencies {
  implementation(project(":simulator-launch"))
  implementation(project(":simulator-scenario"))
  implementation(libs.composeai.common.io)
  // An APK's signature, verified: whose kept app data a build may start on.
  implementation(libs.apksig)
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.ktor.server.core)
  implementation(libs.ktor.server.cio)
  implementation(libs.ktor.server.websockets)
  // Control panels as Remote Compose documents, written with rc-players' creation API for the
  // page's player (below).
  implementation(project(":simulator-controls-rc"))
  implementation(project(":simulator-displaylist-rc"))
  // Session recordings (`.rcrec`): each document a version of the device's screen.
  implementation(platform(libs.rc.players.bom))
  implementation(libs.rc.player.edit.stream)

  testImplementation(kotlin("test"))
  testImplementation(libs.testballoon.framework.core)
  testImplementation(libs.okhttp)
  testImplementation(libs.ktor.server.test.host)
  testImplementation(libs.playwright)
}

// rc-players' TypeScript Remote Compose player, which the page plays control panels with: its
// `bundle.js`, served from this origin as `/rc-player/bundle.js`.
val rcPlayerJs =
  configurations.create("rcPlayerJs") {
    isCanBeResolved = true
    isCanBeConsumed = false
  }

dependencies {
  rcPlayerJs(platform(libs.rc.players.bom))
  rcPlayerJs(libs.rc.player.js.dist) {
    isTransitive = false
    artifact {
      classifier = "dist"
      extension = "zip"
      type = "zip"
    }
  }
}

/** Unpacks `bundle.js` from rc-players' `-dist.zip` as `rc-player/bundle.js`, a page resource. */
@CacheableTask
abstract class StageRcPlayer @Inject constructor(private val archives: ArchiveOperations) :
  DefaultTask() {
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val dist: ConfigurableFileCollection

  @get:OutputDirectory abstract val output: DirectoryProperty

  @TaskAction
  fun stage() {
    val bundle =
      dist.files
        .flatMap { archives.zipTree(it).matching { include("**/bundle.js") }.files }
        .singleOrNull() ?: error("rc-player's dist zip has no single bundle.js: ${dist.files}")
    val out = output.get().asFile.resolve("rc-player")
    out.deleteRecursively()
    out.mkdirs()
    bundle.copyTo(out.resolve("bundle.js"))
  }
}

val stageRcPlayer =
  tasks.register<StageRcPlayer>("stageRcPlayer") {
    dist.from(rcPlayerJs)
    output.set(layout.buildDirectory.dir("generated/rc-player"))
  }

sourceSets.main { resources.srcDir(stageRcPlayer) }

tasks.withType<Test>().configureEach {
  useJUnitPlatform()
  // The end-to-end test runs real simulators from a distribution named here (absent, it skips), on
  // the Java 21 named by SIMULATOR_E2E_JAVA when the build's own is older.
  System.getProperty("controls.document.out")?.let { systemProperty("controls.document.out", it) }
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

// The pages as a browser draws them, a PNG for each state of a fixed walk through them
// (`WebPreviewShots`, on the fake runtime), for the PR before/after comment
// (`.github/workflows/web-preview.yml`). Needs Chromium, so `test` leaves it out.
tasks.named<Test>("test") { useJUnitPlatform { excludeTags("web-previews") } }

tasks.register<Test>("webPreviews") {
  description = "Screenshots the simulator's pages into build/web-previews."
  testClassesDirs = sourceSets.test.get().output.classesDirs
  classpath = sourceSets.test.get().runtimeClasspath
  // Only Jupiter's engine: TestBalloon's knows no tags, and would run its suites here too.
  useJUnitPlatform {
    includeEngines("junit-jupiter")
    includeTags("web-previews")
  }
  val out = layout.buildDirectory.dir("web-previews")
  outputs.dir(out)
  outputs.upToDateWhen { false }
  systemProperty("web.previews.out", out.get().asFile.absolutePath)
}

tasks.named<Tar>("distTar") {
  compression = Compression.GZIP
  archiveExtension.set("tar.gz")
}
