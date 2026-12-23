package ee.schimke.composeai.simulator.launch

import ee.schimke.composeai.io.composeAiCacheDir
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Puts an SDK level's `android-all` jar into the shared `<cache>/composeai/robolectric-deps` before
 * any simulator JVM starts, and points Robolectric there offline.
 *
 * Robolectric's own resolver asks Maven Central first, which answers CI runners and busy hosts 429
 * Too Many Requests, and retries nothing. Here Google's mirror of Maven Central is asked first,
 * then Central; a 429, a 5xx or a dropped connection moves on to the next repository, and a round
 * that fails on every repository is retried after a back-off (the server's `Retry-After`, when it
 * gives one). `ANDROID_SIMULATOR_MAVEN_REPO` names one repository instead, which is then the only
 * one asked. The jar is checked against the repository's SHA-512 and moved into place whole, under
 * a lock per artifact, so concurrent launches neither download it twice nor read half of it.
 *
 * A jar Robolectric already downloaded into Maven's local repository is linked (or copied), not
 * fetched again.
 */
public object AndroidAllProvision {
  /** One HTTP response: [body] is read (and closed) only for a 200. */
  internal class Response(val status: Int, val retryAfterSeconds: Long?, val body: InputStream?)

  internal fun interface Http {
    @Throws(IOException::class) fun get(url: String): Response
  }

  /** Thrown when no repository gave the jar; the launch goes on letting Robolectric fetch it. */
  public class ProvisionException(message: String) : IOException(message)

  internal const val ROUNDS: Int = 4
  private const val MAX_BACKOFF_SECONDS = 60L

  /** `android-all-instrumented-<version>.jar` or `android-all-<version>.jar`, as Maven has it. */
  internal data class Coordinates(val artifactId: String, val version: String) {
    val fileName: String
      get() = "$artifactId-$version.jar"

    val path: String
      get() = "org/robolectric/$artifactId/$version/$fileName"
  }

  internal fun coordinates(fileName: String): Coordinates? {
    if (!fileName.endsWith(".jar")) return null
    val stem = fileName.removeSuffix(".jar")
    for (artifactId in listOf("android-all-instrumented", "android-all")) {
      val prefix = "$artifactId-"
      if (stem.startsWith(prefix) && stem.length > prefix.length) {
        return Coordinates(artifactId, stem.removePrefix(prefix))
      }
    }
    return null
  }

  private const val DEPS_DIR_ENV = "COMPOSE_PREVIEW_ROBOLECTRIC_DEPS_DIR"

  /** Where the launcher looks: `-Drobolectric.dependency.dir`, the env var, else the cache. */
  public fun defaultDir(): File =
    (System.getProperty("robolectric.dependency.dir")?.takeIf { it.isNotBlank() }
        ?: System.getenv(DEPS_DIR_ENV)?.takeIf { it.isNotBlank() })
      ?.let(::File)
      ?.absoluteFile ?: composeAiCacheDir("robolectric-deps")

  /** Robolectric's Maven-local repository, where its own resolver keeps what it downloaded. */
  internal fun defaultMavenLocal(): File =
    (System.getProperty("maven.repo.local")?.takeIf { it.isNotBlank() }?.let(::File)
        ?: File(System.getProperty("user.home") ?: ".", ".m2/repository"))
      .absoluteFile

  /**
   * [sdk]'s jar provisioned into [dir], downloading it unless [download] is false; the properties
   * that point Robolectric at it, offline. Throws [ProvisionException] when it cannot be had.
   */
  @Throws(ProvisionException::class)
  public fun provision(
    robolectricJars: List<File>,
    sdk: Int,
    download: Boolean = true,
    dir: File = defaultDir(),
    log: (String) -> Unit = { System.err.println("android-simulator: $it") },
  ): Map<String, String> {
    val fileName =
      RobolectricAndroidAll.fileName(robolectricJars, sdk)
        ?: throw ProvisionException("this Robolectric does not name an android-all for SDK $sdk")
    return provision(
      fileName = fileName,
      dir = dir,
      mavenLocal = defaultMavenLocal(),
      repositories = if (download) RobolectricRepository.repositories() else emptyList(),
      http = JdkHttp,
      sleep = { Thread.sleep(it) },
      log = log,
    )
  }

  private val inProcess = ConcurrentHashMap<String, Any>()

  internal fun provision(
    fileName: String,
    dir: File,
    mavenLocal: File?,
    repositories: List<String>,
    http: Http,
    sleep: (millis: Long) -> Unit,
    log: (String) -> Unit,
  ): Map<String, String> {
    val coordinates =
      coordinates(fileName) ?: throw ProvisionException("not an android-all jar: $fileName")
    val target = File(dir, fileName)
    val props =
      mapOf("robolectric.offline" to "true", "robolectric.dependency.dir" to dir.absolutePath)
    if (target.isFile) return props
    dir.mkdirs()
    if (!dir.isDirectory) throw ProvisionException("cannot create $dir")
    synchronized(inProcess.computeIfAbsent(target.absolutePath) { Any() }) {
      FileChannel.open(
          File(dir, ".$fileName.lock").toPath(),
          StandardOpenOption.CREATE,
          StandardOpenOption.WRITE,
        )
        .use { channel ->
          channel.lock().use {
            if (target.isFile) return props
            val local = mavenLocal?.let { File(it, coordinates.path) }?.takeIf(File::isFile)
            if (local != null) {
              // A hard link where it can: the same 200 MB, not a second copy of it.
              moveIntoPlace(target) {
                try {
                  Files.createLink(it, local.toPath())
                } catch (e: Exception) {
                  Files.copy(local.toPath(), it)
                }
              }
              return props
            }
            if (repositories.isEmpty()) {
              throw ProvisionException("$fileName is not in $dir and downloading is off")
            }
            download(coordinates, target, repositories, http, sleep, log)
            return props
          }
        }
    }
  }

  private fun download(
    coordinates: Coordinates,
    target: File,
    repositories: List<String>,
    http: Http,
    sleep: (Long) -> Unit,
    log: (String) -> Unit,
  ) {
    val failures = mutableListOf<String>()
    repeat(ROUNDS) { round ->
      var retryAfter: Long? = null
      var transient = false
      for (repository in repositories) {
        val base = repository.trimEnd('/')
        when (val outcome = fetch(base, coordinates, target, http, log)) {
          Outcome.Done -> return
          is Outcome.Missing -> failures += "$base: ${outcome.reason}"
          is Outcome.Retry -> {
            transient = true
            failures += "$base: ${outcome.reason}"
            outcome.retryAfterSeconds?.let { retryAfter = maxOf(retryAfter ?: 0, it) }
          }
        }
      }
      if (!transient || round == ROUNDS - 1) {
        throw ProvisionException(
          "could not download ${coordinates.fileName}: ${failures.takeLast(repositories.size).joinToString("; ")}",
        )
      }
      val seconds = (retryAfter ?: (1L shl (round + 1))).coerceIn(1, MAX_BACKOFF_SECONDS)
      log("${failures.takeLast(repositories.size).joinToString("; ")}; retrying in ${seconds}s")
      sleep(seconds * 1000)
    }
  }

  private sealed interface Outcome {
    data object Done : Outcome

    /** Not there, or refused: asking again will not help. */
    data class Missing(val reason: String) : Outcome

    data class Retry(val reason: String, val retryAfterSeconds: Long?) : Outcome
  }

  private fun fetch(
    base: String,
    coordinates: Coordinates,
    target: File,
    http: Http,
    log: (String) -> Unit,
  ): Outcome =
    try {
      val checksum =
        http.get("$base/${coordinates.path}.sha512").let { response ->
          response.status.failure(response)?.let {
            return it
          }
          response.body!!.use { it.readBytes().decodeToString() }.trim().substringBefore(' ')
        }
      val response = http.get("$base/${coordinates.path}")
      response.status.failure(response)?.let {
        return it
      }
      log("downloading ${coordinates.fileName} from $base")
      val digest = MessageDigest.getInstance("SHA-512")
      moveIntoPlace(target) { temp ->
        response.body!!.use { input ->
          Files.newOutputStream(temp).use { out ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
              val n = input.read(buffer)
              if (n < 0) break
              digest.update(buffer, 0, n)
              out.write(buffer, 0, n)
            }
          }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(checksum, ignoreCase = true)) {
          throw ChecksumException("SHA-512 mismatch from $base")
        }
      }
      Outcome.Done
    } catch (e: ChecksumException) {
      Outcome.Retry(e.message ?: "SHA-512 mismatch", null)
    } catch (e: IOException) {
      Outcome.Retry(e.toString(), null)
    }

  private class ChecksumException(message: String) : IOException(message)

  /** Null for a 200; else how the failure is handled. */
  private fun Int.failure(response: Response): Outcome? {
    if (this == 200) return null
    response.body?.close()
    return when {
      this == 429 || this == 408 || this >= 500 ->
        Outcome.Retry("HTTP $this", response.retryAfterSeconds)
      else -> Outcome.Missing("HTTP $this")
    }
  }

  /** Writes [target] through a temporary file beside it, moved into place only when whole. */
  private fun moveIntoPlace(target: File, write: (java.nio.file.Path) -> Unit) {
    val temp = Files.createTempFile(target.parentFile.toPath(), ".${target.name}", ".part")
    try {
      Files.deleteIfExists(temp)
      write(temp)
      try {
        Files.move(temp, target.toPath(), StandardCopyOption.ATOMIC_MOVE)
      } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
        Files.move(temp, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
      }
    } finally {
      Files.deleteIfExists(temp)
    }
  }

  /**
   * `HttpURLConnection`, not `java.net.http`: its read timeout bounds every read of the body, so a
   * repository that stalls mid-download fails (and is retried) instead of holding the lock forever.
   */
  private object JdkHttp : Http {
    override fun get(url: String): Response {
      val connection = URI.create(url).toURL().openConnection() as HttpURLConnection
      connection.connectTimeout = 30_000
      connection.readTimeout = 60_000
      connection.instanceFollowRedirects = true
      val status = connection.responseCode
      val retryAfter = connection.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
      val body = if (status == 200) connection.inputStream else connection.errorStream
      return Response(status, retryAfter, body)
    }
  }
}
