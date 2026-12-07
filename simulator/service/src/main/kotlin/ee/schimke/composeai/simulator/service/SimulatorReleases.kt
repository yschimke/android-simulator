package ee.schimke.composeai.simulator.service

import java.io.File
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.longOrNull

/** A published release of a repository, as [SimulatorReleaseSync] needs it. */
data class SimulatorRelease(
  val tag: String,
  val publishedAtEpochMillis: Long,
  val prerelease: Boolean,
  val assets: List<Asset>,
) {
  /** [sha256] is the host's own digest of the asset, where it gives one. */
  data class Asset(val name: String, val sizeBytes: Long, val sha256: String?)
}

/** Where releases come from: GitHub ([GithubReleaseHost]), or a test's stand-in. */
interface SimulatorReleaseHost {
  /** [repository]'s published releases, in any order. Throws [IOException] when it cannot say. */
  fun releases(repository: String): List<SimulatorRelease>

  /**
   * Write [asset] of the release tagged [tag] to [target], streamed, never whole in memory;
   * [IOException] past [maxBytes] or on error, with [target] then the caller's to delete.
   */
  fun download(repository: String, tag: String, asset: String, maxBytes: Long, target: File)
}

/**
 * github.com's releases, read with no token: public repositories only, and the unauthenticated rate
 * limit (60 requests an hour for this host's address; a sync is one request a repository, and
 * downloads are not counted).
 *
 * A download starts at `github.com/{repository}/releases/download/{tag}/{asset}` and follows
 * redirects itself, only over https and only to GitHub's own hosts.
 */
class GithubReleaseHost(
  private val api: String = "https://api.github.com",
  private val web: String = "https://github.com",
  /** How long one asset may take, headers to last byte: a stalled body does not hold a sync. */
  private val downloadTimeout: Duration = Duration.ofMinutes(5),
) : SimulatorReleaseHost {
  private val watchdog = Executors.newSingleThreadScheduledExecutor { r ->
    Thread(r, "simulator-release-download-timeout").apply { isDaemon = true }
  }

  private val http: HttpClient =
    HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(10))
      .followRedirects(HttpClient.Redirect.NEVER)
      .build()

  /** Every page, up to [MAX_PAGES] of them: the releases wanted may not be the first listed. */
  override fun releases(repository: String): List<SimulatorRelease> {
    val all = mutableListOf<SimulatorRelease>()
    for (page in 1..MAX_PAGES) {
      val (count, releases) = page(repository, page)
      all += releases
      if (count < PAGE) break
    }
    return all
  }

  /** One page: how many releases it listed, and those of them that are published. */
  private fun page(repository: String, page: Int): Pair<Int, List<SimulatorRelease>> {
    val request =
      HttpRequest.newBuilder(URI("$api/repos/$repository/releases?per_page=$PAGE&page=$page"))
        .timeout(Duration.ofSeconds(20))
        .header("Accept", "application/vnd.github+json")
        .header("User-Agent", USER_AGENT)
        .GET()
        .build()
    val response = send(request, HttpResponse.BodyHandlers.ofString())
    if (response.statusCode() != 200) {
      throw IOException("GitHub answered ${response.statusCode()} for $repository's releases")
    }
    val list = runCatching {
      Json.parseToJsonElement(response.body()).jsonArray
    }
      .getOrElse { throw IOException("GitHub's answer for $repository's releases is not a list") }
    return list.size to
      list.mapNotNull { element ->
        val release = element as? JsonObject ?: return@mapNotNull null
        if (release.boolean("draft")) return@mapNotNull null
        val published =
          release.string("published_at")?.let { runCatching { Instant.parse(it) }.getOrNull() }
            ?: return@mapNotNull null
        SimulatorRelease(
          tag = release.string("tag_name") ?: return@mapNotNull null,
          publishedAtEpochMillis = published.toEpochMilli(),
          prerelease = release.boolean("prerelease"),
          assets =
            (release["assets"] as? kotlinx.serialization.json.JsonArray).orEmpty().mapNotNull { a ->
              val asset = a as? JsonObject ?: return@mapNotNull null
              SimulatorRelease.Asset(
                name = asset.string("name") ?: return@mapNotNull null,
                sizeBytes = (asset["size"] as? JsonPrimitive)?.longOrNull ?: -1,
                sha256 = asset.string("digest")?.removePrefix("sha256:")?.takeIf(SHA256::matches),
              )
            },
        )
      }
  }

  override fun download(
    repository: String,
    tag: String,
    asset: String,
    maxBytes: Long,
    target: File,
  ) {
    var uri = URI("$web/$repository/releases/download/${segment(tag)}/${segment(asset)}")
    repeat(MAX_REDIRECTS + 1) {
      val request =
        HttpRequest.newBuilder(uri)
          .timeout(downloadTimeout)
          .header("Accept", "application/octet-stream")
          .header("User-Agent", USER_AGENT)
          .GET()
          .build()
      val response = send(request, HttpResponse.BodyHandlers.ofInputStream())
      response.body().use { body ->
        when (response.statusCode()) {
          200 -> {
            // The request's timeout ends with the headers; closing the body ends a read of it.
            val expired = AtomicBoolean()
            val deadline =
              watchdog.schedule(
                {
                  expired.set(true)
                  runCatching { body.close() }
                },
                downloadTimeout.toMillis(),
                TimeUnit.MILLISECONDS,
              )
            val fits =
              try {
                copyCapped(body, target, maxBytes)
              } catch (e: IOException) {
                if (expired.get()) false else throw e
              } finally {
                deadline.cancel(false)
              }
            if (expired.get()) {
              throw IOException("$asset of $repository $tag took longer than $downloadTimeout")
            }
            if (!fits) {
              throw IOException("$asset of $repository $tag is larger than $maxBytes bytes")
            }
            return
          }
          301,
          302,
          303,
          307,
          308 -> {
            val next =
              response.headers().firstValue("Location").orElse(null)?.let {
                runCatching { uri.resolve(it) }.getOrNull()
              } ?: throw IOException("a redirect for $asset of $repository $tag names no place")
            if (!trusted(next)) {
              throw IOException("a redirect for $asset of $repository $tag leaves GitHub")
            }
            uri = next
          }
          else ->
            throw IOException(
              "GitHub answered ${response.statusCode()} for $asset of $repository $tag",
            )
        }
      }
    }
    throw IOException("too many redirects for $asset of $repository $tag")
  }

  /** GitHub's own storage over https, or the very origin this host was given. */
  private fun trusted(uri: URI): Boolean {
    val origin = URI(web)
    if (uri.scheme == origin.scheme && uri.host == origin.host && uri.port == origin.port) {
      return true
    }
    val host = uri.host?.lowercase() ?: return false
    return uri.scheme == "https" &&
      (host == "github.com" || host.endsWith(".githubusercontent.com"))
  }

  private fun <T> send(request: HttpRequest, handler: HttpResponse.BodyHandler<T>) =
    try {
      http.send(request, handler)
    } catch (e: InterruptedException) {
      Thread.currentThread().interrupt()
      throw IOException("interrupted reaching ${request.uri().host}")
    }

  private companion object {
    const val PAGE = 100
    const val MAX_PAGES = 3
    const val MAX_REDIRECTS = 5
    const val USER_AGENT = "android-simulator-service"
    val SHA256 = Regex("[0-9a-f]{64}")

    /** A tag or asset name as one path segment: both hold only what [SAFE] lists. */
    fun segment(name: String): String =
      name.toByteArray().joinToString("") { b ->
        val c = b.toInt().toChar()
        if (c in SAFE) c.toString() else "%%%02X".format(b.toInt() and 0xff)
      }

    val SAFE = (('a'..'z') + ('A'..'Z') + ('0'..'9') + listOf('.', '_', '-')).toSet()

    fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    fun JsonObject.boolean(key: String): Boolean =
      (this[key] as? JsonPrimitive)?.booleanOrNull == true
  }
}

/**
 * Keeps each app that names a [SimulatorReleaseSource] on its repository's releases: the newest
 * `versions` of them installed in the registry, and the newest the one a session runs by default.
 *
 * It runs in `sim-web`, which sends an APK's bytes on and never runs them: every APK it fetches
 * passes the registry's own checks, as an upload does, and matches the digest GitHub gives for it.
 * A release already installed is not fetched again unless that digest changed.
 */
class SimulatorReleaseSync(
  private val registry: SimulatorAppRegistry,
  private val host: SimulatorReleaseHost,
  private val onLog: (String) -> Unit = { System.err.println(it) },
  /**
   * How long one listing of a repository's releases serves every app that names it. Many apps can
   * share one repository (compose-preview-imports-out holds dozens), and GitHub allows this host 60
   * unauthenticated requests an hour: listing it once per app, every pass, ran out of them.
   */
  private val listingTtlMillis: Long = LISTING_TTL_MILLIS,
  private val clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
  /** What a sync did: [versions] are the releases now installed, newest first. */
  data class Outcome(
    val ok: Boolean,
    val versions: List<String> = emptyList(),
    val message: String? = null,
  )

  private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
    Thread(r, "simulator-release-sync").apply { isDaemon = true }
  }
  private val lock = Any()

  /** Each repository's releases as last listed, and when: guarded by [lock]. */
  private val listings = HashMap<String, Pair<Long, List<SimulatorRelease>>>()

  /** [repository]'s releases: the listing of the last [listingTtlMillis], else a fresh one. */
  private fun releases(repository: String): List<SimulatorRelease> {
    val now = clock()
    listings[repository]?.let { (at, releases) -> if (now - at < listingTtlMillis) return releases }
    return host.releases(repository).also { listings[repository] = now to it }
  }

  /** Sync every app now, then every [intervalMinutes]; 0 leaves it to [request] and [sync]. */
  fun start(intervalMinutes: Long) {
    if (intervalMinutes <= 0) {
      executor.execute(::syncAll)
    } else {
      executor.scheduleWithFixedDelay(::syncAll, 0, intervalMinutes, TimeUnit.MINUTES)
    }
  }

  /** Sync [appId] soon, off the caller's thread: after its config changed. */
  fun request(appId: String) {
    runCatching { executor.execute { runCatching { sync(appId) } } }
  }

  fun syncAll() {
    // Never throws: a scheduled run that did would be the last.
    runCatching {
      // A pass starts from fresh listings, then lists each repository once for all its apps.
      synchronized(lock) { listings.clear() }
      for (app in registry.list()) {
        if (app.config.release != null) runCatching { sync(app.appId) }
      }
    }
  }

  /** Bring [appId] up to its repository's releases. One sync runs at a time. */
  fun sync(appId: String): Outcome =
    synchronized(lock) {
      val outcome =
        try {
          syncLocked(appId)
        } catch (e: IOException) {
          Outcome(ok = false, message = e.message ?: "could not reach the release host")
        }
      if (!outcome.ok) onLog("serve: simulator app $appId: release sync failed: ${outcome.message}")
      outcome
    }

  private fun syncLocked(appId: String): Outcome {
    val app = registry.get(appId) ?: return Outcome(ok = false, message = "no app $appId")
    val source =
      app.config.release ?: return Outcome(ok = false, message = "$appId has no release source")
    val assets = source.assets()
    fun SimulatorRelease.has(pattern: String): Boolean {
      val name = SimulatorReleaseSource.assetName(pattern, tag)
      return this.assets.any { it.name == name }
    }
    val wanted =
      releases(source.repository)
        .asSequence()
        .filter { source.prereleases || !it.prerelease }
        .filter { SimulatorAppRegistry.isVersion(it.tag) }
        .filter { release -> assets.values.all { release.has(it) } }
        .sortedByDescending { it.publishedAtEpochMillis }
        .take(source.versions)
        .toList()
    if (wanted.isEmpty()) {
      return Outcome(
        ok = false,
        message = "no release of ${source.repository} has ${assets.values.joinToString(" and ")}",
      )
    }
    val installed = mutableListOf<String>()
    val problems = mutableListOf<String>()
    for (release in wanted) {
      val problem = install(appId, source, release, assets)
      if (problem == null) installed += release.tag else problems += "${release.tag}: $problem"
    }
    // A release that could not be installed is not offered half-installed; one that was offered
    // and is no longer among the newest goes, its files once no session runs them.
    if (installed.isEmpty()) return Outcome(ok = false, message = problems.joinToString("; "))
    if (
      registry.publishVersions(appId, source, installed.toSet(), installed.first())
        !is SimulatorAppRegistry.Result.Ok
    ) {
      return Outcome(ok = false, message = "$appId's release source changed during the fetch")
    }
    return Outcome(
      ok = true,
      versions = installed,
      message = problems.takeIf { it.isNotEmpty() }?.joinToString("; "),
    )
  }

  /** Install what [release] lacks here; why it cannot be, or null. */
  private fun install(
    appId: String,
    source: SimulatorReleaseSource,
    release: SimulatorRelease,
    assets: Map<SimulatorDevice, String>,
  ): String? {
    var have = registry.version(appId, release.tag)
    // A device this source no longer names would otherwise linger in the release: start it over.
    if (have?.apks.orEmpty().any { apk -> assets.keys.none { it.id == apk.device } }) {
      registry.removeVersion(appId, release.tag)
      have = null
    }
    // Every asset is fetched and checked before any is installed, so a release that fails part
    // way is never offered with only some of its devices. Each waits on disk, not in memory; any
    // the registry has not taken by the end goes, however this ends.
    val fetched = mutableListOf<Triple<SimulatorDevice, String, File>>()
    try {
      return installFetched(appId, source, release, assets, have, fetched)
    } finally {
      fetched.forEach { it.third.delete() }
    }
  }

  private fun installFetched(
    appId: String,
    source: SimulatorReleaseSource,
    release: SimulatorRelease,
    assets: Map<SimulatorDevice, String>,
    have: SimulatorAppVersionV1?,
    fetched: MutableList<Triple<SimulatorDevice, String, File>>,
  ): String? {
    for ((device, pattern) in assets) {
      val name = SimulatorReleaseSource.assetName(pattern, release.tag)
      val asset = release.assets.first { it.name == name }
      val current = have?.apks?.firstOrNull { it.device == device.id }
      if (current != null && (asset.sha256 == null || asset.sha256 == current.sha256)) continue
      if (asset.sizeBytes > SimulatorAppRegistry.MAX_APK_BYTES) return "$name is too large"
      val file = registry.stagingFile()
      // Added before the download, so a failure of it or of the digest leaves nothing behind.
      fetched += Triple(device, name, file)
      try {
        host.download(
          source.repository,
          release.tag,
          name,
          SimulatorAppRegistry.MAX_APK_BYTES,
          file,
        )
      } catch (e: IOException) {
        return e.message ?: "$name could not be fetched"
      }
      if (asset.sha256 != null && SimulatorAppRegistry.sha256(file) != asset.sha256) {
        return "$name does not match the digest GitHub gives for it"
      }
    }
    for ((device, name, file) in fetched) {
      val problem =
        when (
          val result =
            registry.installApk(
              appId,
              device,
              file,
              version = release.tag,
              publishedAtEpochMillis = release.publishedAtEpochMillis,
              source = source,
            )
        ) {
          is SimulatorAppRegistry.Result.Ok -> null
          is SimulatorAppRegistry.Result.Invalid -> "$name: ${result.reason}"
          SimulatorAppRegistry.Result.NotFound -> "$appId's release source changed during the fetch"
        }
      if (problem != null) {
        registry.removeVersion(appId, release.tag)
        return problem
      }
    }
    return null
  }

  override fun close() {
    executor.shutdownNow()
  }

  companion object {
    /** Long enough for one pass over every app, short enough that a new release shows soon. */
    const val LISTING_TTL_MILLIS: Long = 5 * 60_000L
  }
}
