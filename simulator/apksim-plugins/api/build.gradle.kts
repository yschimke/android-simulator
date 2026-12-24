// apksim's plugin API (`dev.apksim.plugin`), which the plugins beside this compile against: a few
// interfaces that apksim itself has at run time, so nothing here ships.
//
// The fork (yschimke/apksim) publishes no jar of it, so its sources come from the commit below,
// which
// is their checksum too. That apksim, or a newer one, is what the plugins need to run.
import java.net.URI
import java.util.Properties
import org.gradle.work.DisableCachingByDefault

plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  `java-library`
}

@DisableCachingByDefault(because = "A few small files")
abstract class FetchPluginApiTask : DefaultTask() {
  /** Of github.com/yschimke/apksim. */
  @get:Input abstract val commit: Property<String>

  @get:Input abstract val types: ListProperty<String>

  /** A checkout of apksim to take them from instead (`-Pandroid-simulator.apksimSource`). */
  @get:Internal abstract val checkout: Property<String>

  @get:OutputDirectory abstract val output: DirectoryProperty

  init {
    // A checkout changes without the build knowing.
    outputs.upToDateWhen { !checkout.isPresent }
  }

  @TaskAction
  fun fetch() {
    val into = output.dir("dev/apksim/plugin").get().asFile
    into.deleteRecursively()
    into.mkdirs()
    val path = "runtime/src/main/java/dev/apksim/plugin"
    for (type in types.get()) {
      val source =
        checkout.orNull?.let { File(it, "$path/$type.java").readBytes() }
          ?: read(
            "https://raw.githubusercontent.com/yschimke/apksim/${commit.get()}/$path/$type.java",
          )
      File(into, "$type.java").writeBytes(source)
    }
  }

  private fun read(url: String): ByteArray {
    var last: java.io.IOException? = null
    repeat(4) { attempt ->
      try {
        val connection = URI(url).toURL().openConnection()
        connection.connectTimeout = 30_000
        connection.readTimeout = 60_000
        return connection.getInputStream().use { it.readBytes() }
      } catch (e: java.io.IOException) {
        last = e
        Thread.sleep(1_000L shl attempt)
      }
    }
    throw last!!
  }
}

val fetchPluginApi =
  tasks.register<FetchPluginApiTask>("fetchPluginApi") {
    commit.set(libs.versions.apksimPluginApi)
    types.set(
      listOf(
        "ActivityResultHandler",
        "AddedDisplay",
        "ApksimPlugin",
        "AppDisplay",
        "AppNatives",
        "BoundServiceHandler",
        "CommandHandler",
        "DisplaySpec",
        "PluginContext",
        "WindowScene",
      ),
    )
    checkout.set(providers.gradleProperty("android-simulator.apksimSource"))
    output.set(layout.buildDirectory.dir("plugin-api"))
  }

sourceSets.main { java.srcDir(fetchPluginApi) }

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
          "`:simulator-apksim-plugin-api` compiles against an Android SDK platform's android.jar, " +
            "and none was found under $platforms. Install a platform (sdkmanager " +
            "\"platforms;android-36\").",
        )
    }

// The plugins compile against Android through this.
dependencies { compileOnlyApi(files(androidJar)) }
