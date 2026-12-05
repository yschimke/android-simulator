// Android XR Full Space: Jetpack XR SceneRuntime, RenderingRuntime, and PerceptionRuntime
// providers (compiled against unpacked compileOnly AARs so zero XR jars ship in lib-simulator/),
// a 3D perspective panel compositor with inverse-homography touch routing, simulated ARCore room
// walls and persistent anchors, and the Android XR control panel.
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
  testRuntimeOnly(files(androidJar))
}

tasks.withType<Test>().configureEach {
  // Keep android.jar last so org.json resolves to libs.json.org rather than Android SDK stubs.
  doFirst {
    val (androidJars, rest) = classpath.files.partition { it.name == "android.jar" }
    classpath = files(rest + androidJars)
  }
}
