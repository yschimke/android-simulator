// The simulator's own renderers for Wear tiles and widgets, for apksim's `tile` command. README.md.
//
// They are `:simulator-wear`'s classes as they are, with this module's host for them in apksim, and
// the AndroidX
// libraries they call by reflection: copies of the plugin's own, so a release app, whose own copies
// R8 renamed, is
// drawn too.
import ee.schimke.composeai.buildlogic.UnpackRendererAarsTask
import javax.inject.Inject
import org.gradle.api.attributes.Usage
import org.gradle.api.attributes.java.TargetJvmEnvironment

plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  `java-library`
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
  "bundled"(libs.wear.tiles)
  "bundled"(libs.wear.tiles.renderer)
  "bundled"(libs.wear.protolayout.renderer)
  "bundled"(libs.wear.protolayout.expression.pipeline)
  "bundled"(libs.glance.wear.core)
  "bundled"(libs.compose.remote.core)
  "bundled"(libs.compose.remote.player.core)
  "bundled"(libs.compose.remote.player.view)
}

val unpackAars =
  tasks.register<UnpackRendererAarsTask>("unpackAars") {
    aars.from(bundled.elements.map { set -> set.filter { it.asFile.name.endsWith(".aar") } })
    jars.set(layout.buildDirectory.dir("renderer/jars"))
    sources.set(layout.buildDirectory.dir("renderer/r-src"))
    // As `:simulator-wear` has them.
    overrides.set(
      mapOf(
        "androidx.wear.protolayout.renderer:style.ProtoLayoutBaseTheme" to
          "android.R.style.TextAppearance_Material",
        "androidx.wear.protolayout.renderer:styleable.ProtoLayoutFontSet" to
          "{ android.R.attr.fontFamily, android.R.attr.fontFamily, android.R.attr.fontFamily }",
      ),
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
  archiveFileName = "wear-renderers.jar"
  duplicatesStrategy = DuplicatesStrategy.EXCLUDE
  from(simulatorClasses.elements.map { jars -> jars.map { archives.zipTree(it) } }) {
    for (name in
      listOf(
        "RendererHost",
        "TileClient",
        "TileHost",
        "TileUpdates",
        "WidgetClient",
        "WidgetOperations",
        "RemoteCoreLimits",
        "SystemData",
        "RemoteComposeClasses",
        "SimulatorBitmapLoader",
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
