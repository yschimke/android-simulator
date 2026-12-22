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

// The ELF loader's native side, for the machine building it (host-natives/elfloader/build.sh): on a
// Mac with Apple silicon (Xcode's command line tools, macOS 14.4's SDK or later) or Linux x86_64
// with gcc, and by default wherever that is so. `-Pandroid-simulator.elfLoader=true|false` says so
// either way. `:simulator-cli` ships it as `lib-elfloader/`, and `:simulator-host` tests with it.
val elfLoaderPlatform: String? =
  when (System.getProperty("os.name") to System.getProperty("os.arch")) {
    "Mac OS X" to "aarch64" -> "macos-arm64"
    "Linux" to "amd64" -> "linux-x86_64"
    else -> null
  }
val elfLoaderCompiler = if (elfLoaderPlatform == "macos-arm64") "clang" else "gcc"
val includeElfLoader =
  providers
    .gradleProperty("android-simulator.elfLoader")
    .map { it.toBoolean() }
    .getOrElse(
      elfLoaderPlatform != null &&
        (System.getenv("PATH") ?: "").split(File.pathSeparator).any {
          File(it, elfLoaderCompiler).canExecute()
        },
    )

val buildElfLoader =
  tasks.register<Exec>("buildElfLoader") {
    val source = isolated.rootProject.projectDirectory.dir("host-natives/elfloader")
    val out = layout.buildDirectory.dir("elfloader")
    // The JDK whose JNI and JVMTI headers it compiles against.
    val jdk =
      javaToolchains.launcherFor(java.toolchain).map {
        it.metadata.installationPath.asFile.absolutePath
      }
    val platform = elfLoaderPlatform ?: "unsupported"
    inputs.dir(source).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.property("platform", platform)
    outputs.dir(out)
    doFirst {
      out.get().asFile.deleteRecursively()
      environment("JAVA_HOME", jdk.get())
    }
    commandLine(
      "bash",
      source.file("build.sh").asFile.absolutePath,
      out.get().dir(platform).asFile.absolutePath,
    )
  }

// `<platform>/libelfloader.{dylib,so}`; empty where the loader is not built.
val elfLoader =
  configurations.create("elfLoader") {
    isCanBeConsumed = true
    isCanBeResolved = false
  }

if (includeElfLoader) {
  artifacts.add(elfLoader.name, layout.buildDirectory.dir("elfloader")) { builtBy(buildElfLoader) }
}
