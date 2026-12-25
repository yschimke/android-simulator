// AI glasses: Glasses Core's Projected services (`IProjectedService`, engagement mode) for Jetpack
// XR,
// and the Glasses control panel that drives the glasses' touchpad, D-pad, camera button and state.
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
          "`:simulator-glasses` compiles against an Android SDK platform's android.jar, and " +
            "none was found under $platforms.",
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
}

// Glasses Core's binders over their AIDL wire, in Robolectric (Parcel and Binder are Android's).
@CacheableTask
abstract class UnpackGlassesTestAars : DefaultTask() {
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
        implementation(project(":simulator-core"))
        implementation(libs.robolectric)
        implementation(files(androidJar))
      }
      targets.all { testTask.configure { systemProperty("robolectric.logging", "stderr") } }
    }
  }
}

val robolectricTestAars =
  configurations.create("robolectricTestAars") {
    isCanBeResolved = true
    isCanBeConsumed = false
  }

dependencies { "robolectricTestAars"(libs.robolectric) }

val unpackRobolectricTestJars =
  tasks.register<UnpackGlassesTestAars>("unpackRobolectricTestJars") {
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

tasks.named("test") { dependsOn(testing.suites.named("robolectricTest")) }
