// Android XR Full Space: Jetpack XR SceneRuntime, RenderingRuntime, and PerceptionRuntime
// providers (compiled against unpacked compileOnly AARs so zero XR jars ship in lib-simulator/),
// a 3D perspective panel compositor with inverse-homography touch routing, simulated ARCore room
// walls and persistent anchors, and the Android XR control panel.
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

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
          "`:simulator-xr` compiles against an Android SDK platform's android.jar, and " +
            "none was found under $platforms.",
        )
    }

val xrApiArtifacts =
  configurations.create("xrApiArtifacts") {
    isCanBeResolved = true
    isCanBeConsumed = false
    isTransitive = false
  }

dependencies {
  for (aar in
    listOf<Provider<MinimalExternalModuleDependency>>(
      libs.xr.runtime.asProvider(),
      libs.xr.scenecore.runtime,
      libs.xr.arcore.runtime,
    )) {
    addProvider<MinimalExternalModuleDependency, ExternalModuleDependency>("xrApiArtifacts", aar) {
      artifact { type = "aar" }
    }
  }
  add("xrApiArtifacts", libs.xr.runtime.interfaces)
}

@CacheableTask
abstract class UnpackXrApiJars : DefaultTask() {
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.NAME_ONLY)
  abstract val artifacts: ConfigurableFileCollection

  @get:OutputDirectory abstract val jars: DirectoryProperty

  @TaskAction
  fun unpack() {
    val dir =
      jars.get().asFile.apply {
        deleteRecursively()
        mkdirs()
      }
    for (file in artifacts.files.sortedBy { it.name }) {
      if (file.name.endsWith(".aar")) {
        ZipFile(file).use { zip ->
          val entry = zip.getEntry("classes.jar") ?: return@use
          zip.getInputStream(entry).use { input ->
            File(dir, file.name.removeSuffix(".aar") + ".jar").outputStream().use {
              input.copyTo(it)
            }
          }
        }
      } else if (file.name.endsWith(".jar")) {
        file.copyTo(File(dir, file.name), overwrite = true)
      }
    }
  }
}

val unpackXrApiJars =
  tasks.register<UnpackXrApiJars>("unpackXrApiJars") {
    artifacts.from(xrApiArtifacts)
    jars.set(layout.buildDirectory.dir("xr-api-jars"))
  }

val xrApiJars =
  files(unpackXrApiJars.flatMap { it.jars }.map { dir -> dir.asFileTree.files.sorted() })
    .builtBy(unpackXrApiJars)

dependencies {
  api(project(":simulator-core"))

  // Compile-only against Jetpack XR SPI interfaces and kotlinx-coroutines (the APK supplies the
  // runtime copies inside the sandbox). Zero third-party XR jars are shipped in lib-simulator/.
  compileOnly(xrApiJars)
  compileOnly(libs.kotlinx.coroutines.core)

  val robolectricSlices: List<Provider<MinimalExternalModuleDependency>> =
    listOf(
      libs.robolectric,
      libs.robolectricShadowsFramework,
      libs.robolectricShadowapi,
      libs.robolectricAnnotations,
      libs.robolectricUtils,
      libs.robolectricSandbox,
    )
  for (slice in robolectricSlices) {
    compileOnly(slice) { isTransitive = false }
  }
  compileOnly(files(androidJar))

  testImplementation(libs.junit)
  testImplementation(libs.json.org)
  testImplementation(libs.kotlinx.coroutines.core)
  testImplementation(xrApiJars)
  testCompileOnly(files(androidJar))
}

// Plain JVM tests proxy SceneRuntime/PerceptionRuntime (which reference Android types like
// Activity/View/Bundle), while also using real org.json (`libs.json.org`). Strip `org/json/` from
// a cached copy of `android.jar` so `org.json` never resolves to Android SDK stubs and the test
// task stays fully Gradle configuration-cache compatible.
@CacheableTask
abstract class StripOrgJsonFromAndroidJar : DefaultTask() {
  @get:InputFile
  @get:PathSensitive(PathSensitivity.NAME_ONLY)
  abstract val inputJar: RegularFileProperty

  @get:OutputFile abstract val outputJar: RegularFileProperty

  @TaskAction
  fun strip() {
    val out = outputJar.get().asFile
    out.parentFile.mkdirs()
    ZipFile(inputJar.get().asFile).use { zip ->
      ZipOutputStream(out.outputStream().buffered()).use { zos ->
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
          val entry = entries.nextElement()
          if (entry.name.startsWith("org/json/")) continue
          zos.putNextEntry(ZipEntry(entry.name))
          if (!entry.isDirectory) {
            zip.getInputStream(entry).use { it.copyTo(zos) }
          }
          zos.closeEntry()
        }
      }
    }
  }
}

val androidTestStubsJar =
  tasks.register<StripOrgJsonFromAndroidJar>("stripOrgJsonFromAndroidJar") {
    inputJar.fileProvider(androidJar)
    outputJar.set(layout.buildDirectory.file("android-test-stubs/android-no-org-json.jar"))
  }

dependencies {
  testRuntimeOnly(
    files(androidTestStubsJar.flatMap { it.outputJar }).builtBy(androidTestStubsJar),
  )
}
