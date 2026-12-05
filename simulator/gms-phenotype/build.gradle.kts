// Opt-in Google Play services Phenotype flag override provider and Cronet Java-fallback shim.
// Neither plugin is enabled by default; enable via `--enable-plugin gms-phenotype` /
// `--enable-plugin cronet-fallback`.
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
          "`:simulator-gms-phenotype` compiles against an Android SDK platform's android.jar, " +
            "and none was found under $platforms.",
        )
    }

dependencies {
  api(project(":simulator-core"))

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

  testCompileOnly(files(androidJar))
  testImplementation(libs.junit)
  testImplementation(libs.json.org)
  testImplementation(libs.robolectric) { isTransitive = false }
  testImplementation(libs.robolectricShadowsFramework) { isTransitive = false }
  testImplementation(libs.robolectricShadowapi) { isTransitive = false }
  testImplementation(libs.robolectricAnnotations) { isTransitive = false }
  testImplementation(libs.robolectricSandbox) { isTransitive = false }
}

tasks.named<Test>("test") { classpath = classpath.plus(files(androidJar)) }
