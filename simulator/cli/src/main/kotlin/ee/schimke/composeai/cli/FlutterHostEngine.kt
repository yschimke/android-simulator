package ee.schimke.composeai.cli

import ee.schimke.composeai.simulator.launch.FlutterEngines
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.zip.ZipFile

/**
 * A Flutter APK's engine on the host (`docs/design/SIMULATOR_FLUTTER.md`), on Linux x86_64. The
 * APK's `libflutter.so` is Android's engine; the simulator loads the distribution's shim of that
 * name instead ([SIDECAR], `host-natives/flutter/build.sh`), which registers `FlutterJNI`'s natives
 * and runs the app on Flutter's own Linux embedder engine. [prepare] provides that engine for the
 * APK's exact engine revision, in a directory the shim is told of by [PROPERTY]:
 * - `libflutter_engine.so`, from Flutter's storage (`linux-x64-embedder.zip`, as the Flutter tool
 *   downloads its own artifacts), cached by revision;
 * - `icudtl.dat`, ICU's data, copied out of the APK's `libflutter.so`, which links it in.
 *
 * Only debug (JIT) APKs run: Flutter publishes the embedder engine in debug mode alone, and a
 * release APK's AOT snapshot needs a release engine of the same build.
 */
object FlutterHostEngine {
  /** `off`; or a directory holding `libflutter_engine.so` and `icudtl.dat` to use for any APK. */
  const val ENV = "ANDROID_SIMULATOR_FLUTTER"

  /** The distribution's shim, built by `:simulator-cli:stageFlutter`. */
  const val SIDECAR = FlutterEngines.SHIM_SIDECAR

  /** The engine directory, which the shim reads. */
  const val PROPERTY = FlutterEngines.PROPERTY

  /** Where Flutter's artifacts are, as the Flutter tool reads it (a mirror, for China). */
  const val STORAGE_ENV = "FLUTTER_STORAGE_BASE_URL"

  /** A debug build's Dart program, as a kernel the JIT runs; release builds carry `libapp.so`. */
  const val KERNEL = FlutterEngines.KERNEL
  private const val STORAGE = "https://storage.googleapis.com"

  const val LIBRARY = FlutterEngines.LIBRARY
  private const val ENGINE = FlutterEngines.ENGINE
  private const val ICU = FlutterEngines.ICU

  /** The shim and the engine directory a launch puts on its path and in [PROPERTY]. */
  data class Host(val shimDir: File, val engineDir: File)

  /** The APK's `libflutter.so` entry, x86_64's first: any ABI's names the same revision. */
  internal fun engineEntry(zip: ZipFile): java.util.zip.ZipEntry? = FlutterEngines.engineEntry(zip)

  /** Whether [apk] is a Flutter app: it carries the Android engine. */
  fun isFlutter(apk: File): Boolean = runCatching {
    ZipFile(apk).use { engineEntry(it) != null }
  }
    .getOrDefault(false)

  /**
   * The engine revisions [library] (an Android `libflutter.so`) may be built from: each whole
   * 40-character lowercase hex string in it, in order. The engine embeds its own revision so; the
   * others (Dart's, Skia's) name nothing in Flutter's storage and are skipped there.
   */
  fun revisions(library: ByteArray): List<String> = FlutterEngines.revisions(library)

  /**
   * ICU's data from an Android `libflutter.so` (ELF64, little-endian): the bytes its dynamic
   * symbols `_binary_icudtl_dat_start` and `_binary_icudtl_dat_size` name. Null when it has none.
   */
  fun icuData(library: ByteArray): ByteArray? {
    val buf = ByteBuffer.wrap(library).order(ByteOrder.LITTLE_ENDIAN)
    if (library.size < 64 || buf.getInt(0) != 0x464C457F || library[4].toInt() != 2) return null
    val shoff = buf.getLong(0x28).toInt()
    val shentsize = buf.getShort(0x3A).toInt() and 0xFFFF
    val shnum = buf.getShort(0x3C).toInt() and 0xFFFF
    data class Section(
      val type: Int,
      val addr: Long,
      val offset: Long,
      val size: Long,
      val link: Int,
    )
    val sections =
      (0 until shnum).map {
        val at = shoff + it * shentsize
        Section(
          buf.getInt(at + 4),
          buf.getLong(at + 16),
          buf.getLong(at + 24),
          buf.getLong(at + 32),
          buf.getInt(at + 40),
        )
      }
    var start: Long? = null
    var size: Long? = null
    for (section in sections.filter { it.type == SHT_DYNSYM }) {
      val strings = sections.getOrNull(section.link) ?: continue
      var at = section.offset
      while (at + 24 <= section.offset + section.size) {
        val name = cString(library, (strings.offset + buf.getInt(at.toInt())).toInt())
        val value = buf.getLong(at.toInt() + 8)
        if (name == "_binary_icudtl_dat_start") start = value
        if (name == "_binary_icudtl_dat_size") size = value
        at += 24
      }
    }
    if (start == null || size == null || size <= 0) return null
    val holder =
      sections.firstOrNull { it.type != SHT_NOBITS && start in it.addr until it.addr + it.size }
        ?: return null
    val offset = (start - holder.addr + holder.offset).toInt()
    if (offset + size > library.size) return null
    return library.copyOfRange(offset, offset + size.toInt())
  }

  private fun cString(data: ByteArray, at: Int): String {
    var end = at
    while (end < data.size && data[end].toInt() != 0) end++
    return String(data, at, end - at, Charsets.US_ASCII)
  }

  /**
   * The shim and engine for [apk], or null (logged) when it is no Flutter app or cannot take the
   * route: [ENV] is `off`, the host is not Linux x86_64, the distribution has no shim, or no engine
   * for the APK's revision could be had (offline and not cached, or none published).
   */
  fun prepare(
    apk: File,
    cacheRoot: File,
    fetcher: HostNativesProvision.Fetcher,
    noNetwork: Boolean,
    log: (String) -> Unit = { System.err.println(it) },
    env: (String) -> String? = System::getenv,
    bundled: () -> File? = {
      ee.schimke.composeai.cli.simulator.SimulatorRuntimeSupport.locateSidecarDir(SIDECAR)
    },
    platform: String? = HostNativesProvision.currentPlatformToken(),
  ): Host? {
    var debug = false
    val library =
      runCatching {
        ZipFile(apk).use { zip ->
          debug = zip.getEntry(KERNEL) != null
          engineEntry(zip)?.let { e -> zip.getInputStream(e).use { it.readBytes() } }
        }
      }
        .getOrNull() ?: return null
    val setting = env(ENV)?.trim().orEmpty()
    if (setting.lowercase() in setOf("off", "0", "false")) return null
    if (!debug) {
      log(
        "flutter: this is a release or profile build (its Dart is AOT, in libapp.so); " +
          "the host Flutter engine runs debug builds only",
      )
      return null
    }
    if (platform != "linux-x86_64") {
      log(
        "flutter: the host Flutter engine runs on Linux x86_64 only ($platform); " +
          "this Flutter app cannot load its engine",
      )
      return null
    }
    val shimDir = bundled()?.takeIf { File(it, LIBRARY).isFile }
    if (setting.isNotEmpty()) {
      val dir = File(setting)
      val shim = shimDir ?: dir.takeIf { File(it, LIBRARY).isFile }
      if (shim == null || !File(dir, ENGINE).isFile) {
        log("flutter: $ENV=$dir needs $ENGINE there, and a $LIBRARY shim (lib-flutter/ or there)")
        return null
      }
      return Host(shim, dir)
    }
    if (shimDir == null) {
      log("flutter: this distribution has no host Flutter shim ($SIDECAR/$LIBRARY)")
      return null
    }
    val storage = storage(env)
    val candidates = revisions(library)
    // A directory filled ahead of time (`host-natives --dir`), then the cache.
    val provisioned = HostNativesProvision.provisionedDir(env)
    listOfNotNull(provisioned, cacheRoot)
      .firstNotNullOfOrNull { FlutterEngines.completed(it, candidates) }
      ?.let {
        return Host(shimDir, it)
      }
    if (noNetwork) {
      log("flutter: offline, and no host Flutter engine is cached for this APK's engine revision")
      return null
    }
    val dir =
      provision(candidates, cacheRoot, fetcher, storage, log) { icuData(library) } ?: return null
    return Host(shimDir, dir)
  }

  /** [STORAGE_ENV], else Flutter's own storage. */
  fun storage(env: (String) -> String? = System::getenv): String =
    env(STORAGE_ENV)?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: STORAGE

  /**
   * Downloads the Linux embedder engine for the first of [candidates] Flutter publishes one for
   * into `<root>/flutter/<revision>/` ([FlutterEngines]), unless it is there already, and returns
   * that directory; null, logged, when none is published or the download fails. ICU's data comes
   * from [icu] (an APK's own `libflutter.so`) when it gives some, else from the same revision's
   * `linux-x64/artifacts.zip`.
   */
  fun provision(
    candidates: List<String>,
    root: File,
    fetcher: HostNativesProvision.Fetcher,
    storage: String = STORAGE,
    log: (String) -> Unit = { System.err.println(it) },
    icu: () -> ByteArray? = { null },
  ): File? {
    FlutterEngines.completed(root, candidates)?.let {
      return it
    }
    val parent = File(root, FlutterEngines.DIRECTORY)
    for (revision in candidates) {
      val dir = File(parent, revision)
      val work = File(parent, ".tmp-${UUID.randomUUID()}")
      work.mkdirs()
      try {
        val base = "$storage/flutter_infra_release/flutter/$revision/linux-x64"
        val zip = File(work, "embedder.zip")
        try {
          fetcher.fetchTo("$base/linux-x64-embedder.zip", zip)
        } catch (e: Exception) {
          continue
        }
        unzipEntry(zip, ENGINE, File(work, ENGINE))
        zip.delete()
        val data = icu()
        if (data != null) {
          File(work, ICU).writeBytes(data)
        } else {
          val artifacts = File(work, "artifacts.zip")
          fetcher.fetchTo("$base/artifacts.zip", artifacts)
          unzipEntry(artifacts, ICU, File(work, ICU))
          artifacts.delete()
        }
        File(work, FlutterEngines.COMPLETE).writeText(revision)
        try {
          Files.move(work.toPath(), dir.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: java.nio.file.FileSystemException) {
          // Another launch provisioned it first.
          if (!File(dir, FlutterEngines.COMPLETE).isFile) throw e
        }
        log("flutter: host engine $revision provisioned")
        return dir
      } catch (e: Exception) {
        log("flutter: host engine $revision: ${e.message}")
        return null
      } finally {
        work.deleteRecursively()
      }
    }
    log(
      "flutter: Flutter publishes no Linux embedder engine for this APK's engine revision " +
        "(${candidates.joinToString().ifEmpty { "none found" }})",
    )
    return null
  }

  /** [apk]'s engine revisions when it is a Flutter app, else empty. */
  fun revisionsOf(apk: File): List<String> = runCatching {
    ZipFile(apk).use { zip ->
      engineEntry(zip)?.let { e -> zip.getInputStream(e).use { revisions(it.readBytes()) } }
    }
  }
    .getOrNull()
    .orEmpty()

  private fun unzipEntry(zip: File, name: String, dest: File) {
    ZipFile(zip).use { archive ->
      val entry = archive.getEntry(name) ?: error("$name missing from ${zip.name}")
      archive.getInputStream(entry).use { input ->
        Files.copy(input, dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
      }
    }
  }

  private const val SHT_DYNSYM = 11
  private const val SHT_NOBITS = 8
}
