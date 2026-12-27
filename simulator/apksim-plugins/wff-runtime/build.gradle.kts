// The simulator's own renderer for faces in the Watch Face Format, as the runtime apksim's
// `watchface show` finds. README.md.
//
// `:simulator-wear`'s player as it is, behind androidx's watch face service. The AndroidX libraries
// are copies of the
// plugin's own, so nothing here depends on the app that runs.
import ee.schimke.composeai.buildlogic.UnpackRendererAarsTask
import javax.inject.Inject
import org.gradle.api.attributes.Usage
import org.gradle.api.attributes.java.TargetJvmEnvironment

plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  alias(libs.plugins.kotlin.jvm)
}

val bundled =
  configurations.create("bundled") {
    isCanBeResolved = true
    isCanBeConsumed = false
    attributes {
      attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
      attribute(
        TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE,
        objects.named(TargetJvmEnvironment.ANDROID),
      )
    }
  }

dependencies {
  "bundled"(libs.wear.watchface)
  "bundled"(libs.compose.remote.core)
  "bundled"(libs.compose.remote.player.core)
  "bundled"(libs.compose.remote.player.view)
}

val unpackAars =
  tasks.register<UnpackRendererAarsTask>("unpackAars") {
    aars.from(bundled.elements.map { set -> set.filter { it.asFile.name.endsWith(".aar") } })
    jars.set(layout.buildDirectory.dir("runtime/jars"))
    sources.set(layout.buildDirectory.dir("runtime/r-src"))
    // The texts that RuntimeResources has: any id will do.
    overrides.set(
      listOf(
          "a11y_no_data",
          "a11y_no_permission",
          "a11y_template_range",
          "time_difference_now",
          "time_difference_short_days_and_hours",
          "time_difference_short_hours_and_minutes",
        )
        .withIndex()
        .associate { (i, name) ->
          "androidx.wear.watchface.complications.data:string.$name" to "${0x7e7f0001 + i}"
        },
    )
  }

val aarClasses =
  files(unpackAars.flatMap { it.jars }.map { it.asFileTree.files.sorted() }).builtBy(unpackAars)
val plainJars =
  files(bundled.elements.map { set -> set.filter { it.asFile.name.endsWith(".jar") } })

sourceSets.main { java.srcDir(unpackAars.flatMap { it.sources }) }

dependencies {
  compileOnly(project(":simulator-apksim-plugin-api"))
  compileOnly(project(":simulator-wear")) { isTransitive = false }
  compileOnly(project(":simulator-core")) { isTransitive = false }
  compileOnly(aarClasses)
  compileOnly(plainJars)
}

/** The simulator's classes that draw, and what those use: not one that needs Robolectric. */
val simulatorClasses =
  configurations.create("simulatorClasses") {
    isCanBeResolved = true
    isCanBeConsumed = false
    isTransitive = false
  }

dependencies {
  "simulatorClasses"(project(":simulator-wear"))
  "simulatorClasses"(project(":simulator-core"))
}

interface Archives {
  @get:Inject val operations: ArchiveOperations
}

tasks.jar {
  val archives = objects.newInstance<Archives>().operations
  archiveFileName = "wff-runtime.jar"
  duplicatesStrategy = DuplicatesStrategy.EXCLUDE
  from(simulatorClasses.elements.map { jars -> jars.map { archives.zipTree(it) } }) {
    for (name in
      listOf(
        "AndroidValues",
        "AndroidWireIconDecoder",
        "ComplicationParcels",
        "DwfWatchFaceClient",
        "DeviceBus",
        "DeviceClock",
        "FaceErrors",
        "FormFactor",
        "Protocol",
        "RemoteComposeClasses",
        "RemoteCoreLimits",
        "SimulatorBitmapLoader",
        "SimulatorHooks",
        "SystemData",
        "WatchFaceClient",
        "WatchFaceDynamicColors",
        "WatchState",
      )) {
      include(
        "ee/schimke/composeai/simulator/$name.class",
        "ee/schimke/composeai/simulator/$name\$*.class",
      )
    }
  }
  val libraries = aarClasses + plainJars
  from(libraries.elements.map { jars -> jars.map { archives.zipTree(it) } }) {
    exclude(
      "META-INF/*.SF",
      "META-INF/*.RSA",
      "META-INF/*.DSA",
      "META-INF/MANIFEST.MF",
      "META-INF/maven/**",
      "**/module-info.class",
    )
  }
}
