// apksim's plugin API (`dev.apksim.plugin`), which the plugins beside this compile against: a few
// interfaces that apksim itself has at run time, so nothing here ships.
//
// The fork (yschimke/apksim) publishes no jar of it, so its sources come from the commit below,
// which
// is their checksum too. That apksim, or a newer one, is what the plugins need to run.
import java.util.Properties
import javax.inject.Inject
import org.gradle.process.ExecOperations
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

  @get:Inject abstract val exec: ExecOperations

  @TaskAction
  fun fetch() {
    val path = "runtime/src/main/java/dev/apksim/plugin"
    val into = output.dir("dev/apksim/plugin").get().asFile
    into.deleteRecursively()
    into.mkdirs()
    val from = checkout.orNull?.let(::File) ?: clone(path)
    for (type in types.get()) {
      File(from, "$path/$type.java").copyTo(File(into, "$type.java"))
    }
  }

  /**
   * Only [path] at [commit], by git: raw.githubusercontent.com answers CI's shared addresses with
   * 503 when it has had enough of them.
   */
  private fun clone(path: String): File {
    val repo = File(temporaryDir, "apksim")
    repo.deleteRecursively()
    repo.mkdirs()
    check(git(repo, "init", "--quiet")) { "git init failed" }
    val url = "https://github.com/yschimke/apksim.git"
    var attempt = 0
    while (
      !git(repo, "fetch", "--quiet", "--depth=1", "--filter=blob:none", url, commit.get()) ||
        !git(repo, "checkout", "--quiet", "FETCH_HEAD", "--", path)
    ) {
      check(++attempt < 4) {
        "Could not fetch ${commit.get()} from $url (git's messages are above)"
      }
      Thread.sleep(1_000L shl attempt)
    }
    return repo
  }

  private fun git(repo: File, vararg args: String): Boolean =
    exec
      .exec {
        commandLine("git", "-C", repo.path, *args)
        isIgnoreExitValue = true
      }
      .exitValue == 0
}

val fetchPluginApi =
  tasks.register<FetchPluginApiTask>("fetchPluginApi") {
    commit.set(libs.versions.apksimPluginApi)
    types.set(
      listOf(
        "ActivityResultHandler",
        "ActivityHandler",
        "ApksimPlugin",
        "BoundServiceHandler",
        "CommandHandler",
        "PluginContext",
        "PortablePlugin",
        "PortableRegistry",
        "TileRenderer",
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
