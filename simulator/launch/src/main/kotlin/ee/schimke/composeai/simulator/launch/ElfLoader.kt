package ee.schimke.composeai.simulator.launch

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * An APK's own native libraries, mapped and linked by apksim's ELF loader inside the simulator's
 * JVM (`docs/design/SIMULATOR_NATIVE_LIBRARIES.md`), for those no host build stands in for: its
 * `arm64-v8a` ones on a Mac with Apple silicon, where the host's linker can never take them, and
 * its `x86_64` ones on Linux, in place of the bionic route ([BionicLibraries]).
 *
 * [prepare] extracts the libraries, unmodified, into a directory cached by them and the loader. The
 * simulator gets that directory as [PROPERTY], which has `ElfLibraries` take over the app's
 * `System.loadLibrary` calls.
 */
public object ElfLoader {
  /**
   * `on` or `off`; or a directory of the loader (`host-natives/elfloader/build.sh <dir>`), used in
   * place of the distribution's. Unset, it is on.
   */
  public const val ENV: String = "ANDROID_SIMULATOR_ELF_LOADER"

  /** The distribution's loader, built by `:simulator-aglose-apksim:buildElfLoader`. */
  public const val SIDECAR: String = "lib-elfloader"

  /** `ElfLibraries.PROPERTY`. */
  public const val PROPERTY: String = "composeai.simulator.elf.dir"

  /** Bumped when [prepare] changes what it writes, so cached directories are rebuilt. */
  private const val STAMP = "elf-2"

  /** dev.apksim.ElfLoader's marker that a directory holds every library of the APK. */
  private const val EXTRACTED = ".extracted"

  /** Where each platform's APK libraries are, and what the loader is called there. */
  private enum class Platform(val token: String, val abi: String, val loader: String) {
    MAC("macos-arm64", "arm64-v8a", "libelfloader.dylib"),
    LINUX("linux-x86_64", "x86_64", "libelfloader.so"),
  }

  /**
   * A React Native APK's engine. On Linux all of such an APK's libraries run in the loader; on a
   * Mac it does without, unless the loader is asked for ([ENV]).
   */
  private val REACT_NATIVE = setOf("libreactnative.so", "libreactnativejni.so")

  /**
   * The start of the names of the platform's graphics, audio, media and camera functions, which the
   * loader itself has no implementation of ([PLATFORM_SERVED] on Linux): a library that imports one
   * is refused when the app loads it.
   */
  private val UNSERVED =
    Regex(
      "(gl|egl|vk)[A-Z].*|(AAudio|ANativeWindow|ASurface|AMedia|ACamera|AImage)[A-Z_].*|slCreateEngine",
    )

  /** Those of [UNSERVED] that the [PLATFORM] stand-ins have. */
  private val PLATFORM_SERVED =
    Regex("(gl|egl)[A-Z].*|(AAudio|ANativeWindow)[A-Z_].*|slCreateEngine")

  /**
   * The stand-ins of `host-natives/bionic` that serve the loader too: the platform's EGL, OpenGL
   * ES, windows, native main loop and audio, and `SoLoaderHost`'s own part. Its C library, logging
   * and bitmaps are the loader's instead.
   */
  private val PLATFORM =
    setOf(
      "libbionicloader.so",
      "libandroid.so",
      "libEGL.so",
      "libGLESv2.so",
      "libGLESv3.so",
      "libOpenSLES.so",
      "libaaudio.so",
      "libnativewindow.so",
    )

  /** JNA's native half. */
  private const val JNA_DISPATCH = "libjnidispatch.so"

  /** Where [prepare] puts them, in the readied directory. */
  private const val PLATFORM_DIR = "platform"

  /** The system properties a simulator takes for [dir], a directory [prepare] readied. */
  public fun properties(dir: File): Map<String, String> {
    val properties = mutableMapOf(PROPERTY to dir.absolutePath)
    val platform = File(dir, PLATFORM_DIR)
    if (platform.isDirectory) properties[BionicLibraries.PROPERTY] = platform.absolutePath
    if (
      File(dir, "runtime/${Platform.LINUX.loader}").isFile && File(dir, "lib/$JNA_DISPATCH").isFile
    ) {
      // The APK's JNA then loads its Android half with System.loadLibrary, as on a device, and that
      // one's dlopen is the loader's.
      properties["jna.nosys"] = "false"
      properties[BionicLibraries.JNA_LIBRARY_PATH] = File(dir, "lib").absolutePath
    }
    return properties
  }

  /**
   * Whether the JNA of [apk] runs in the loader, on Linux: the APK's own build of it, which opens
   * the APK's libraries there. A host build would ask the host's linker for them instead, so then
   * neither JNA nor a library opened through it (a UniFFI binding's) takes one.
   */
  public fun runsJna(
    apk: File,
    env: (String) -> String? = System::getenv,
    bundled: () -> File?,
    platform: String? = HostNatives.currentPlatformToken(),
  ): Boolean =
    platform == Platform.LINUX.token &&
      JNA_DISPATCH in libraries(apk, Platform.LINUX) &&
      loaderFor(apk, env, bundled, log = {}, platform) != null

  /**
   * The loader to run [apk]'s libraries with, a file, or null when this launch does without: it is
   * off, the host has none, [BionicLibraries.ENV] names stand-ins (which are for every library), or
   * the APK is React Native's and the host a Mac. Says why ([log]) only to one who asked.
   */
  public fun loaderFor(
    apk: File,
    env: (String) -> String? = System::getenv,
    /** The distribution's [SIDECAR] directory, when it has one. */
    bundled: () -> File?,
    log: (String) -> Unit = { System.err.println(it) },
    platform: String? = HostNatives.currentPlatformToken(),
  ): File? {
    val setting = env(ENV)?.trim().orEmpty()
    val asked = setting.isNotEmpty()
    if (setting.lowercase() in setOf("off", "0", "false")) return null
    val host = Platform.entries.firstOrNull { it.token == platform }
    if (host == null) {
      if (asked) log("elf loader: $ENV is set, but there is none for this host ($platform)")
      return null
    }
    val standIns = env(BionicLibraries.ENV)?.trim().orEmpty().lowercase()
    if (!asked && host == Platform.LINUX && standIns !in setOf("", "off", "0", "false")) return null
    val own = !asked || setting.lowercase() in setOf("on", "1", "true")
    val dir = if (own) bundled() else File(setting)
    // A build of the distribution's names the platform; build.sh's own output does not.
    val loader =
      listOfNotNull(
          dir?.let { File(it, "${host.token}/${host.loader}") },
          dir?.let { File(it, host.loader) },
        )
        .firstOrNull(File::isFile)
    if (loader == null) {
      if (asked) {
        log(
          "elf loader: $ENV is set, but " +
            (dir?.let { "$it has no ${host.loader}" } ?: "this distribution has no $SIDECAR/") +
            " (host-natives/elfloader/build.sh builds it)",
        )
      }
      return null
    }
    if (!asked && host == Platform.MAC && isReactNative(apk, host)) return null
    return loader
  }

  /**
   * [loaderFor], for a React Native APK alone: its libraries then all run in the loader, with no
   * host builds beside them, as they call each other's C++.
   */
  public fun reactNativeLoaderFor(
    apk: File,
    env: (String) -> String? = System::getenv,
    bundled: () -> File?,
    log: (String) -> Unit = { System.err.println(it) },
    platform: String? = HostNatives.currentPlatformToken(),
  ): File? {
    val host = Platform.entries.firstOrNull { it.token == platform } ?: return null
    return if (isReactNative(apk, host)) loaderFor(apk, env, bundled, log, platform) else null
  }

  private fun isReactNative(apk: File, host: Platform) =
    libraries(apk, host).any { it in REACT_NATIVE }

  /**
   * The readied directory for [apk], or null when it has no libraries for this host besides
   * [skip]'s (logged when it has some for another): `lib/`, every library of the APK's but
   * [exclude]'s, and `runtime/`, a copy of [loader], so that a jail that has the cache has both.
   *
   * Those a host build stands in for ([skip]) are there too: the app's own load of one takes the
   * host build, but another of the APK's libraries that links it needs the APK's.
   */
  public fun prepare(
    apk: File,
    loader: File,
    cacheRoot: File,
    log: (String) -> Unit = { System.err.println(it) },
    platform: String? = HostNatives.currentPlatformToken(),
    /** File names (`libgdx.so`) a host build stands in for. */
    skip: Set<String> = emptySet(),
    /** File names left out altogether: Flutter's Android engine. */
    exclude: Set<String> = emptySet(),
    /** The distribution's [BionicLibraries.SIDECAR] directory, when it has one: [PLATFORM]. */
    standIns: File? = null,
  ): File? {
    val host = Platform.entries.firstOrNull { it.token == platform } ?: return null
    ZipFile(apk).use { zip ->
      val prefix = "lib/${host.abi}/"
      val libraries = entries(zip, prefix).filter { it.name.removePrefix(prefix) !in exclude }
      if (libraries.all { it.name.removePrefix(prefix) in skip }) {
        val others = entries(zip, "lib/").map { it.name.split('/')[1] }.distinct()
        if (libraries.isEmpty() && others.isNotEmpty()) {
          log(
            "elf loader: ${apk.name} has no ${host.abi} libraries, which this host needs, only " +
              others.sorted().joinToString(", "),
          )
        }
        return null
      }
      val platformLibraries =
        if (host != Platform.LINUX) emptyList()
        else
          PLATFORM.mapNotNull { File(standIns ?: return@mapNotNull null, it) }.filter { it.isFile }
      val key =
        MessageDigest.getInstance("SHA-256").run {
          update(STAMP.toByteArray())
          for (lib in libraries) update("${lib.name}:${lib.crc}:${lib.size}\n".toByteArray())
          update(loader.readBytes())
          for (library in platformLibraries) update(library.readBytes())
          digest().joinToString("") { "%02x".format(it) }.take(32)
        }
      val dir = File(cacheRoot, "elf/$key")
      if (File(dir, "lib/$EXTRACTED").isFile) return dir
      val work = File(cacheRoot, "elf/.tmp-${UUID.randomUUID()}")
      try {
        val lib = File(work, "lib").apply { mkdirs() }
        for (entry in libraries) {
          zip.getInputStream(entry).use { input ->
            File(lib, entry.name.removePrefix(prefix)).outputStream().use { input.copyTo(it) }
          }
        }
        loader.copyTo(File(work, "runtime/${host.loader}"))
        for (library in platformLibraries) {
          library.copyTo(File(work, "$PLATFORM_DIR/${library.name}"))
        }
        File(lib, EXTRACTED).writeText("")
        try {
          Files.move(work.toPath(), dir.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: java.nio.file.FileSystemException) {
          // Another launch readied it first.
          if (!File(dir, "lib/$EXTRACTED").isFile) throw e
        }
        return dir
      } finally {
        work.deleteRecursively()
      }
    }
  }

  /**
   * The file names of the libraries in [dir], which [prepare] readied, that the loader should run:
   * all but those that need graphics, audio, media or a camera, themselves or through another. An
   * estimate, for a report made before the launch; the loader itself decides as the app loads one.
   */
  public fun served(dir: File): Set<String> {
    val libraries =
      File(dir, "lib")
        .listFiles { f -> f.name.endsWith(".so") }
        .orEmpty()
        .associate { it.name to runCatching { Needs.of(it.readBytes()) }.getOrNull() }
    val platform = File(dir, PLATFORM_DIR).isDirectory
    fun unserved(name: String) =
      UNSERVED.matches(name) && !(platform && PLATFORM_SERVED.matches(name))
    fun runs(name: String, asking: Set<String>): Boolean {
      if (name !in libraries || name in asking) return true // the platform's, or a circle's start
      val needs = libraries[name] ?: return false
      return needs.imports.none(::unserved) && needs.libraries.all { runs(it, asking + name) }
    }
    return libraries.keys.filterTo(sortedSetOf()) { runs(it, emptySet()) }
  }

  private fun libraries(apk: File, host: Platform): List<String> = runCatching {
    val prefix = "lib/${host.abi}/"
    ZipFile(apk).use { zip -> entries(zip, prefix).map { it.name.removePrefix(prefix) } }
  }
    .getOrDefault(emptyList())

  /** [zip]'s libraries under [prefix]; directly in it, when that names an ABI. */
  private fun entries(zip: ZipFile, prefix: String): List<ZipEntry> =
    zip
      .entries()
      .asSequence()
      .filter { !it.isDirectory && it.name.startsWith(prefix) && it.name.endsWith(".so") }
      .filter { it.name.count { c -> c == '/' } == 2 }
      .sortedBy { it.name }
      .toList()

  /** What a library links and imports. */
  private class Needs(val libraries: List<String>, val imports: List<String>) {
    companion object {
      private const val SHT_DYNAMIC = 6
      private const val SHT_DYNSYM = 11
      private const val DT_NEEDED = 1L

      /** From the section headers, which an APK's libraries keep: a linker's strip leaves them. */
      fun of(data: ByteArray): Needs {
        val elf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        require(elf.getInt(0) == 0x464c457f) { "not an ELF file" }
        val headers = elf.getLong(0x28).toInt()
        val size = elf.getShort(0x3A).toInt() and 0xffff
        val sections = (0 until (elf.getShort(0x3C).toInt() and 0xffff)).map { headers + it * size }
        fun offset(section: Int) = elf.getLong(section + 24).toInt()
        fun string(section: Int, at: Int): String {
          val start = offset(sections[elf.getInt(section + 40)]) + at
          var end = start
          while (data[end].toInt() != 0) end++
          return String(data, start, end - start, Charsets.UTF_8)
        }
        fun entriesOf(type: Int, each: Int): List<Pair<Int, Int>> =
          sections
            .filter { elf.getInt(it + 4) == type }
            .flatMap { s ->
              (0 until (elf.getLong(s + 32) / each).toInt()).map { s to offset(s) + it * each }
            }
        return Needs(
          entriesOf(SHT_DYNAMIC, 16)
            .filter { (_, at) -> elf.getLong(at) == DT_NEEDED }
            .map { (s, at) -> string(s, elf.getLong(at + 8).toInt()) },
          entriesOf(SHT_DYNSYM, 24)
            .filter { (_, at) -> elf.getInt(at) != 0 && elf.getShort(at + 6).toInt() == 0 }
            .map { (s, at) -> string(s, elf.getInt(at)) },
        )
      }
    }
  }
}
