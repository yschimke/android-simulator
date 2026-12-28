// `:simulator-core`'s Robolectric tests that are on TestBalloon
// (https://github.com/infix-de/testBalloon): app settings, storage and display cutouts. A module of
// its own because TestBalloon is a Kotlin compiler plugin and `:simulator-core` is Java only.
import java.util.Properties
import java.util.zip.ZipFile

plugins {
  id("composeai.base-conventions")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.testballoon)
}

kotlin { jvmToolchain(17) }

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
        } ?: error("No Android SDK platform's android.jar under $platforms.")
    }

/** The AARs this JVM module runs against: Robolectric's own, and TestBalloon's integration. */
val testAars =
  configurations.create("testAars") {
    isCanBeResolved = true
    isCanBeConsumed = false
  }

@CacheableTask
abstract class UnpackAarClasses : DefaultTask() {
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

val unpackTestAars =
  tasks.register<UnpackAarClasses>("unpackTestAars") {
    aars.from(testAars.elements.map { set -> set.filter { it.asFile.name.endsWith(".aar") } })
    jars.set(layout.buildDirectory.dir("test-aars"))
  }

dependencies {
  testAars(libs.robolectric)
  testAars(variantOf(libs.testballoon.robolectric) { artifactType("aar") }) {
    isTransitive = false
  }

  testImplementation(project(":simulator-core"))
  testImplementation(libs.robolectric)
  testImplementation(libs.testballoon.framework.core)
  testImplementation(
    files(unpackTestAars.flatMap { it.jars }.map { dir -> dir.asFileTree.files.sorted() })
      .builtBy(unpackTestAars),
  )
  // The integration's own dependency, which an AAR taken by its file leaves out.
  testRuntimeOnly(kotlin("reflect"))
  testImplementation(kotlin("test"))
  // AndroidTestEnvironment installs JUnit 4's AssumptionViolatedException handling.
  testRuntimeOnly(libs.junit)
  testImplementation(files(androidJar))
}

tasks.withType<Test>().configureEach {
  jvmArgs(
    "--add-opens=java.base/java.net=ALL-UNNAMED",
    "--add-opens=java.base/java.io=ALL-UNNAMED",
    "--add-opens=java.base/java.nio=ALL-UNNAMED",
  )
  systemProperty("robolectric.logging", "stderr")
  // DisplayCutoutsTests draws; TestBalloon's Robolectric settings have no graphics mode, so it is
  // every suite's here.
  systemProperty("robolectric.graphicsMode", "NATIVE")
}
