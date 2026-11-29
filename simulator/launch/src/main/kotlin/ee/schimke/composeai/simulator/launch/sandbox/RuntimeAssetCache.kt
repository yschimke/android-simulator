package ee.schimke.composeai.simulator.launch.sandbox

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * Robolectric's native runtime assets (its fonts, ICU data and hyphenation patterns, about 165 MB),
 * copied once for every sandboxed launch instead of at each one.
 *
 * Robolectric copies them out of its jars into `java.io.tmpdir/robolectric-nativeruntime-assets`,
 * one directory per source URL with a `.complete` marker, and reuses a complete copy. A sandboxed
 * simulator's temporary directory is new at every launch, so it copied them every time: 1.2 s of
 * each sandboxed launch, and 165 MB written.
 *
 * A cache every app could write, though, would let one app change the fonts or ICU data the next
 * app's native code parses. So this cache is filled by a warm-up the shell runs without any app
 * (the simulator's own system package, unsandboxed, as nothing in it is untrusted), and every
 * sandboxed app sees it read-only ([SandboxPolicy.readAt]). A copy it lacks (another SDK's)
 * Robolectric fails to create there and, as it does for any shared directory it cannot use, copies
 * for that launch alone.
 */
public class RuntimeAssetCache(private val root: File) {

  /** The directory Robolectric's copies are in, once the cache is warm. */
  public val assets: File
    get() = File(root, "tmp/$ASSETS_DIR")

  /**
   * The assets, warm for [stamp] (the runtime's jars and SDK): when there is no warm-up recorded
   * for it, [warmUp] runs first with `java.io.tmpdir` set to the cache's temporary directory, and
   * returns whether the runtime came up. Null when it did not: the launch copies as before.
   */
  public fun warm(stamp: String, warmUp: (tmpDir: File) -> Boolean): File? {
    root.mkdirs()
    val marker = File(root, "warm-${digest(stamp)}")
    if (marker.isFile) return assets
    RandomAccessFile(File(root, "warm.lock"), "rw").use { lock ->
      lock.channel.lock().use {
        // Another launch may have warmed it while this one waited.
        if (marker.isFile) return assets
        val tmp = File(root, "tmp").also(File::mkdirs)
        val ok = runCatching { warmUp(tmp) }.getOrDefault(false)
        // Robolectric's other temporary files from the warm-up go; the assets stay.
        tmp.listFiles().orEmpty().filter { it.name != ASSETS_DIR }.forEach(SandboxFiles::deleteTree)
        if (!ok) return null
        marker.writeText(stamp)
        return assets
      }
    }
  }

  public companion object {
    public const val ASSETS_DIR: String = "robolectric-nativeruntime-assets"

    private fun digest(stamp: String): String =
      MessageDigest.getInstance("SHA-256")
        .digest(stamp.toByteArray())
        .joinToString("") { "%02x".format(it) }
        .take(16)
  }
}
