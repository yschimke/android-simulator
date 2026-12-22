// On-demand DEX-to-JVM bytecode translation and fast-launch optimizations adapted from
// aglose/apksim (Apache-2.0).
//
// Plain Java on the JDK + ASM + Robolectric sandbox slices alone (no Kotlin stdlib to collide with
// the simulated APK's own classes). Shipped inside `lib-simulator/` via `:simulator-host` ahead of
// Robolectric's jars so `InvokeDynamicSupport` can bind ConstantCallSites in single-app launches,
// and kept outside Robolectric's sandbox class loader for `dev.apksim.dex.*` and
// `ee.schimke.composeai.simulator.aglose.*`.
//
// The rest of `dev.apksim` is the Java side of apksim's ELF loader, whose native side is
// host-natives/elfloader (docs/design/SIMULATOR_NATIVE_LIBRARIES.md): it runs inside the sandbox.
import ee.schimke.composeai.buildlogic.ReleaseDownload
import java.io.ByteArrayOutputStream
import java.util.Properties
import javax.inject.Inject
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault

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
          "`:simulator-aglose-apksim` compiles against an Android SDK platform's android.jar, and " +
            "none was found under $platforms. Install a platform (sdkmanager " +
            "\"platforms;android-36\").",
        )
    }

dependencies {
  // The ELF loader's Java side: NativeBitmaps, NativeAssets, NativeLoopers.
  compileOnly(files(androidJar))
  compileOnly(libs.asm)
  compileOnly(libs.asm.commons)
  compileOnly(libs.robolectricSandbox) { isTransitive = false }
  compileOnly(libs.robolectricShadowapi) { isTransitive = false }
  compileOnly(libs.robolectricUtils) { isTransitive = false }

  testImplementation(libs.junit)
  testImplementation(libs.asm)
  testImplementation(libs.asm.commons)
  testImplementation(libs.robolectricShadowapi) { isTransitive = false }
}

// The ELF loader's native side (host-natives/elfloader), for macOS arm64 and Linux x86_64:
// `:simulator-cli` ships it as `lib-elfloader/`, and `:simulator-host` tests with it.
//
// It comes from the release the version catalog pins, for both hosts, so neither a compiler nor the
// other host is needed. Where host-natives/elfloader differs from that release's sources, it is
// compiled instead (build.sh), for the machine building it alone. `-Pandroid-simulator.elfLoader`
// is `auto` (that), `released` (a distribution to publish: fails where the pinned release is not of
// these sources), `build` (always compiled), or `none`. The default is `auto`, and `none` on
// Windows, which may have no bash to run tag.sh with.
val elfLoaderMode =
  providers
    .gradleProperty("android-simulator.elfLoader")
    .getOrElse(if (System.getProperty("os.name").startsWith("Windows")) "none" else "auto")

check(elfLoaderMode in setOf("auto", "released", "build", "none")) {
  "android-simulator.elfLoader is auto, released, build or none, not $elfLoaderMode"
}

@DisableCachingByDefault(because = "A small download, or a build for this machine alone")
abstract class StageElfLoaderTask
@Inject
constructor(
  private val exec: ExecOperations,
  private val files: FileSystemOperations,
  private val archives: ArchiveOperations,
) : DefaultTask() {
  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val source: DirectoryProperty

  @get:Input abstract val mode: Property<String>

  @get:Input abstract val release: Property<String>

  /** The SHA-256 of each platform's archive in [release]. */
  @get:Input abstract val sha256: MapProperty<String, String>

  /** The JDK whose JNI and JVMTI headers a build here compiles against. */
  @get:Internal abstract val jdk: Property<String>

  @get:OutputDirectory abstract val output: DirectoryProperty

  @TaskAction
  fun stage() {
    files.delete { delete(output) }
    output.get().asFile.mkdirs()
    if (mode.get() == "build") return compile()
    val sources = tag()
    if (sources == release.get()) return download()
    val message =
      "host-natives/elfloader is $sources, and the version catalog pins ${release.get()}"
    check(mode.get() == "auto") {
      "$message: bump `elfloader` and its hashes to the release elfloader.yml published"
    }
    logger.lifecycle("$message: compiling it for this machine alone")
    compile()
  }

  private fun tag(): String {
    val out = ByteArrayOutputStream()
    exec.exec {
      commandLine("bash", source.file("tag.sh").get().asFile.path)
      standardOutput = out
    }
    return out.toString().trim()
  }

  private fun download() {
    for ((platform, hash) in sha256.get()) {
      val archive = ReleaseDownload.fetch(release.get(), "elfloader-$platform.tar.gz", hash)
      val tar = File(temporaryDir, "$platform.tar.gz").apply { writeBytes(archive) }
      files.copy {
        from(archives.tarTree(archives.gzip(tar)))
        into(output.dir(platform))
      }
    }
  }

  private fun compile() {
    val (platform, compiler) =
      when (System.getProperty("os.name") to System.getProperty("os.arch")) {
        "Mac OS X" to "aarch64" -> "macos-arm64" to "clang"
        "Linux" to "amd64" -> "linux-x86_64" to "gcc"
        else -> null to ""
      }
    val found =
      platform != null &&
        System.getenv("PATH").orEmpty().split(File.pathSeparator).any {
          File(it, compiler).canExecute()
        }
    if (!found) {
      check(mode.get() == "auto") {
        "the ELF loader needs $compiler, on macOS arm64 or Linux x86_64"
      }
      logger.warn("no ELF loader: it needs a compiler, on macOS arm64 or Linux x86_64")
      return
    }
    exec.exec {
      environment("JAVA_HOME", jdk.get())
      commandLine(
        "bash",
        source.file("build.sh").get().asFile.path,
        output.dir(platform!!).get().asFile.path,
      )
    }
  }
}

val stageElfLoader =
  tasks.register<StageElfLoaderTask>("stageElfLoader") {
    source.set(isolated.rootProject.projectDirectory.dir("host-natives/elfloader"))
    mode.set(elfLoaderMode)
    release.set(libs.versions.elfloader)
    sha256.put("macos-arm64", libs.versions.elfloaderMacosArm64Sha256)
    sha256.put("linux-x86_64", libs.versions.elfloaderLinuxX64Sha256)
    jdk.set(
      javaToolchains.launcherFor(java.toolchain).map {
        it.metadata.installationPath.asFile.absolutePath
      },
    )
    output.set(layout.buildDirectory.dir("elfloader"))
  }

// `<platform>/libelfloader.{dylib,so}`; empty where there is no loader.
val elfLoader =
  configurations.create("elfLoader") {
    isCanBeConsumed = true
    isCanBeResolved = false
  }

if (elfLoaderMode != "none") artifacts.add(elfLoader.name, stageElfLoader)
