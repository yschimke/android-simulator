import java.util.zip.ZipFile

// The desktop's 3D device view renderer: Filament, through the host build of filament-jni
// (host-natives/filament). Not on the CLI's classpath: the CLI loads this jar, Filament's Java
// classes and the Android stand-ins filament-jni's JNI_OnLoad looks up (src/main/java/android) in a
// class loader of their own, from the distribution's `lib-filament/` (FilamentDeviceView), so no
// android.* class ever reaches the CLI's own loader. The body itself, its camera and the renderer
// contract are `:simulator-device-body`'s, which the CLI's loader provides.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  alias(libs.plugins.kotlin.jvm)
}

// The Filament release host-natives/filament builds filament-jni from: its Java classes have to
// match that library's native methods exactly, and the materials (materials/compile.sh) its engine.
val filamentVersion =
  rootProject
    .file("host-natives/filament/recipe.properties")
    .readLines()
    .first { it.startsWith("version=") }
    .removePrefix("version=")

val filamentAar =
  configurations.create("filamentAar") {
    isTransitive = false
    dependencies.add(
      project.dependencies.create(
        "com.google.android.filament:filament-android:$filamentVersion@aar",
      ),
    )
  }

/** Filament's `classes.jar` out of its AAR, since a plain JVM build cannot consume an AAR. */
val extractFilamentClasses =
  tasks.register("extractFilamentClasses") {
    val out = layout.buildDirectory.dir("aar-classes/filament")
    val aars: FileCollection = filamentAar
    inputs.files(aars)
    outputs.dir(out)
    doLast {
      val dir = out.get().asFile.apply { deleteRecursively() }.apply { mkdirs() }
      aars.files.forEach { aarFile ->
        ZipFile(aarFile).use { zip ->
          zip.getInputStream(zip.getEntry("classes.jar")).use { input ->
            dir.resolve(aarFile.nameWithoutExtension + ".jar").outputStream().use(input::copyTo)
          }
        }
      }
    }
  }

val filamentClasses = files(extractFilamentClasses).asFileTree.matching { include("*.jar") }

dependencies {
  compileOnly(project(":simulator-device-body"))
  compileOnly(filamentClasses)
  // Into `lib-filament/` beside this jar (the CLI's `filamentSidecar`).
  runtimeOnly(filamentClasses)
}

// The Filament version, for the CLI to fetch the matching filament-jni (FilamentDeviceView).
val filamentProperties =
  tasks.register("filamentProperties") {
    val out = layout.buildDirectory.dir("generated/filament-properties")
    val version = filamentVersion
    inputs.property("version", version)
    outputs.dir(out)
    doLast {
      out.get().asFile.resolve("ee/schimke/composeai/simulator/filament").apply {
        mkdirs()
        resolve("filament.properties").writeText("version=$version\n")
      }
    }
  }

sourceSets.main { resources.srcDir(filamentProperties) }

tasks.named<Jar>("jar") {
  from(rootProject.file("host-natives/filament/NOTICE")) { into("META-INF/filament") }
}

dependencies {
  testImplementation(project(":simulator-device-body"))
  testImplementation(filamentClasses)
}

// Renders every body in the table to build/device-bodies (RenderBodies), for checking by eye:
// `./gradlew :simulator-device-filament:renderBodies -PfilamentJniDir=<dir with libfilament-jni>`,
// the host build from host-natives/filament (its release, or `host-natives/build.sh filament`).
// -PbodyFilter=<text> renders only the bodies whose names contain it.
// The test sources hold `renderBodies`'s program, not tests: rendering needs filament-jni and EGL.
tasks.named<Test>("test") { failOnNoDiscoveredTests = false }

tasks.register<JavaExec>("renderBodies") {
  group = "verification"
  description = "Renders the device bodies with Filament into build/device-bodies"
  classpath = sourceSets.test.get().runtimeClasspath
  mainClass.set("ee.schimke.composeai.simulator.filament.RenderBodiesKt")
  val out = layout.buildDirectory.dir("device-bodies")
  val jniDir = providers.gradleProperty("filamentJniDir")
  val filter = providers.gradleProperty("bodyFilter")
  javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
  doFirst {
    val dir = jniDir.orNull ?: error("pass -PfilamentJniDir=<directory holding libfilament-jni>")
    systemProperty("java.library.path", dir)
    args(listOfNotNull(out.get().asFile.path, filter.orNull))
  }
}
