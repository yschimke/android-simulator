// Host-side controller, virtual ADB/gRPC device, live reload, pool, paired launch, scenario runner,
// DWF runtime resolver, and host-natives provisioning for `android-simulator`.
//
// Self-contained: zero project dependencies on `:cli` or `:bundle-format`. Packages a standalone
// `android-simulator` distribution (`installDist` / `distTar`) with `lib-simulator/`,
// `lib-robolectric/` and `lib-dex2jar/` staged alongside its `bin/` and `lib/`, and with
// `-Pandroid-simulator.systemApps=true` the system apps' bundles in `lib-apps/`.
import ee.schimke.composeai.buildlogic.ReleaseDownload
import java.nio.file.FileSystems
import java.nio.file.Files as NioFiles
import java.util.Properties
import java.util.zip.ZipFile
import javax.inject.Inject
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import org.gradle.workers.WorkAction
import org.gradle.workers.WorkParameters
import org.gradle.workers.WorkerExecutor

plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.compose.compiler)
  application
  alias(libs.plugins.testballoon)
}

// `android-simulator mcp serve` reports this as its `serverInfo.version`.
tasks.named<Jar>("jar") {
  manifest { attributes("Implementation-Version" to project.version.toString()) }
}

application {
  applicationName = "android-simulator"
  mainClass.set("ee.schimke.composeai.cli.simulator.SimulatorMainKt")
}

val simulatorSidecar =
  configurations.create("simulatorSidecar") {
    isCanBeResolved = true
    isCanBeConsumed = false
  }

// Robolectric and its runtime, at this build's own `robolectric` pin: the classpath the simulator
// runs apps on, beside `lib-simulator/`. compose-preview's Android render daemon carries the same
// for it (`lib-daemon-android/`), but the simulator needs nothing else from that, and staging its
// own keeps the two Robolectric versions from drifting apart.
val simulatorRobolectric =
  configurations.create("simulatorRobolectric") {
    isCanBeResolved = true
    isCanBeConsumed = false
  }

// The ELF loader (`:simulator-aglose-apksim:stageElfLoader`), as `lib-elfloader/`: the published
// builds for macOS arm64 and Linux x86_64, whatever machine builds the distribution.
val simulatorElfLoader =
  configurations.create("simulatorElfLoader") {
    isCanBeResolved = true
    isCanBeConsumed = false
  }

val simulatorDex2jar =
  configurations.create("simulatorDex2jar") {
    isCanBeResolved = true
    isCanBeConsumed = false
  }

// compose-preview-daemon's data extractors, as `lib-extractors/`: the `data` command loads them in
// a class loader over the app's (DataExtractors), never on the simulator's classpath. Compose is
// theirs to take from the app, so it is not among their dependencies.
val simulatorExtractors =
  configurations.create("simulatorExtractors") {
    isCanBeResolved = true
    isCanBeConsumed = false
  }

// The leak detector's heap analysis (Shark) and its dependencies, as `lib-leaks/`: the simulator's
// `LeakDetector` loads them in a class loader of its own, never on the simulator's classpath, where
// an app's own LeakCanary (and its Shark) would take their place.
val simulatorLeaks =
  configurations.create("simulatorLeaks") {
    isCanBeResolved = true
    isCanBeConsumed = false
  }

// The experimental apksim device's Wearable Data Layer (`:simulator-apksim-peer`), a dex jar, as
// `lib-apksim/`: `apksim-bridge` hands it to `android apksim` for `--experimental` pairings.
val simulatorApksimPeer =
  configurations.create("simulatorApksimPeer") {
    isCanBeResolved = true
    isCanBeConsumed = false
  }

// Plugins for aglose's apksim (`simulator/apksim-plugins/`), as `lib-apksim-plugins/<id>.jar`: the
// bridge hands apksim the ones a launch needs, and nothing here is on the CLI's own classpath.
val apksimPlugins =
  configurations.create("apksimPlugins") {
    isCanBeResolved = true
    isCanBeConsumed = false
    isTransitive = false
  }

/** The simulator's own control panels, which [panelSpecs] has the descriptions of. */
val panelSpecClasses =
  configurations.create("panelSpecClasses") {
    isCanBeResolved = true
    isCanBeConsumed = false
    isTransitive = false
  }

interface JarContents {
  @get:Inject val archives: ArchiveOperations
}

// What each control panel offers (`...ControlsSpec`, which needs no Android), for the panels of an
// app on the aglose backend: the CLI has nothing else of these modules on its classpath.
val panelSpecs =
  tasks.register<Jar>("panelSpecs") {
    val archives = objects.newInstance<JarContents>().archives
    archiveBaseName = "simulator-panel-specs"
    from(panelSpecClasses.elements.map { jars -> jars.map { archives.zipTree(it) } }) {
      include("**/*ControlsSpec.class", "**/*ControlsSpec\$*.class")
      include("**/plugin/ControlSpec.class", "**/plugin/ControlSpec\$*.class")
      include("**/plugin/ControlPanelSpec.class", "**/BuiltInControlPanels.class")
      include("**/SimulatorLocations.class", "**/SimulatorLocations\$*.class")
      include("**/genai/ModelStatus.class")
      includeEmptyDirs = false
    }
  }

// The desktop's 3D device view renderer and Filament's Java classes, as `lib-filament/`: loaded in
// a class loader of their own (FilamentDeviceView), never on the CLI's classpath. Kotlin's
// standard library and the bodies come from the CLI's own `lib/`.
val filamentSidecar =
  configurations.create("filamentSidecar") {
    isCanBeResolved = true
    isCanBeConsumed = false
    exclude(group = "org.jetbrains.kotlin")
  }

// `aglose-bridge`: the JVM client of https://github.com/aglose/apksim, which is in no Maven
// repository. It comes from the release of our fork that the version catalog pins, or from
// `-Pandroid-simulator.agloseClient=<apksim-launcher.jar>`, to try another.
@DisableCachingByDefault(because = "A small download")
abstract class FetchAgloseClientTask : DefaultTask() {
  @get:Input abstract val release: Property<String>

  @get:Input abstract val sha256: Property<String>

  @get:OutputFile abstract val jar: RegularFileProperty

  @TaskAction
  fun fetch() {
    val asset = "apksim-launcher.jar"
    val bytes = ReleaseDownload.fetch(release.get(), asset, sha256.get(), "yschimke/apksim")
    jar.get().asFile.writeBytes(bytes)
  }
}

val fetchAgloseClient =
  tasks.register<FetchAgloseClientTask>("fetchAgloseClient") {
    release.set(libs.versions.agloseClient)
    sha256.set(libs.versions.agloseClientSha256)
    jar.set(layout.buildDirectory.file("aglose-client/apksim-launcher.jar"))
  }
val agloseClient = providers.gradleProperty("android-simulator.agloseClient").orNull

dependencies {
  implementation(files(agloseClient ?: fetchAgloseClient.flatMap { it.jar }))
  // The converted-APK cache, converter, simulator JVM command line and Data Layer hub, shared with
  // `AppSimulatorLauncher` for hosts that launch simulators themselves.
  implementation(project(":simulator-launch"))
  implementation(project(":simulator-world"))
  implementation(project(":simulator-scenario"))
  // `--scenario` given a session's `.rcrec` (the service's `record`): the scenario in its assets.
  implementation(platform(libs.rc.players.bom))
  implementation(libs.rc.player.edit.stream)
  // The 3D device view's bodies, camera and renderer contract; the renderer is `lib-filament/`.
  implementation(project(":simulator-device-body"))
  // `android-simulator check`: CommonChecks on the Kotlin client, over this CLI.
  implementation(project(":simulator-testing"))
  implementation(libs.composeai.common.io)
  // `--browser host`: the host Chromium's discovery, launch and DevTools client, shared with the
  // simulator's own `--browser device`. Its `org.json` is compile-only (android-all's, in the
  // simulator), so the CLI brings one.
  implementation(project(":simulator-chromium"))
  // The same rules judge an app on the aglose backend, from what apksim says of its screen.
  implementation(project(":simulator-findings"))
  // The screen of an app on the aglose backend as video, for the service's viewers.
  implementation(project(":simulator-screen-video"))
  implementation(libs.json.org)
  implementation(files(panelSpecs))
  for (panel in
    listOf("plugin-api", "core", "car", "glasses", "mobile", "xr") +
      listOf("gms-ads", "gms-auth", "gms-cast", "gms-home", "gms-location", "gms-maps") +
      listOf("gms-nearby", "gms-pay", "gms-scanner", "gms-utilities", "mlkit-genai") +
      listOf("play-billing", "play-core")) {
    panelSpecClasses(project(":simulator-$panel"))
  }

  implementation(libs.kotlinx.serialization.json)
  implementation(libs.kotlinx.coroutines.core)
  // The Compose Multiplatform desktop shell (device window, controls, logcat, desk clock, glasses,
  // remote viewer) and Skia for Linux and macOS (Windows desktop support is deferred).
  implementation(project(":simulator-controls-player"))
  implementation(project(":simulator-sysui-rc"))
  implementation(libs.jetbrains.compose.desktop)
  implementation(libs.jetbrains.compose.material3)
  runtimeOnly(libs.skiko.runtime.linux.x64)
  runtimeOnly(libs.skiko.runtime.linux.arm64)
  runtimeOnly(libs.skiko.runtime.macos.x64)
  runtimeOnly(libs.skiko.runtime.macos.arm64)
  // `android-simulator mcp serve`: the `simulator_*` MCP tools, over stdio.
  implementation(libs.mcp.kotlin.sdk.server)
  implementation(libs.ktor.client.core)
  implementation(libs.ktor.client.okhttp)
  implementation(libs.okhttp)
  implementation(libs.asm.commons)
  implementation(libs.kotlin.metadata.jvm)
  implementation("org.gradle:gradle-tooling-api:9.9.4")

  // `launch --adb`: the emulator gRPC service Android Studio streams the display and input over.
  // The artifact's own transport is unshaded Netty; the shaded one keeps Netty off the classpath.
  implementation(libs.android.emulator.proto) { exclude(group = "io.grpc", module = "grpc-netty") }
  implementation(libs.grpc.netty.shaded)
  // Its POM scopes these to runtime; the service implementation compiles against them.
  implementation(libs.grpc.stub)
  implementation(libs.grpc.protobuf)
  implementation(libs.protobuf.java)

  add("simulatorSidecar", project(":simulator-host"))
  addProvider<MinimalExternalModuleDependency, ExternalModuleDependency>(
    "simulatorSidecar",
    libs.robolectricSimulator,
  ) {
    isTransitive = false
  }
  add("simulatorElfLoader", project(path = ":simulator-aglose-apksim", configuration = "elfLoader"))
  add("simulatorDex2jar", libs.dex2jar.tools)
  providers
    .gradleProperty("composeai.extractorsVersion")
    .orNull
    ?.takeIf { it.isNotBlank() }
    ?.let { version ->
      for (extractor in listOf("data-layoutinspector-extractor", "data-recomposition-extractor")) {
        add("simulatorExtractors", "ee.schimke.composeai:$extractor:$version")
      }
    }
  add("filamentSidecar", project(":simulator-device-filament"))
  add("simulatorLeaks", project(":simulator-leaks"))
  add("apksimPlugins", project(":simulator-apksim-plugin-app-data"))
  add("apksimPlugins", project(":simulator-apksim-plugin-app-functions"))
  add("apksimPlugins", project(":simulator-apksim-plugin-firebase-auth"))
  add("apksimPlugins", project(":simulator-apksim-plugin-host"))
  add("apksimPlugins", project(":simulator-apksim-plugin-inspect"))
  add("apksimPlugins", project(":simulator-apksim-plugin-play-services"))
  add("apksimPlugins", project(":simulator-apksim-plugin-privacy"))
  add("apksimPlugins", project(":simulator-apksim-plugin-watch-face-push"))
  add("apksimPlugins", project(":simulator-apksim-plugin-wear-renderers"))
  add("apksimPlugins", project(":simulator-apksim-plugin-wff-runtime"))
  add(
    "simulatorApksimPeer",
    project(mapOf("path" to ":simulator-apksim-peer", "configuration" to "apksimPeerDex")),
  )
  // What `:simulator-host` and the modules it wires compile against but leave to the runtime.
  add("simulatorRobolectric", libs.robolectric)
  add("simulatorRobolectric", libs.junit)
  add("simulatorRobolectric", libs.javax.inject)
  add("simulatorRobolectric", libs.javax.annotation.api)
  // The androidx.test the simulator supplies to instrumented runs (`ApkClassConverter`'s
  // provided test classes), as compose-preview's Android daemon does.
  add("simulatorRobolectric", libs.androidx.test.core)
  add("simulatorRobolectric", libs.androidx.test.runner)
  add("simulatorRobolectric", libs.androidx.test.rules)
  add("simulatorRobolectric", libs.androidx.test.ext.junit)
  add("simulatorRobolectric", libs.androidx.test.espresso.core)

  // Silence SLF4J's "No SLF4J providers were found" warning on every CLI startup.
  runtimeOnly("org.slf4j:slf4j-nop:2.0.20")

  constraints {
    implementation("org.slf4j:slf4j-api") {
      version { strictly("2.0.17") }
      because("gradle-tooling-api strictly requires slf4j-api 2.0.17; ktor client pulls 2.0.18")
    }
  }

  testImplementation(kotlin("test"))
  testImplementation(libs.testballoon.framework.core)
  testImplementation(libs.junit)
  testImplementation(libs.truth)
}

configurations.named("runtimeClasspath") {
  resolutionStrategy.dependencySubstitution {
    substitute(module("org.jetbrains.compose.runtime:runtime"))
      .using(module("androidx.compose.runtime:runtime:1.13.0"))
      .because(
        "org.jetbrains.compose.runtime 1.13.0 is an empty shim whose jar filename collides with androidx.compose.runtime in distTar",
      )
    substitute(module("org.jetbrains.compose.runtime:runtime-saveable"))
      .using(module("androidx.compose.runtime:runtime-saveable:1.13.0"))
      .because(
        "org.jetbrains.compose.runtime 1.13.0 is an empty shim whose jar filename collides with androidx.compose.runtime in distTar",
      )
  }
}

@CacheableTask
abstract class StageRobolectricTask : DefaultTask() {
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.NAME_ONLY)
  abstract val inputFiles: ConfigurableFileCollection

  @get:OutputDirectory abstract val outputDir: DirectoryProperty

  @TaskAction
  fun stage() {
    val dir = outputDir.get().asFile
    dir.deleteRecursively()
    dir.mkdirs()
    for (file in inputFiles.files.sortedBy { it.name }) {
      when {
        file.name.endsWith(".aar") -> {
          ZipFile(file).use { zip ->
            val classes = zip.getEntry("classes.jar") ?: return@use
            zip.getInputStream(classes).use { stream ->
              File(dir, file.name.removeSuffix(".aar") + ".jar").outputStream().use {
                stream.copyTo(it)
              }
            }
          }
        }
        file.name.endsWith(".jar") -> {
          val dest = File(dir, file.name)
          file.copyTo(dest, overwrite = true)
          // HotSpot's AOT/CDS cache skips every class in a signed jar, and Bouncy Castle (~670
          // classes loaded on every Robolectric boot) is signed. OpenJDK does not require JCE
          // providers to be signed, so strip META-INF/*.{SF,RSA,DSA,EC} when staging.
          stripJarSignatures(dest)
        }
      }
    }
  }

  private fun stripJarSignatures(jar: File) {
    val hasSig =
      ZipFile(jar).use { zip ->
        val entries = zip.entries()
        var found = false
        while (entries.hasMoreElements()) {
          val name = entries.nextElement().name
          if (SIGNATURE_ENTRY.matches(name)) {
            found = true
            break
          }
        }
        found
      }
    if (!hasSig) return
    FileSystems.newFileSystem(jar.toPath(), null as ClassLoader?).use { fs ->
      val meta = fs.getPath("META-INF")
      if (!NioFiles.isDirectory(meta)) return@use
      NioFiles.list(meta)
        .use { s -> s.toList() }
        .filter { SIGNATURE_FILE.matches(it.fileName.toString()) }
        .forEach { NioFiles.delete(it) }
    }
  }

  companion object {
    private val SIGNATURE_ENTRY =
      Regex("^META-INF/[^/]+\\.(SF|RSA|DSA|EC)$", RegexOption.IGNORE_CASE)
    private val SIGNATURE_FILE = Regex("^.+\\.(SF|RSA|DSA|EC)$", RegexOption.IGNORE_CASE)
  }
}

// `lib-robolectric/`: the jars as they are, and each AAR (androidx.test's monitor and espresso's
// idling resources, which Robolectric depends on) as its `classes.jar`, under the AAR's name, since
// the simulator puts only jars on its classpath.
val stageRobolectric =
  tasks.register<StageRobolectricTask>("stageRobolectric") {
    inputFiles.from(simulatorRobolectric)
    outputDir.set(layout.buildDirectory.dir("lib-robolectric"))
  }

// The system apps (`system-apps/`): real apps standing in for those an emulator comes with, each
// bundled ahead of time (`android-simulator bundle`) into `lib-apps/`, which every phone installs.
val systemApps =
  configurations.create("systemApps") {
    isCanBeResolved = true
    isCanBeConsumed = false
  }

dependencies {
  add("systemApps", project(":system-apps:clock", "systemApp"))
  add("systemApps", project(":system-apps:settings", "systemApp"))
}

// The sidecars as the distribution ships them, as directories the bundling CLI runs from: the same
// files under the same names, so its stamps are the ones the installed CLI computes.
val stageSimulatorSidecar =
  tasks.register<Sync>("stageSimulatorSidecar") {
    from(simulatorSidecar)
    into(layout.buildDirectory.dir("staged/lib-simulator"))
  }

val stageDex2jar =
  tasks.register<Sync>("stageDex2jar") {
    from(simulatorDex2jar)
    into(layout.buildDirectory.dir("staged/lib-dex2jar"))
  }

/**
 * Runs this CLI's `bundle` on each system app's release APK, against the staged sidecars, into
 * [outputDir]: the release's `lib-apps/`. The converter runs on Java 21, from `--java` ([java]),
 * else `COMPOSE_PREVIEW_SIMULATOR_JAVA` as the CLI reads it.
 *
 * Each app bundles in a worker of its own, so the apps convert side by side. The bundles are cached
 * (the build cache): a CI run whose system apps, simulator and SDK platform are unchanged takes
 * them from the cache instead of converting again, as the converter's own cache does on one
 * machine.
 */
@CacheableTask
abstract class StageSystemAppsTask
@Inject
constructor(private val workers: WorkerExecutor, private val objects: ObjectFactory) :
  DefaultTask() {
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.NAME_ONLY)
  abstract val apks: ConfigurableFileCollection

  @get:Classpath abstract val cliClasspath: ConfigurableFileCollection

  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.NAME_ONLY)
  abstract val libSimulator: DirectoryProperty

  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.NAME_ONLY)
  abstract val libRobolectric: DirectoryProperty

  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.NAME_ONLY)
  abstract val libDex2jar: DirectoryProperty

  /** The Android SDK the CLI takes its platform's android.jar from. */
  @get:Internal abstract val androidSdk: Property<String>

  /**
   * The SDK's `platforms/<android-N>/android.jar`s: a bundle is for the highest of them (the CLI
   * finds it from `local.properties`' `sdk.dir`, else `ANDROID_HOME`), so a new platform rebundles.
   */
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  val platformJars: FileCollection
    get() =
      objects.fileTree().apply {
        androidSdk.orNull?.let { from(File(it, "platforms")) }
        include("*/android.jar")
      }

  @get:Input @get:Optional abstract val java: Property<String>

  @get:OutputDirectory abstract val outputDir: DirectoryProperty

  @TaskAction
  fun run() {
    val out = outputDir.get().asFile
    out.deleteRecursively()
    out.mkdirs()
    val found = apks.asFileTree.matching { include("**/*.apk") }.files.sortedBy { it.name }
    check(found.isNotEmpty()) { "no system app APKs to bundle" }
    val queue = workers.noIsolation()
    for (apk in found) {
      val name = apk.name.removeSuffix(".apk").removeSuffix("-release")
      queue.submit(BundleSystemApp::class.java) {
        this.apk.set(apk)
        this.bundle.set(File(out, "$name.simapp"))
        cliClasspath.from(this@StageSystemAppsTask.cliClasspath)
        libSimulator.set(this@StageSystemAppsTask.libSimulator)
        libRobolectric.set(this@StageSystemAppsTask.libRobolectric)
        libDex2jar.set(this@StageSystemAppsTask.libDex2jar)
        java.set(this@StageSystemAppsTask.java)
      }
    }
  }
}

/** [StageSystemAppsTask]'s bundling of one APK: the CLI's `bundle`, in a JVM of its own. */
abstract class BundleSystemApp @Inject constructor(private val exec: ExecOperations) :
  WorkAction<BundleSystemApp.Parameters> {
  interface Parameters : WorkParameters {
    val apk: RegularFileProperty
    val bundle: RegularFileProperty
    val cliClasspath: ConfigurableFileCollection
    val libSimulator: DirectoryProperty
    val libRobolectric: DirectoryProperty
    val libDex2jar: DirectoryProperty
    val java: Property<String>
  }

  override fun execute() {
    val p = parameters
    exec.javaexec {
      classpath = p.cliClasspath
      mainClass.set("ee.schimke.composeai.cli.simulator.SimulatorMainKt")
      systemProperty("composeai.cli.libSimulatorDir", p.libSimulator.get().asFile.path)
      systemProperty("composeai.cli.libRobolectricDir", p.libRobolectric.get().asFile.path)
      systemProperty("composeai.cli.libDex2jarDir", p.libDex2jar.get().asFile.path)
      args("bundle", p.apk.get().asFile.path, "-o", p.bundle.get().asFile.path)
      p.java.orNull?.let { args("--java", it) }
    }
  }
}

// The Android SDK the CLI takes its platform android.jar from: `local.properties`' `sdk.dir` (the
// APKs are built in this checkout), else `ANDROID_HOME` / `ANDROID_SDK_ROOT`.
val androidSdkDir: Provider<String> =
  providers
    .fileContents(isolated.rootProject.projectDirectory.file("local.properties"))
    .asText
    .map { text ->
      Properties().apply { load(text.reader()) }.getProperty("sdk.dir").orEmpty().trim()
    }
    .filter { it.isNotEmpty() }
    .orElse(providers.environmentVariable("ANDROID_HOME"))
    .orElse(providers.environmentVariable("ANDROID_SDK_ROOT"))

val stageSystemApps =
  tasks.register<StageSystemAppsTask>("stageSystemApps") {
    apks.from(systemApps)
    cliClasspath.from(sourceSets.main.map { it.runtimeClasspath })
    libSimulator.set(layout.dir(stageSimulatorSidecar.map { it.destinationDir }))
    libRobolectric.set(stageRobolectric.flatMap { it.outputDir })
    libDex2jar.set(layout.dir(stageDex2jar.map { it.destinationDir }))
    androidSdk.set(androidSdkDir)
    java.set(
      providers
        .gradleProperty("simulatorJava")
        .orElse(providers.environmentVariable("COMPOSE_PREVIEW_SIMULATOR_JAVA")),
    )
    outputDir.set(layout.buildDirectory.dir("lib-apps"))
  }

// The system apps go into the distribution with `-Pandroid-simulator.systemApps=true`, as the
// release and CI builds pass it: bundling converts each app (about half a minute) on Java 21.
val includeSystemApps =
  providers.gradleProperty("android-simulator.systemApps").map { it.toBoolean() }.getOrElse(false)

// The stand-ins an APK's own x86_64 libraries load against on a Linux x86_64 host
// (host-natives/bionic/build.sh, docs/design/SIMULATOR_BIONIC.md), as `lib-bionic/`: it needs
// clang, and they are Linux x86_64 binaries, built against the build host's glibc. On by default
// where they can be built and run (Linux x86_64 with clang on the PATH), so a local build runs
// React Native and Flutter apps as the release does; `-Pandroid-simulator.bionic=true|false` says
// so either way, as the release and CI builds pass it.
val bionicHost =
  System.getProperty("os.name") == "Linux" &&
    System.getProperty("os.arch") in setOf("amd64", "x86_64") &&
    (System.getenv("PATH") ?: "").split(File.pathSeparator).any { File(it, "clang").canExecute() }
val includeBionic =
  providers.gradleProperty("android-simulator.bionic").map { it.toBoolean() }.getOrElse(bionicHost)

val stageBionic =
  tasks.register<Exec>("stageBionic") {
    val script = rootProject.file("host-natives/bionic/build.sh")
    val out = layout.buildDirectory.dir("staged/lib-bionic")
    inputs.dir(rootProject.file("host-natives/bionic"))
    inputs.dir(rootProject.file("host-natives/react-native/shim"))
    outputs.dir(out)
    doFirst { out.get().asFile.apply { deleteRecursively() }.mkdirs() }
    commandLine("bash", script.absolutePath, out.get().asFile.absolutePath)
  }

// The host Flutter shim (host-natives/flutter/build.sh, docs/design/SIMULATOR_FLUTTER.md), as
// `lib-flutter/`, with the stand-ins above and under the same property: it needs a C++ compiler,
// and it is a Linux x86_64 binary. The engine it runs is fetched per APK, not bundled.
val stageFlutter =
  tasks.register<Exec>("stageFlutter") {
    val script = rootProject.file("host-natives/flutter/build.sh")
    val out = layout.buildDirectory.dir("staged/lib-flutter")
    inputs.dir(rootProject.file("host-natives/flutter/shim"))
    inputs.file(script)
    outputs.dir(out)
    doFirst { out.get().asFile.apply { deleteRecursively() }.mkdirs() }
    commandLine("bash", script.absolutePath, out.get().asFile.absolutePath)
  }

/**
 * ANGLE for macOS, OpenGL ES over Metal, as macOS has no EGL of its own: the archive the version
 * catalog pins, downloaded from the release `angle.yml` published it as, checked and unpacked.
 * Prebuilt, so a distribution built on Linux has it too.
 */
@CacheableTask
abstract class StageAngleTask
@Inject
constructor(private val files: FileSystemOperations, private val archives: ArchiveOperations) :
  DefaultTask() {
  @get:Input abstract val release: Property<String>

  @get:Input abstract val sha256: Property<String>

  @get:OutputDirectory abstract val output: DirectoryProperty

  @TaskAction
  fun stage() {
    val archive = ReleaseDownload.fetch(release.get(), "angle-macos-arm64.tar.gz", sha256.get())
    val tar = File(temporaryDir, "angle.tar.gz").apply { writeBytes(archive) }
    files.sync {
      from(archives.tarTree(archives.gzip(tar))) {
        include("libEGL.dylib", "libGLESv2.dylib", "LICENSE")
      }
      into(output.dir("macos-arm64"))
    }
  }
}

val stageAngle =
  tasks.register<StageAngleTask>("stageAngle") {
    release.set(libs.versions.angle)
    sha256.set(libs.versions.angleSha256)
    output.set(layout.buildDirectory.dir("angle"))
  }

distributions {
  main {
    distributionBaseName.set("android-simulator")
    contents {
      into("lib-simulator") { from(simulatorSidecar) }
      into("lib-robolectric") { from(stageRobolectric) }
      into("lib-dex2jar") { from(simulatorDex2jar) }
      into("lib-extractors") { from(simulatorExtractors) }
      into("lib-leaks") { from(simulatorLeaks) }
      into("lib-apksim") { from(simulatorApksimPeer) }
      into("lib-apksim-plugins") { from(apksimPlugins) }
      into("lib-filament") { from(filamentSidecar) }
      if (includeSystemApps) into("lib-apps") { from(stageSystemApps) }
      if (includeBionic) into("lib-bionic") { from(stageBionic) }
      if (includeBionic) into("lib-flutter") { from(stageFlutter) }
      // Empty, and so left out, where there is no loader (`android-simulator.elfLoader`).
      into("lib-elfloader") { from(simulatorElfLoader) }
      // macOS's EGL: SimulatorJvm names it to LWJGL there.
      into("lib-angle") { from(stageAngle) }
    }
  }
}

// `--desktop` names its window's X11 class (WM_CLASS) per app, so docks group the window with the
// launcher `desktop install` writes (DesktopLaunch.nameX11WindowClass, as cadence does). The field
// is in `sun.awt.X11`, which only Linux's `java.desktop` has: the Unix start script opens it on
// Linux alone, so a macOS JDK prints no warning about a package it lacks.
tasks.named<CreateStartScripts>("startScripts") {
  doLast {
    val script = unixScript
    val marker = "DEFAULT_JVM_OPTS=\"\"\n"
    val text = script.readText()
    check(marker in text) { "the start script no longer sets DEFAULT_JVM_OPTS" }
    script.writeText(
      text.replaceFirst(
        marker,
        marker +
          "case \"\$( uname )\" in Linux*) " +
          "DEFAULT_JVM_OPTS=\"--add-opens=java.desktop/sun.awt.X11=ALL-UNNAMED\" ;; esac\n",
      ),
    )
  }
}

tasks.named<Tar>("distTar") {
  compression = Compression.GZIP
  archiveExtension.set("tar.gz")
}

// -------------------------------------------------------------------------------------------------
// Desktop installers of the CLI (deb, msi, dmg), as yschimke/cadence ships its desktop app:
// jpackage
// for the OS it runs on, with a Java 21 runtime of its own (jlinked with every module and its
// `bin/`,
// so the simulator JVM runs on it too and nothing else need be installed but an Android SDK).
//
// `./gradlew :simulator-cli:packageInstaller` writes build/jpackage/out/android-simulator*.<type>.
// The JDK that runs jlink and jpackage, and whose modules the runtime is, is 21 or later: the
// `jpackageJdk` Gradle property, else $JPACKAGE_JDK, else the JDK running Gradle.
//
// jpackage puts every jar under --input on the launcher's classpath, so --input holds only `lib/`;
// the sidecars (`lib-simulator/`, `lib-robolectric/`, `lib-dex2jar/`) go in as --app-content,
// beside
// the app directory ($APPDIR/.. on every OS), which `composeai.cli.appHome` names. The launcher's
// own
// path goes in `composeai.cli.launcher`, which `desktop install` writes into the launchers it
// makes.

@DisableCachingByDefault(because = "Builds a native installer with jpackage")
abstract class PackageInstallerTask : DefaultTask() {
  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val distribution: DirectoryProperty

  @get:Input abstract val jdkHome: Property<String>

  @get:Input abstract val installerType: Property<String>

  @get:Input abstract val appVersion: Property<String>

  @get:Input abstract val os: Property<String>

  /**
   * Templates jpackage takes in place of its own (`packaging/jpackage/<os>`), when there are any.
   */
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val resources: DirectoryProperty

  @get:OutputDirectory abstract val workDir: DirectoryProperty

  @get:Inject abstract val exec: ExecOperations

  @get:Inject abstract val files: FileSystemOperations

  @TaskAction
  fun build() {
    val work = workDir.get().asFile
    files.delete { delete(work) }
    work.mkdirs()
    val jdk = File(jdkHome.get())
    val exe = if (os.get() == "windows") ".exe" else ""
    val dist = distribution.get().asFile
    val runtime = File(work, "runtime")
    exec.exec {
      commandLine(
        File(jdk, "bin/jlink$exe").path,
        "--module-path",
        File(jdk, "jmods").path,
        "--add-modules",
        "ALL-MODULE-PATH",
        "--strip-debug",
        "--no-header-files",
        "--no-man-pages",
        "--output",
        runtime.path,
      )
    }
    val input = File(work, "input")
    files.copy {
      from(File(dist, "lib"))
      into(input)
    }
    val mainJar =
      input.listFiles().orEmpty().map { it.name }.single { it.startsWith("simulator-cli-") }
    val launcher =
      when (os.get()) {
        "mac" -> "\$APPDIR/../MacOS/android-simulator"
        "windows" -> "\$APPDIR/../android-simulator.exe"
        else -> "\$APPDIR/../../bin/android-simulator"
      }
    val javaOptions = buildList {
      add("-Dcomposeai.cli.appHome=\$APPDIR/..")
      add("-Dcomposeai.cli.launcher=$launcher")
      // As the Unix start script does on Linux: `--desktop` names its window's X11 class.
      if (os.get() == "linux") add("--add-opens=java.desktop/sun.awt.X11=ALL-UNNAMED")
    }
    val args = buildList {
      add(File(jdk, "bin/jpackage$exe").path)
      addAll(listOf("--type", installerType.get()))
      addAll(listOf("--name", "android-simulator"))
      addAll(listOf("--app-version", appVersion.get()))
      addAll(listOf("--vendor", "Yuri Schimke"))
      addAll(listOf("--description", "Run Android APKs on the JVM with Robolectric's simulator"))
      addAll(listOf("--about-url", "https://github.com/yschimke/android-simulator"))
      addAll(listOf("--input", input.path))
      addAll(listOf("--main-jar", mainJar))
      addAll(listOf("--main-class", "ee.schimke.composeai.cli.simulator.SimulatorMainKt"))
      addAll(listOf("--runtime-image", runtime.path))
      addAll(
        listOf(
          "--app-content",
          // `lib-apps/` too when the distribution has the system apps
          // (`android-simulator.systemApps`), and `lib-bionic/` its stand-ins and `lib-flutter/`
          // the host Flutter shim (`android-simulator.bionic`), and `lib-elfloader/` the ELF
          // loader (`android-simulator.elfLoader`). `lib-angle/` is macOS's alone.
          listOfNotNull(
              "lib-simulator",
              "lib-robolectric",
              "lib-dex2jar",
              "lib-extractors",
              "lib-leaks",
              "lib-apksim-plugins",
              "lib-filament",
              "lib-apps",
              "lib-bionic",
              "lib-flutter",
              "lib-elfloader",
              "lib-angle".takeIf { os.get() == "mac" },
            )
            .map { File(dist, it) }
            .filter { it.isDirectory }
            .joinToString(",") { it.path },
        ),
      )
      javaOptions.forEach { addAll(listOf("--java-options", it)) }
      addAll(listOf("--dest", File(work, "out").path))
      when (os.get()) {
        "linux" -> {
          addAll(listOf("--linux-package-name", "android-simulator"))
          addAll(listOf("--linux-app-category", "devel"))
          addAll(listOf("--linux-deb-maintainer", "yuri@schimke.ee"))
          // packaging/jpackage/linux: /usr/bin/android-simulator from the postinst and prerm, and
          // the control file's `Recommends: bubblewrap, …`, which `--desktop`'s sandbox runs on.
          addAll(listOf("--resource-dir", File(work, "resources").path))
        }
        "mac" -> {
          addAll(listOf("--mac-package-identifier", "ee.schimke.androidsimulator"))
          addAll(listOf("--mac-package-name", "Android Simulator"))
        }
        "windows" -> {
          // A command-line tool: its launcher keeps a console.
          add("--win-console")
          add("--win-dir-chooser")
          // Fixed, so a newer MSI upgrades an older one in place.
          addAll(listOf("--win-upgrade-uuid", "5f0c7e47-2a0e-4c1e-9f5b-7a1f2f8f0d3a"))
        }
      }
    }
    if (os.get() == "linux") {
      files.copy {
        from(resources)
        into(File(work, "resources"))
      }
    }
    exec.exec { commandLine(args) }
  }
}

val currentOs: String =
  System.getProperty("os.name").let {
    when {
      it.startsWith("Mac") -> "mac"
      it.startsWith("Windows") -> "windows"
      else -> "linux"
    }
  }

tasks.register<PackageInstallerTask>("packageInstaller") {
  group = "distribution"
  description = "Builds this OS's installer of the CLI (deb, msi or dmg) with jpackage."
  dependsOn(tasks.named("installDist"))
  distribution.set(layout.buildDirectory.dir("install/android-simulator"))
  os.set(currentOs)
  installerType.set(
    providers
      .gradleProperty("installerType")
      .orElse(
        when (currentOs) {
          "mac" -> "dmg"
          "windows" -> "msi"
          else -> "deb"
        },
      ),
  )
  jdkHome.set(
    providers
      .gradleProperty("jpackageJdk")
      .orElse(providers.environmentVariable("JPACKAGE_JDK"))
      .orElse(providers.systemProperty("java.home")),
  )
  // jpackage takes only numbers. On macOS it rejects a major version of 0 in CFBundleVersion, so
  // only pre-1.0 versions (including 0.0.0-head CI builds) clamp major to 1.
  appVersion.set(
    provider {
      val parts = project.version.toString().substringBefore('-').split('.').map { it.toInt() }
      val major = if (currentOs == "mac") parts[0].coerceAtLeast(1) else parts[0]
      listOf(major, parts.getOrElse(1) { 0 }, parts.getOrElse(2) { 0 }).joinToString(".")
    },
  )
  workDir.set(layout.buildDirectory.dir("jpackage"))
  resources.set(rootProject.layout.projectDirectory.dir("packaging/jpackage/$currentOs"))
}

// The desktop windows as they draw, a PNG each (`DesktopPreviewShots`), for the PR before/after
// comment (`.github/workflows/web-preview.yml`). Needs a display (`xvfb-run`), so `test` leaves it
// out.
tasks.named<Test>("test") { filter { excludeTestsMatching("*.DesktopPreviewShots") } }

/** `lib-filament/` as the distribution has it, for the desktop previews' 3D view. */
val stageFilament =
  tasks.register<Sync>("stageFilament") {
    from(filamentSidecar)
    into(layout.buildDirectory.dir("staged/lib-filament"))
  }

tasks.register<Test>("desktopPreviews") {
  description = "Paints the desktop windows into build/desktop-previews (under a display)."
  testClassesDirs = sourceSets.test.get().output.classesDirs
  classpath = sourceSets.test.get().runtimeClasspath
  useJUnitPlatform { includeEngines("junit-jupiter") }
  filter { includeTestsMatching("*.DesktopPreviewShots") }
  // `-Pdesktop.previews.extraScale=1.5`: the windows as a 150% Linux desktop shows them
  // (HostUiScale's fraction, which Java's X11 toolkit leaves to the windows), into their own
  // directory beside the 100% ones.
  val extraScale = providers.gradleProperty("desktop.previews.extraScale").orNull
  val out =
    layout.buildDirectory.dir(
      if (extraScale == null) "desktop-previews" else "desktop-previews-scaled",
    )
  outputs.dir(out)
  outputs.upToDateWhen { false }
  systemProperty("desktop.previews.out", out.get().asFile.absolutePath)
  systemProperty("java.awt.headless", "false")
  extraScale?.let { systemProperty("composeai.ui.extraScale", it) }
  // Filament's classes are Java 21's, as the CLI's own runtime is.
  javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
  val filament = stageFilament.map { it.destinationDir }
  inputs.files(stageFilament)
  doFirst { systemProperty("composeai.cli.lib.filamentDir", filament.get().absolutePath) }
}
