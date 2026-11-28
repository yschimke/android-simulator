// Host-side controller, virtual ADB/gRPC device, live reload, pool, paired launch, scenario runner,
// DWF runtime resolver, and host-natives provisioning for `android-simulator`.
//
// Self-contained: zero project dependencies on `:cli` or `:bundle-format`. Packages a standalone
// `android-simulator` distribution (`installDist` / `distTar`) with `lib-simulator/`,
// `lib-robolectric/` and `lib-dex2jar/` staged alongside its `bin/` and `lib/`.
import java.util.zip.ZipFile

plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.kotlin.serialization)
  application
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

val simulatorDex2jar =
  configurations.create("simulatorDex2jar") {
    isCanBeResolved = true
    isCanBeConsumed = false
  }

dependencies {
  // The converted-APK cache, converter, simulator JVM command line and Data Layer hub, shared with
  // `AppSimulatorLauncher` for hosts that launch simulators themselves.
  implementation(project(":simulator-launch"))
  implementation(libs.composeai.common.io)

  implementation(libs.kotlinx.serialization.json)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.ktor.client.core)
  implementation(libs.ktor.client.okhttp)
  implementation(libs.okhttp)
  implementation(libs.asm.commons)
  implementation("org.gradle:gradle-tooling-api:9.9.2")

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
  add("simulatorDex2jar", libs.dex2jar.tools)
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

  constraints {
    implementation("org.slf4j:slf4j-api") {
      version { strictly("2.0.17") }
      because("gradle-tooling-api strictly requires slf4j-api 2.0.17; ktor client pulls 2.0.18")
    }
  }

  testImplementation(kotlin("test"))
  testImplementation(libs.junit)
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
          file.copyTo(File(dir, file.name), overwrite = true)
        }
      }
    }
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

distributions {
  main {
    distributionBaseName.set("android-simulator")
    contents {
      into("lib-simulator") { from(simulatorSidecar) }
      into("lib-robolectric") { from(stageRobolectric) }
      into("lib-dex2jar") { from(simulatorDex2jar) }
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
