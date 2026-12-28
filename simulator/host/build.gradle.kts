// `compose-preview android-simulator`: composition root and `-javaagent` (`HotSwap`) that wires
// `:simulator-core`, `:simulator-wearable`, `:simulator-mobile`, and `:simulator-wear` together
// beside Robolectric's `org.robolectric:simulator` in `lib-simulator/`.
import java.util.Properties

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
          "`:simulator-host` compiles against an Android SDK platform's android.jar, and none was " +
            "found under $platforms. Install a platform (sdkmanager \"platforms;android-36\").",
        )
    }

// The ELF loader's native side (`:simulator-aglose-apksim:stageElfLoader`), for ElfLibrariesTest;
// the test skips where it has none for the machine.
val elfLoader =
  configurations.create("elfLoader") {
    isCanBeResolved = true
    isCanBeConsumed = false
  }

dependencies {
  elfLoader(project(path = ":simulator-aglose-apksim", configuration = "elfLoader"))
  api(project(":simulator-plugin-api"))
  api(project(":simulator-core"))
  // The screen as H.264, for a viewer that streams it.
  implementation(project(":simulator-screen-video"))
  api(project(":simulator-aglose-apksim"))
  api(project(":simulator-wearable"))
  api(project(":simulator-mobile"))
  api(project(":simulator-wear"))
  api(project(":simulator-car"))

  // Built-in SimulatorPlugin modules discovered via ServiceLoader at run time — `:simulator-host`
  // has zero compile-time dependency on any of them.
  runtimeOnly(project(":simulator-gms-ads"))
  runtimeOnly(project(":simulator-gms-auth"))
  runtimeOnly(project(":simulator-gms-cast"))
  runtimeOnly(project(":simulator-gms-home"))
  runtimeOnly(project(":simulator-gms-location"))
  runtimeOnly(project(":simulator-gms-maps"))
  runtimeOnly(project(":simulator-gms-nearby"))
  runtimeOnly(project(":simulator-gms-pay"))
  runtimeOnly(project(":simulator-gms-scanner"))
  runtimeOnly(project(":simulator-gms-utilities"))
  runtimeOnly(project(":simulator-mlkit-genai"))
  runtimeOnly(project(":simulator-glasses"))
  runtimeOnly(project(":simulator-xr"))
  runtimeOnly(project(":simulator-play-billing"))
  runtimeOnly(project(":simulator-play-core"))
  runtimeOnly(project(":simulator-splash-screen"))
  runtimeOnly(project(":simulator-health-connect"))
  runtimeOnly(project(":simulator-firebase"))
  runtimeOnly(project(":simulator-wear-complications"))
  runtimeOnly(project(":simulator-wear-surfaces"))

  val robolectricSlices: List<Provider<MinimalExternalModuleDependency>> =
    listOf(
      libs.robolectricSimulator,
      libs.robolectric,
      libs.robolectricShadowsFramework,
      libs.robolectricShadowapi,
      libs.robolectricNativeruntime,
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

  testCompileOnly(files(androidJar))
  testImplementation(libs.junit)
  testImplementation(libs.robolectric) { isTransitive = false }
  testImplementation(libs.robolectricNativeruntime) { isTransitive = false }
  testImplementation(libs.robolectricPluginapi) { isTransitive = false }
  testImplementation(libs.robolectricUtils) { isTransitive = false }
  testImplementation(libs.robolectricSandbox) { isTransitive = false }
  testImplementation(libs.robolectricAnnotations) { isTransitive = false }
  testImplementation(libs.robolectricShadowapi) { isTransitive = false }
  // HeadlessUiTest rewrites Robolectric's own Simulator class.
  testImplementation(libs.robolectricSimulator) { isTransitive = false }
  testImplementation(libs.guava.android)
  testImplementation(libs.json.org)
  testImplementation(libs.dex2jar.tools)
}

// The simulator JVM also loads this jar as its `-javaagent`, so a reload can redefine the app's
// changed classes in place (`hotswap.HotSwap`) instead of restarting it.
tasks.named<Jar>("jar") {
  manifest {
    attributes(
      "Premain-Class" to "ee.schimke.composeai.simulator.hotswap.HotSwap",
      "Can-Redefine-Classes" to "true",
    )
  }
}

tasks.withType<Test>().configureEach {
  val loader: FileCollection = elfLoader
  inputs.files(loader).withPropertyName("elfLoader").withPathSensitivity(PathSensitivity.RELATIVE)
  // Resolved as the test starts, not as it is configured.
  jvmArgumentProviders.add(
    CommandLineArgumentProvider {
      loader.files.map { "-Dcomposeai.simulator.test.elfLoader=${it.absolutePath}" }
    },
  )
}
