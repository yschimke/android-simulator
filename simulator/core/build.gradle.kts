// Shared core of the Robolectric simulator host: navigation, protocol, displays, inputs,
// networking, media, permissions, notifications, background work, AppSearch shadows, and the
// APK dex-to-jar converter.
//
// Plain Java against android.jar and Robolectric slices — no Kotlin stdlib to collide with the
// simulated APK's own classes.
import java.util.Properties
import java.util.zip.ZipFile

plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  `java-library`
}

val androidJar: Provider<File> =
  providers
    .environmentVariable("ANDROID_HOME")
    .orElse(providers.environmentVariable("ANDROID_SDK_ROOT"))
    .orElse(
      providers
        .fileContents(isolated.rootProject.projectDirectory.file("local.properties"))
        .asText
        .map { text ->
          Properties().apply { load(text.reader()) }.getProperty("sdk.dir").orEmpty().trim()
        },
    )
    .map { sdk ->
      val platforms = File(sdk, "platforms")
      platforms
        .listFiles { f -> f.isDirectory && f.name.startsWith("android-") }
        .orEmpty()
        .map { File(it, "android.jar") }
        .filter { it.isFile }
        .maxByOrNull {
          it.parentFile.name.removePrefix("android-").substringBefore('.').toIntOrNull() ?: 0
        }
        ?: error(
          "`:simulator-core` compiles against an Android SDK platform's android.jar, and none was " +
            "found under $platforms. Install a platform (sdkmanager \"platforms;android-36\").",
        )
    }

// Compile-only stand-ins for the androidx AppSearch types (`Shadow*Storage`). The APK supplies
// the real classes at run time.
val androidxStubs: SourceSet = sourceSets.create("androidxStubs")

dependencies {
  compileOnly(androidxStubs.output)
  // Public SimulatorPlugin SPI implemented by built-in and app-supplied simulator plugins.
  api(project(":simulator-plugin-api"))
  // Finding, launching and driving the host Chromium of `--browser device` (and `--browser host`).
  api(project(":simulator-chromium"))
  // The findings' rules and the error report, which the CLI has too for its other backends.
  api(project(":simulator-findings"))

  val robolectricSlices: List<Provider<MinimalExternalModuleDependency>> =
    listOf(
      libs.robolectricSimulator,
      libs.robolectric,
      libs.robolectricShadowsFramework,
      libs.robolectricShadowapi,
      libs.robolectricPluginapi,
      libs.robolectricAnnotations,
      libs.robolectricUtils,
      libs.robolectricSandbox,
      libs.robolectricResources,
    )
  for (slice in robolectricSlices) {
    compileOnly(slice) { isTransitive = false }
  }
  compileOnly(libs.javax.annotation.api)
  compileOnly(libs.javax.inject)
  compileOnly(libs.guava.android)
  compileOnly(files(androidJar))
  compileOnly(libs.dex2jar.tools)
  compileOnly(libs.junit)
  compileOnly(libs.asm)
  // LibraryRelocation's ClassRemapper; on the converter's class path through lib-dex2jar/.
  compileOnly(libs.asm.commons)
  // OpenGL ES on the host's EGL (HostGl): GLSurfaceView and game engines draw with Mesa, or
  // ANGLE, through these; without a host EGL the simulator keeps its GPU-less answers. Loaded
  // outside the sandbox (SimulatorSandbox: doNotAcquirePackage("org.lwjgl.")), once a process.
  implementation(libs.lwjgl)
  implementation(libs.lwjgl.egl)
  implementation(libs.lwjgl.opengles)
  // Ogg Vorbis for a host with no ffmpeg (media/Vorbis).
  implementation(libs.lwjgl.stb)
  for (natives in listOf("linux", "linux-arm64", "macos", "macos-arm64", "windows")) {
    runtimeOnly(variantOf(libs.lwjgl) { classifier("natives-$natives") })
    runtimeOnly(variantOf(libs.lwjgl.opengles) { classifier("natives-$natives") })
    runtimeOnly(variantOf(libs.lwjgl.stb) { classifier("natives-$natives") })
  }
  // The network inspector's interceptor links against the app's own OkHttp 5 at run time.
  compileOnly(libs.okhttp)

  testCompileOnly(files(androidJar))
  testImplementation(libs.junit)
  testImplementation(libs.robolectric) { isTransitive = false }
  testImplementation(libs.robolectricSandbox) { isTransitive = false }
  testImplementation(libs.robolectricAnnotations) { isTransitive = false }
  testImplementation(libs.robolectricShadowapi) { isTransitive = false }
  // ShadowLog, which AppErrorsTest logs through as the app's android.util.Log does.
  testImplementation(libs.robolectricShadowsFramework) { isTransitive = false }
  testImplementation(libs.guava.android)
  testImplementation(libs.json.org)
  testImplementation(libs.dex2jar.tools)
  testImplementation(libs.asm)
  testImplementation(libs.asm.commons)
  testImplementation(libs.apksig)
  testImplementation(libs.okhttp)
  // AndroidPbeProvider reaches Bouncy Castle reflectively; lib-robolectric/ has it at run time.
  testRuntimeOnly(libs.bouncycastle.bcprov)
}

// The TV remote and Car panels draw themselves like the controllers they stand for: their
// documents are captured at build time by `:simulator-controls-rc` and shipped here as the
// resources `simulator-panels/<id>.rc`, which `TvRemoteControls.document()` and the car plugin's
// panel return (the car plugin is on this module's classpath).
val panelDocuments =
  configurations.create("panelDocuments") {
    isCanBeConsumed = false
    isCanBeResolved = true
  }

dependencies {
  panelDocuments(project(path = ":simulator-controls-rc", configuration = "panelDocuments"))
}

sourceSets["main"].resources.srcDir(panelDocuments)

tasks.withType<Test>().configureEach {
  jvmArgs(
    "--add-opens=java.base/java.net=ALL-UNNAMED",
    "--add-opens=java.base/java.io=ALL-UNNAMED",
    // PathIterator's buffer (DisplayListsTest), as the simulator JVM opens it (SimulatorJvm).
    "--add-opens=java.base/java.nio=ALL-UNNAMED",
  )
  // ApkClassConverterVersionTest hashes the converter's source: an edit that compiles to the same
  // classes (a comment) must still run it.
  inputs
    .file("src/main/java/ee/schimke/composeai/simulator/ApkClassConverter.java")
    .withPathSensitivity(PathSensitivity.RELATIVE)
    .withPropertyName("apkClassConverterSource")
}

@CacheableTask
abstract class UnpackCoreAarClasses : DefaultTask() {
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.NAME_ONLY)
  abstract val aars: ConfigurableFileCollection
  @get:OutputDirectory abstract val jars: DirectoryProperty

  @TaskAction
  fun unpack() {
    val dir =
      jars.get().asFile.apply {
        deleteRecursively()
        mkdirs()
      }
    for (aar in aars.files) {
      ZipFile(aar).use { zip ->
        val entry = zip.getEntry("classes.jar") ?: return@use
        zip.getInputStream(entry).use { input ->
          File(dir, aar.name.removeSuffix(".aar") + ".jar").outputStream().use { input.copyTo(it) }
        }
      }
    }
  }
}

@Suppress("UnstableApiUsage")
testing {
  suites {
    register<JvmTestSuite>("robolectricTest") {
      useJUnitJupiter(libs.versions.jupiter)
      dependencies {
        implementation(platform(libs.junit.bom))
        implementation(libs.junit)
        implementation(libs.robolectricJunitPlatform)
        runtimeOnly(libs.junit.vintage.engine)
        implementation(files(sourceSets.main.map { it.output.classesDirs }))
        implementation(project(":simulator-plugin-api"))
        // The WebView's engine (SimulatorShadowWebViewTest); org.json is the sandbox's.
        implementation(project(":simulator-chromium"))
        implementation(project(":simulator-findings"))
        implementation(libs.robolectric)
        implementation(files(androidJar))
        // HostGl (SimulatorShadowGLSurfaceViewTest draws with the host's EGL where it has one).
        implementation(libs.lwjgl)
        implementation(libs.lwjgl.egl)
        implementation(libs.lwjgl.opengles)
        implementation(libs.lwjgl.stb)
        val lwjgl = libs.versions.lwjgl.get()
        for (natives in listOf("linux", "linux-arm64", "macos", "macos-arm64")) {
          runtimeOnly("org.lwjgl:lwjgl:$lwjgl:natives-$natives")
          runtimeOnly("org.lwjgl:lwjgl-opengles:$lwjgl:natives-$natives")
          runtimeOnly("org.lwjgl:lwjgl-stb:$lwjgl:natives-$natives")
        }
        // WorldServicesTest: the CLI's hub and the device's world, in the test's own JVM.
        implementation(project(":simulator-launch"))
        implementation(project(":simulator-world"))
      }
      targets.all {
        testTask.configure {
          systemProperty("robolectric.logging", "stderr")
          // Benchmarks run on their own (worldBenchmark), not with every check.
          filter { excludeTestsMatching("*Benchmark") }
          // Run by robolectricApi37Test.
          filter { excludeTestsMatching("*AppFunctionSearchTest") }
        }
      }
    }
  }
}

/** The tests that ask for API 37, which Robolectric runs on Java 21 and up only. */
val robolectricApi37Test =
  tasks.register<Test>("robolectricApi37Test") {
    description = "Runs the Robolectric tests that need API 37, on Java 21."
    group = "verification"
    val suite = sourceSets["robolectricTest"]
    testClassesDirs = suite.output.classesDirs
    classpath = suite.runtimeClasspath
    useJUnitPlatform()
    filter { includeTestsMatching("*AppFunctionSearchTest") }
    systemProperty("robolectric.logging", "stderr")
    javaLauncher.set(
      javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) },
    )
  }

/** `WorldBenchmark`: a world binder call against the in-process path, printed as a table. */
tasks.register<Test>("worldBenchmark") {
  description = "Times PowerManager calls answered in-process and by the device's world."
  group = "benchmark"
  val suite = sourceSets["robolectricTest"]
  testClassesDirs = suite.output.classesDirs
  classpath = suite.runtimeClasspath
  useJUnitPlatform()
  filter { includeTestsMatching("*WorldBenchmark") }
  systemProperty("robolectric.logging", "stderr")
  for (name in listOf("benchmark.warmup", "benchmark.calls", "benchmark.callbacks")) {
    providers.gradleProperty(name).orNull?.let { systemProperty(name, it) }
  }
  testLogging { showStandardStreams = true }
  outputs.upToDateWhen { false }
}

val robolectricTestAars =
  configurations.create("robolectricTestAars") {
    isCanBeResolved = true
    isCanBeConsumed = false
  }

dependencies { "robolectricTestAars"(libs.robolectric) }

val unpackRobolectricTestJars =
  tasks.register<UnpackCoreAarClasses>("unpackRobolectricTestJars") {
    aars.from(
      robolectricTestAars.elements.map { set -> set.filter { it.asFile.name.endsWith(".aar") } },
    )
    jars.set(layout.buildDirectory.dir("robolectric-test-jars"))
  }

dependencies {
  "robolectricTestRuntimeOnly"(
    files(
        unpackRobolectricTestJars.flatMap { it.jars }.map { dir -> dir.asFileTree.files.sorted() },
      )
      .builtBy(unpackRobolectricTestJars),
  )
}

tasks.named("test") { dependsOn(testing.suites.named("robolectricTest"), robolectricApi37Test) }
