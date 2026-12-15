// The Wearable Data Layer of an experimental apksim device (`--backend <device>=apksim
// --experimental`, docs/SIMULATOR.md): a dex jar the Android CLI's `android apksim` (droidsim) runs
// as its launcher's `main_class` and puts ahead of the app's classes, so the app's Wearable API is
// the simulator's own Data Layer, paired through the launch's `DataLayerHub` with Robolectric
// devices.
//
// It is the Robolectric simulator's own `DataLayer` and its helpers, compiled from
// `:simulator-wearable` and `:simulator-core`'s sources (`sharedSources`), with apksim stand-ins
// (src/main/java) for the few classes that need Robolectric or a JDK API ART lacks. It relies on
// undocumented apksim internals and may break on any `android update`.
import java.util.Properties
import java.util.zip.ZipFile
import javax.inject.Inject

plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  `java-library`
}

val sdkDir: Provider<File> =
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
    .map(::File)

/** The newest `[sub]/<version>/[file]` under the SDK, by its version's leading number. */
fun newestInSdk(sub: String, file: String, prefix: String = ""): Provider<File> =
  sdkDir.map { sdk ->
    File(sdk, sub)
      .listFiles { f -> f.isDirectory && f.name.startsWith(prefix) }
      .orEmpty()
      .map { File(it, file) }
      .filter { it.isFile }
      .maxByOrNull {
        it.parentFile.name.removePrefix(prefix).substringBefore('.').toIntOrNull() ?: 0
      }
      ?: error(
        "`:simulator-apksim-peer` needs the Android SDK's $sub/*/$file, and none was found under " +
          "$sdk.",
      )
  }

val sdkAndroidJar: Provider<File> = newestInSdk("platforms", "android.jar", prefix = "android-")
val sdkD8: Provider<File> = newestInSdk("build-tools", "d8")

// Play services' own classes, compile-only: at run time the app's copies are the ones loaded.
val gmsAars =
  configurations.create("gmsAars") {
    isCanBeResolved = true
    isCanBeConsumed = false
    isTransitive = false
  }

dependencies {
  for (aar in
    listOf(
      libs.play.services.wearable,
      libs.play.services.base,
      libs.play.services.basement,
      libs.play.services.tasks,
    )) {
    addProvider<MinimalExternalModuleDependency, ExternalModuleDependency>("gmsAars", aar) {
      artifact { type = "aar" }
    }
  }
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

val unpackGms =
  tasks.register<UnpackAarClasses>("unpackGms") {
    aars.from(gmsAars)
    jars.set(layout.buildDirectory.dir("gms-jars"))
  }
val gmsJars = files(unpackGms.flatMap { it.jars }.map { it.asFileTree.files.sorted() })

/**
 * The shared Data Layer, as the Robolectric simulator runs it. Every file here is compiled
 * unchanged; a class that needs Robolectric or a JDK-only API has an apksim stand-in in
 * src/main/java instead (`DataLayerLink`, `NetworkSim`, `Navigator`, `WearCompanion`,
 * `PhoneCompanion`, `ParcelItems`, `BinderParcels`, `InstrumentationRun`, `SystemImageProfile`,
 * `org.robolectric.RuntimeEnvironment`).
 */
val sharedSources =
  tasks.register<Sync>("sharedSources") {
    val pkg = "ee/schimke/composeai/simulator"
    from(rootProject.file("simulator/wearable/src/main/java")) {
      include(
        listOf(
            "DataLayer",
            "DataLayerClients",
            "DataLayerChannels",
            "DataLayerAgent",
            "ChannelPipes",
            "DataMapJson",
            "DataMapTypes",
            "PeerPresence",
            "DeferredTasks",
            "RemoteIntents",
            "WearCompanionApp",
            "PlayServices",
          )
          .map { "$pkg/$it.java" },
      )
    }
    from(rootProject.file("simulator/core/src/main/java")) {
      include(
        listOf(
            "DataLayerFrames",
            "BusError",
            "AndroidValues",
            "Protocol",
            "CompanionDevices",
            "Intents",
            "Parcels",
            "AgentAssets",
            "AdvertisingData",
            "stdio/ProcessStreams",
          )
          .map { "$pkg/$it.java" },
      )
    }
    into(layout.buildDirectory.dir("shared-src"))
  }

sourceSets.main { java.srcDir(sharedSources) }

dependencies {
  compileOnly(files(sdkAndroidJar))
  compileOnly(gmsJars.builtBy(unpackGms))
}

tasks.withType<JavaCompile>().configureEach { options.compilerArgs.add("-proc:none") }

tasks.jar {
  // Declared in our Wearable's source only so it compiles: the app's own resolves at run time.
  exclude("com/google/android/gms/wearable/Wearable\$WearableOptions.class")
}

/** [input], dexed by the SDK's [d8] into [output]: what `android apksim` loads. */
@CacheableTask
abstract class D8Jar : DefaultTask() {
  @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val input: RegularFileProperty
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.NAME_ONLY)
  abstract val classpath: ConfigurableFileCollection
  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val androidJar: RegularFileProperty
  @get:Internal abstract val d8: RegularFileProperty
  @get:OutputFile abstract val output: RegularFileProperty
  @get:Inject abstract val exec: ExecOperations

  @TaskAction
  fun dex() {
    val out = output.get().asFile.apply { delete() }
    out.parentFile.mkdirs()
    exec.exec {
      executable = d8.get().asFile.absolutePath
      args("--min-api", "26", "--lib", androidJar.get().asFile.absolutePath)
      classpath.files.sorted().forEach { args("--classpath", it.absolutePath) }
      args("--output", out.absolutePath, input.get().asFile.absolutePath)
    }
  }
}

val dexJar =
  tasks.register<D8Jar>("dexJar") {
    input.set(tasks.jar.flatMap { it.archiveFile })
    classpath.from(gmsJars)
    dependsOn(unpackGms)
    androidJar.fileProvider(sdkAndroidJar)
    d8.fileProvider(sdkD8)
    output.set(layout.buildDirectory.file("apksim/apksim-peer.jar"))
  }

// What `:simulator-cli` stages as `lib-apksim/`.
configurations.create("apksimPeerDex") {
  isCanBeConsumed = true
  isCanBeResolved = false
  outgoing.artifact(dexJar.flatMap { it.output })
}
