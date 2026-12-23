package ee.schimke.composeai.cli.simulator.device

import java.io.File

/**
 * The part of the device's file system adb reaches directly — `adb push` / `pull`, `ls`, `rm`, and
 * the staged APKs of a legacy `adb install` — held under the device's own directory:
 * `/data/local/tmp` and `/sdcard` (`/storage/emulated/0`). An app's private storage is the
 * simulator's, reached through `run-as`, which the simulator answers.
 *
 * A removable volume the phone has mounted (a USB drive, `usb attach` with `storage`) is at
 * `/storage/<uuid>`, as on a phone: [volumes] names each mounted one's host directory by its UUID
 * (`1A2B-3C4D`). They are the running simulator's, so it is asked each time a path under `/storage`
 * names one.
 */
internal class DeviceStorage(
  private val root: File,
  private val volumes: () -> Map<String, File> = { emptyMap() },
) {

  /** The host file behind device path [path], or null when the device has no such writable area. */
  fun resolve(path: String): File? {
    if ('\\' in path) return null
    val normalized = normalize(path)
    for ((prefix, dir) in AREAS) {
      if (normalized == prefix || normalized.startsWith("$prefix/")) {
        val rest = normalized.removePrefix(prefix).trimStart('/')
        val base = File(root, dir)
        base.mkdirs()
        val target = if (rest.isEmpty()) base else File(base, rest)
        return target.takeIf { isContainedIn(it, base) }
      }
    }
    return volume(normalized)
  }

  /**
   * The host file behind [path] for reading: what [resolve] gives, and an installed package's APK
   * (`/data/app/<package>/base.apk`, which `pm path` prints), which a device lets the shell read
   * but not write.
   */
  fun readable(path: String): File? {
    resolve(path)?.let {
      return it
    }
    val normalized = normalize(path)
    if (!APK.matches(normalized)) return null
    val base = File(root, "data/app")
    return File(root, normalized.trimStart('/')).takeIf { isContainedIn(it, base) && it.isFile }
  }

  /** The host's directory for each of the device's this holds, by its path there. */
  fun areas(): Map<String, File> = AREAS.associate { (prefix, dir) ->
    prefix to File(root, dir).also { it.mkdirs() }
  }

  /** `/storage/<uuid>/…` on a mounted volume: its host file, or null. */
  private fun volume(normalized: String): File? {
    if (!normalized.startsWith(STORAGE)) return null
    val rest = normalized.removePrefix(STORAGE)
    val uuid = rest.substringBefore('/')
    if (uuid.isEmpty() || uuid == "emulated" || uuid == "self") return null
    val dir =
      volumes().entries.firstOrNull { it.key.equals(uuid, ignoreCase = true) }?.value ?: return null
    val inner = rest.substringAfter('/', "")
    val target = if (inner.isEmpty()) dir else File(dir, inner)
    return target.takeIf { isContainedIn(it, dir) }
  }

  /** Directories that exist on every device, though nothing here can be written into them. */
  fun isSystemDirectory(path: String): Boolean = normalize(path) in SYSTEM_DIRECTORIES

  /**
   * What a system directory holds that is not a file here: `/storage`'s `emulated` and `self`, and
   * a directory for each mounted volume, as a phone lists them.
   */
  fun systemEntries(path: String): List<String> =
    when (normalize(path)) {
      "/storage" -> (volumes().keys + listOf("emulated", "self")).sorted()
      else -> emptyList()
    }

  companion object {
    private const val STORAGE = "/storage/"
    private val APK = Regex("""/data/app/[A-Za-z0-9_.]+/base\.apk""")

    private val AREAS =
      listOf(
        "/data/local/tmp" to "data/local/tmp",
        "/sdcard" to "sdcard",
        "/storage/emulated/0" to "sdcard",
        "/storage/self/primary" to "sdcard",
      )

    private val SYSTEM_DIRECTORIES =
      setOf("/", "/data", "/data/local", "/storage", "/storage/emulated", "/system", "/data/app")

    private fun isContainedIn(target: File, base: File): Boolean = runCatching {
      target.canonicalFile.toPath().startsWith(base.canonicalFile.toPath())
    }
      .getOrDefault(false)

    fun normalize(path: String): String {
      val parts = ArrayDeque<String>()
      for (part in path.replace('\\', '/').split('/')) {
        when (part) {
          "",
          "." -> Unit
          ".." -> parts.removeLastOrNull()
          else -> parts.addLast(part)
        }
      }
      return "/" + parts.joinToString("/")
    }
  }
}
