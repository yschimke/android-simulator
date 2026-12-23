package ee.schimke.composeai.buildlogic

import java.io.IOException
import java.net.URI
import java.security.MessageDigest

/**
 * Prebuilt binaries this repository publishes as releases of their own (`angle.yml`,
 * `elfloader.yml`), or a fork of ours as its own, and the version catalog pins.
 *
 * Downloaded by the task that unpacks them rather than resolved as a dependency, which asks for its
 * HEAD first: a proxy that signs release downloads refuses that.
 */
object ReleaseDownload {
  /** [asset] of [repository]'s release tagged [release], which must have [sha256]. */
  fun fetch(
    release: String,
    asset: String,
    sha256: String,
    repository: String = "yschimke/android-simulator",
  ): ByteArray {
    val url = "https://github.com/$repository/releases/download/$release/$asset"
    val archive = download(URI(url))
    val actual =
      MessageDigest.getInstance("SHA-256").digest(archive).joinToString("") { "%02x".format(it) }
    check(actual == sha256) { "$url has SHA-256 $actual, not the pinned $sha256" }
    return archive
  }

  private fun download(uri: URI): ByteArray {
    repeat(3) { attempt ->
      try {
        return read(uri)
      } catch (_: IOException) {
        Thread.sleep(2_000L shl attempt)
      }
    }
    return read(uri)
  }

  private fun read(uri: URI): ByteArray {
    val connection = uri.toURL().openConnection()
    connection.connectTimeout = 30_000
    connection.readTimeout = 60_000
    return connection.getInputStream().use { it.readBytes() }
  }
}
