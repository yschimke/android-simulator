package ee.schimke.composeai.simulator.launch

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Flutter's Linux embedder engines, which run a Flutter debug APK's Dart code in place of its
 * Android `libflutter.so` (`docs/design/SIMULATOR_FLUTTER.md`). Shared by the CLI, which downloads
 * an engine into its cache at launch or into a provisioned directory (`host-natives --dir
 * --flutter-engine`), and [AppSimulatorLauncher], which reads one from
 * [AppSimulatorHost.hostNativesDir] and fetches nothing.
 *
 * An engine lives at `<root>/`[DIRECTORY]`/<revision>/`: [ENGINE], [ICU], and [COMPLETE], written
 * last.
 */
public object FlutterEngines {
  /** The directory under a cache or provisioned root that holds one directory per revision. */
  public const val DIRECTORY: String = "flutter"

  /** Flutter's Android engine, which marks an APK as a Flutter app. */
  public const val LIBRARY: String = "libflutter.so"

  /** A debug build's Dart program, as a kernel the JIT runs; release builds carry `libapp.so`. */
  public const val KERNEL: String = "assets/flutter_assets/kernel_blob.bin"

  /** The embedder engine, from `linux-x64-embedder.zip`. */
  public const val ENGINE: String = "libflutter_engine.so"

  /** ICU's data, which the engine loads by path. */
  public const val ICU: String = "icudtl.dat"

  /** Written last, holding the revision: an engine directory without it is unfinished. */
  public const val COMPLETE: String = ".complete"

  /** The distribution's sidecar holding the shim named [LIBRARY]. */
  public const val SHIM_SIDECAR: String = "lib-flutter"

  /** The engine directory, which the shim reads. */
  public const val PROPERTY: String = "composeai.simulator.flutter.engine"

  /** The APK's [LIBRARY] entry, x86_64's first: any ABI's names the same revision. */
  public fun engineEntry(zip: ZipFile): ZipEntry? =
    zip
      .entries()
      .asSequence()
      .filter { !it.isDirectory && it.name.startsWith("lib/") && it.name.endsWith("/$LIBRARY") }
      .sortedBy { !it.name.contains("x86_64") }
      .firstOrNull()

  /**
   * The engine revisions [library] (an Android `libflutter.so`) may be built from: each whole
   * 40-character lowercase hex string in it, NUL-terminated, in order. The engine embeds its own
   * revision so; the others (Dart's, Skia's) name nothing in Flutter's storage and are skipped
   * there.
   */
  public fun revisions(library: ByteArray): List<String> {
    val found = linkedSetOf<String>()
    var run = 0
    for (i in library.indices) {
      val c = library[i].toInt().toChar()
      if (c in '0'..'9' || c in 'a'..'f') {
        run++
        continue
      }
      if (run == 40 && library[i].toInt() == 0) {
        found += String(library, i - 40, 40, Charsets.US_ASCII)
      }
      run = 0
    }
    return found.toList()
  }

  /** The finished engine for any of [revisions] under [root], or null. */
  public fun completed(root: File, revisions: List<String>): File? =
    revisions
      .map { File(root, "$DIRECTORY/$it") }
      .firstOrNull { File(it, COMPLETE).isFile && File(it, ENGINE).isFile && File(it, ICU).isFile }

  /** What a Flutter debug APK is: its Android engine's bytes, or null for any other APK. */
  internal fun debugEngineLibrary(apk: File): ByteArray? = runCatching {
    ZipFile(apk).use { zip ->
      if (zip.getEntry(KERNEL) == null) return@use null
      engineEntry(zip)?.let { e -> zip.getInputStream(e).use { it.readBytes() } }
    }
  }
    .getOrNull()

  /**
   * [apk]'s host engine, from [root] (a provisioned directory) and [home]'s shim: the shim's
   * directory first on `java.library.path`, then the engine's, which [PROPERTY] also names (a jail
   * mounts exactly a resolution's directories). [HostNatives.Resolution.NONE] for any APK but a
   * Flutter debug build, and, logged, for one whose engine revision [root] does not hold or with no
   * shim in [home]: the app then fails at `System.loadLibrary("flutter")`, as `--blockers` says.
   */
  internal fun resolve(
    apk: File,
    root: File,
    home: File?,
    log: (String) -> Unit,
  ): HostNatives.Resolution {
    val library = debugEngineLibrary(apk) ?: return HostNatives.Resolution.NONE
    val shim =
      home?.let { File(it, SHIM_SIDECAR) }?.takeIf { File(it, LIBRARY).isFile }
        ?: run {
          log("flutter: the distribution has no host Flutter shim ($SHIM_SIDECAR/$LIBRARY)")
          return HostNatives.Resolution.NONE
        }
    val candidates = revisions(library)
    val engine =
      completed(root, candidates)
        ?: run {
          log(
            "flutter: no host Flutter engine provisioned for this APK's engine revision " +
              "(${candidates.joinToString().ifEmpty { "none found" }}); " +
              "`android-simulator host-natives --dir $root --apk <apk>` provisions it",
          )
          return HostNatives.Resolution.NONE
        }
    return HostNatives.Resolution(
      // The engine's directory too: a jail reads only these directories, and the shim opens the
      // engine and its ICU data by the path in PROPERTY. It holds no libflutter.so, so being on
      // java.library.path after the shim changes nothing there.
      dirs = listOf(shim, engine),
      properties = mapOf(PROPERTY to engine.absolutePath),
      served = setOf(LIBRARY),
    )
  }
}
