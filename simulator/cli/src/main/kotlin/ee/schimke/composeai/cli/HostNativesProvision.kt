package ee.schimke.composeai.cli

import ee.schimke.composeai.simulator.launch.HostNatives
import ee.schimke.composeai.simulator.launch.HostNatives.Choice
import ee.schimke.composeai.simulator.launch.HostNatives.Index
import ee.schimke.composeai.simulator.launch.HostNatives.Match
import ee.schimke.composeai.simulator.launch.HostNatives.Resolution
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.isSuccess
import io.ktor.utils.io.jvm.javaio.copyTo
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking

/**
 * Host (desktop) builds of the native libraries an APK carries only for Android, which `launch`
 * puts on the simulator JVM's `java.library.path` in place of the APK's `lib/<abi>/` copies
 * (#6342, #6411).
 *
 * Nothing is bundled and no version is baked in. The CLI reads an index at run time
 * (`host-natives/index.json` on this repository's `main`, or [INDEX_ENV]) that maps each library to
 * its host builds. A build is an archive per platform, either a `host-natives-<recipe>-<version>`
 * release from `host-natives.yml` or a library's own JVM artifact on Maven, with its sha256 and the
 * library's path inside it. `host-natives/index.py` maintains the index, and scheduled workflows
 * add new versions to it. See `docs/RELEASING.md`, "The host-natives binaries".
 *
 * The build chosen for an APK is the one at its exact AndroidX version when the index has it, and
 * otherwise the nearest, which may well work and is better than the certain failure without one.
 * Every skip or failure logs one line, and the launch carries on with the APK's
 * `UnsatisfiedLinkError` as before.
 *
 * A host with no network (a jailed simulator service, an air-gapped CI) reads a directory that
 * `android-simulator host-natives --dir` filled ahead of time instead ([HOST_NATIVES_DIR_ENV]):
 * read-only, nothing fetched. The index model and the choice of build are [HostNatives], which
 * `simulator-launch`'s launcher shares to read the same directory.
 */
object HostNativesProvision {
  /** Overrides the index location: an `https://` URL or a local file. */
  const val INDEX_ENV = "COMPOSE_PREVIEW_HOST_NATIVES_INDEX"

  /**
   * A directory `host-natives --dir` provisioned ([HostNatives.PROVISIONED_INDEX] and `files/`),
   * read in place of the cache and the index: nothing is fetched or written.
   */
  const val HOST_NATIVES_DIR_ENV = "COMPOSE_PREVIEW_HOST_NATIVES_DIR"

  /** The index as of a release tag (`v0.37.0`) of android-simulator: a reproducible provision. */
  internal fun pinnedIndexUrl(ref: String): String =
    "https://raw.githubusercontent.com/yschimke/android-simulator/$ref/host-natives/index.json"

  internal const val DEFAULT_INDEX_URL =
    "https://raw.githubusercontent.com/${ee.schimke.composeai.cli.simulator.SimulatorHostEnvironment.DEFAULT_REPO}/main/host-natives/index.json"

  /**
   * How long a fetched index is used before it is fetched again. An hour, not a day: the index is
   * one ~70 KB file, and it is how a fixed build reaches users (a rebuilt `-rN`, a corrected
   * entry). At 24 hours, a host that had fetched it just before graphics-path's glibc-2.28 rebuild
   * kept loading the build that needs GLIBC_2.43 for most of a day. A failed fetch, or the network
   * off, still falls back to the stale copy, so going offline costs nothing.
   */
  internal const val INDEX_MAX_AGE_MS = 60L * 60 * 1000

  /** `${XDG_CACHE_HOME:-~/.cache}/composeai/host-natives`. */
  internal fun cacheRoot(
    env: (String) -> String? = System::getenv,
    userHome: String = System.getProperty("user.home") ?: ".",
  ): File {
    val xdg = env("XDG_CACHE_HOME")?.takeIf { it.isNotBlank() }
    val base = if (xdg != null) File(xdg) else File(userHome, ".cache")
    return File(base, "composeai/host-natives")
  }

  /** Fetch seam for tests. [fetchTo] downloads [url], throwing on non-2xx or network errors. */
  fun interface Fetcher {
    fun fetchTo(url: String, dest: File)
  }

  fun fetcherFor(httpClientFactory: () -> io.ktor.client.HttpClient): Fetcher =
    Fetcher { url, dest ->
      httpClientFactory().use { client ->
        runBlocking {
          client.prepareGet(url).execute { response ->
            if (!response.status.isSuccess()) error("HTTP ${response.status.value}")
            dest.outputStream().use { out -> response.bodyAsChannel().copyTo(out) }
          }
        }
      }
    }

  /**
   * [fetcher], trying each URL up to [attempts] times with a doubling pause from [firstDelayMs]: a
   * provision of many builds meets Maven Central's rate limit (HTTP 429), and one transient failure
   * must not fail an image build.
   */
  internal fun retrying(
    fetcher: Fetcher,
    attempts: Int = 5,
    firstDelayMs: Long = 2_000,
    log: (String) -> Unit = {},
    sleep: (Long) -> Unit = Thread::sleep,
  ): Fetcher = Fetcher { url, dest ->
    var delay = firstDelayMs
    for (attempt in 1..attempts) {
      try {
        fetcher.fetchTo(url, dest)
        return@Fetcher
      } catch (e: Exception) {
        if (attempt == attempts) throw e
        log("host-natives: fetching $url failed (${e.message}); retrying in ${delay / 1000}s")
        sleep(delay)
        delay *= 2
      }
    }
  }

  internal val defaultFetcher: Fetcher =
    fetcherFor(
      ee.schimke.composeai.cli.simulator.SimulatorHostEnvironment.STANDALONE.httpClientFactory,
    )

  /**
   * The index: [INDEX_ENV]'s file as is; otherwise the cached copy while it is younger than
   * [INDEX_MAX_AGE_MS] (or [refresh] is false and the network is off), else a fresh fetch, falling
   * back to a stale copy. Null, with a note, when there is none.
   */
  internal fun loadIndex(
    root: File,
    fetcher: Fetcher,
    env: (String) -> String?,
    noNetwork: Boolean,
    log: (String) -> Unit,
    now: Long = System.currentTimeMillis(),
    refresh: Boolean = false,
  ): Index? {
    val location = env(INDEX_ENV)?.takeIf { it.isNotBlank() } ?: DEFAULT_INDEX_URL
    if (!location.startsWith("https://")) {
      return runCatching { HostNatives.parseIndex(File(location).readText()) }
        .onFailure { log("host-natives: could not read the index $location (${it.message})") }
        .getOrNull()
    }
    // Keyed by source, so switching INDEX_ENV never serves another index's cached copy.
    val cached = File(root, "index-${sha256(location.toByteArray()).take(16)}.json")
    val fresh = cached.isFile && now - cached.lastModified() < INDEX_MAX_AGE_MS
    if ((fresh && !refresh) || (noNetwork && cached.isFile)) {
      runCatching { HostNatives.parseIndex(cached.readText()) }
        .getOrNull()
        ?.let {
          return it
        }
    }
    if (noNetwork) {
      log(
        "host-natives: the network is off and no index is cached; skipping. Pre-provision with " +
          "`compose-preview provision --host-natives`.",
      )
      return null
    }
    val tmp = File(root, ".index-${UUID.randomUUID()}.json")
    return try {
      root.mkdirs()
      fetcher.fetchTo(location, tmp)
      val index = HostNatives.parseIndex(tmp.readText())
      Files.move(tmp.toPath(), cached.toPath(), StandardCopyOption.REPLACE_EXISTING)
      index
    } catch (e: Exception) {
      val stale = runCatching { HostNatives.parseIndex(cached.readText()) }.getOrNull()
      log(
        "host-natives: could not fetch the index $location (${e.message})" +
          if (stale != null) "; using the cached copy" else "; skipping",
      )
      stale
    } finally {
      tmp.delete()
    }
  }

  /**
   * The directory holding [choice]'s library under its load name, downloading and checking it when
   * absent. `<root>/files/<sha256>/<platform>/<file>`, so builds never collide. Null, with a note,
   * on any failure.
   */
  internal fun ensureFile(
    root: File,
    choice: Choice,
    platform: String,
    fetcher: Fetcher,
    noNetwork: Boolean,
    log: (String) -> Unit,
  ): File? {
    val name = choice.loadName
    val dir = HostNatives.buildDir(root, choice, platform)
    val target = File(dir, HostNatives.fileName(name, platform))
    // The files beside it too: a CLI from before `files` cached the library alone, and that cache
    // must be filled in rather than accepted. Present, nothing is written: a read-only directory
    // serves as is.
    if (HostNatives.isComplete(dir, choice, platform)) return dir
    val url = choice.entry.url
    if (noNetwork) {
      log(
        "host-natives: the network is off and $name ${choice.build.version} is not cached; " +
          "skipping. Pre-provision with `compose-preview provision --host-natives`.",
      )
      return null
    }
    val tmp = File(root, ".dl-${UUID.randomUUID()}")
    val stage = File(root, ".stage-${UUID.randomUUID()}")
    return try {
      root.mkdirs()
      fetcher.fetchTo(url, tmp)
      val sha = sha256(tmp)
      check(sha == choice.entry.sha256) { "sha256 $sha, the index says ${choice.entry.sha256}" }
      val extracted = extract(tmp, url, choice.entry.entry, stage)
      dir.mkdirs()
      // The files beside it first: the library itself arriving is what marks the build provisioned.
      for (name in choice.entry.files) {
        val file = File(stage, name).takeIf { it.isFile } ?: error("$url has no $name")
        Files.move(
          file.toPath(),
          File(dir, name.substringAfterLast('/')).toPath(),
          StandardCopyOption.REPLACE_EXISTING,
        )
      }
      try {
        Files.move(extracted.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
      } catch (_: Exception) {
        Files.move(extracted.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
      }
      log("host-natives: provisioned $name ${choice.build.version} for $platform into $dir")
      dir
    } catch (e: Exception) {
      log("host-natives: could not provision $name from $url (${e.message}); skipping")
      null
    } finally {
      tmp.delete()
      stage.deleteRecursively()
    }
  }

  private fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

  internal fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
      val buffer = ByteArray(1 shl 16)
      while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        digest.update(buffer, 0, n)
      }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
  }

  /** Extracts [entry] of the archive [file] (a `.tar.gz`, or a zip/jar) into [stage]. */
  internal fun extract(file: File, url: String, entry: String, stage: File): File {
    stage.mkdirs()
    if (url.endsWith(".tar.gz") || url.endsWith(".tgz")) {
      unpackTarGz(file, stage)
      return File(stage, entry).takeIf { it.isFile } ?: error("$url has no $entry")
    }
    val out = File(stage, entry.substringAfterLast('/'))
    ZipFile(file).use { zip ->
      val zipEntry = zip.getEntry(entry) ?: error("$url has no $entry")
      zip.getInputStream(zipEntry).use { input -> out.outputStream().use { input.copyTo(it) } }
    }
    return out
  }

  internal fun unpackTarGz(tarGz: File, destDir: File) {
    destDir.mkdirs()
    val proc =
      ProcessBuilder("tar", "-xzf", tarGz.absolutePath, "-C", destDir.absolutePath)
        .redirectErrorStream(true)
        .start()
    val output = proc.inputStream.bufferedReader().readText()
    val code = proc.waitFor()
    if (code != 0) error("tar exited $code: ${output.trim().takeLast(300)}")
  }

  /** [HOST_NATIVES_DIR_ENV]'s directory, or null when it is not set. */
  internal fun provisionedDir(env: (String) -> String?): File? =
    env(HOST_NATIVES_DIR_ENV)?.takeIf { it.isNotBlank() }?.let(::File)

  /** `currentPlatformToken`, kept here for the CLI's callers. */
  internal fun currentPlatformToken(): String? = HostNatives.currentPlatformToken()

  /** The APK's natives, kept here for the CLI's callers. */
  internal fun readApk(apk: File): HostNatives.ApkNatives? = HostNatives.readApk(apk)

  /**
   * The host builds for [apk] at [sdk]: one directory per library it carries that the index has a
   * build of, for the simulator's `java.library.path`, and the system properties those libraries
   * declare (`{dir}` filled in). [Resolution.NONE] when there are none or nothing could be
   * provisioned. With [HOST_NATIVES_DIR_ENV] set, only what that directory holds.
   */
  fun resolve(
    apk: File,
    sdk: Int,
    fetcher: Fetcher = defaultFetcher,
    env: (String) -> String? = System::getenv,
    userHome: String = System.getProperty("user.home") ?: ".",
    log: (String) -> Unit = { System.err.println(it) },
    // `offline`, not `disabled`: the softer COMPOSE_PREVIEW_OFFLINE=1 that `provision` prints
    // must also keep a launch to its cache (a stale index included) rather than fetch.
    noNetwork: Boolean =
      ee.schimke.composeai.cli.simulator.SimulatorHostEnvironment.defaultIsOffline(),
    platform: String? = currentPlatformToken(),
    /** Whether JNA runs in the ELF loader (`ElfLoader.runsJna`): then no host build of JNA's. */
    ownJna: Boolean = false,
  ): Resolution {
    val natives = HostNatives.readApk(apk) ?: return Resolution.NONE
    // An APK with no native code needs no index, so no network.
    if (natives.libraries.isEmpty()) return Resolution.NONE
    if (platform == null) {
      HostNatives.currentUnsupportedHost()?.let {
        log("host-natives: $it; no host builds of the APK's native libraries")
      }
      return Resolution.NONE
    }
    provisionedDir(env)?.let {
      // The cache takes a build aliased under the APK's own load name; the directory stays as is.
      return HostNatives.fromDirectory(
        it,
        apk,
        sdk,
        platform,
        cacheRoot(env, userHome),
        ownJna,
        log,
      )
    }
    val root = cacheRoot(env, userHome)
    val index = loadIndex(root, fetcher, env, noNetwork, log) ?: return Resolution.NONE
    val planned = HostNatives.plan(natives, sdk, index, platform, log)
    val choices = if (ownJna) HostNatives.withoutJna(planned) else planned
    return HostNatives.resolution(choices) { choice ->
      ensureFile(root, choice, platform, fetcher, noNetwork, log)
    }
  }

  /**
   * The directory holding the host build of [library] at exactly [version], for the CLI's own use
   * (the desktop's 3D device view loads filament-jni at the version its Java classes are from),
   * downloading it when absent. Null, with a note, when the index has no such build for this host
   * or it could not be provisioned.
   */
  fun library(
    library: String,
    version: String,
    fetcher: Fetcher = defaultFetcher,
    env: (String) -> String? = System::getenv,
    userHome: String = System.getProperty("user.home") ?: ".",
    log: (String) -> Unit = { System.err.println(it) },
    noNetwork: Boolean =
      ee.schimke.composeai.cli.simulator.SimulatorHostEnvironment.defaultIsOffline(),
    platform: String? = currentPlatformToken(),
  ): File? {
    if (platform == null) {
      log(
        "host-natives: ${HostNatives.currentUnsupportedHost() ?: "no host builds target this platform"}",
      )
      return null
    }
    val provisioned = provisionedDir(env)
    val root = provisioned ?: cacheRoot(env, userHome)
    val index =
      if (provisioned != null) {
        runCatching {
          HostNatives.parseIndex(File(provisioned, HostNatives.PROVISIONED_INDEX).readText())
        }
          .onFailure { log("host-natives: cannot read $provisioned's index (${it.message})") }
          .getOrNull()
      } else {
        loadIndex(root, fetcher, env, noNetwork, log)
      } ?: return null
    val entry = index.libraries.firstOrNull { it.library == library }
    val build = entry?.builds?.firstOrNull { it.version == version && platform in it.platforms }
    if (entry == null || build == null) {
      log("host-natives: no $library $version build for $platform")
      return null
    }
    val platformEntry = build.platforms.getValue(platform)
    val choice =
      Choice(
        entry,
        HostNatives.loadNameOf(entry, platformEntry),
        build,
        platformEntry,
        version,
        Match.VERSION,
      )
    if (provisioned != null) {
      return HostNatives.buildDir(provisioned, choice, platform).takeIf {
        HostNatives.isComplete(it, choice, platform)
      } ?: null.also { log("host-natives: $library $version is not provisioned in $provisioned") }
    }
    return ensureFile(root, choice, platform, fetcher, noNetwork, log)
  }

  /**
   * What `provision` fills for [platform] from [index]: what each of [apks] needs (at every API
   * level a launch could use); with none named, every build when [allVersions], else each library's
   * newest. Pure.
   */
  internal fun provisionChoices(
    index: Index,
    platform: String,
    apks: List<File>,
    allVersions: Boolean,
    log: (String) -> Unit,
  ): List<Choice> {
    val choices =
      if (apks.isNotEmpty()) {
        apks.flatMap { apk ->
          val natives = HostNatives.readApk(apk) ?: error("cannot read $apk")
          HostNatives.plan(natives, Int.MAX_VALUE, index, platform, log)
        }
      } else {
        index.libraries.flatMap { library ->
          val builds = library.builds.filter { platform in it.platforms }
          val chosen =
            if (allVersions) builds else listOfNotNull(HostNatives.chooseBuild(builds, null))
          chosen.map { build ->
            val entry = build.platforms.getValue(platform)
            Choice(
              library,
              HostNatives.loadNameOf(library, entry),
              build,
              entry,
              build.version,
              Match.VERSION,
            )
          }
        }
      }
    return choices.distinctBy { it.entry.sha256 to it.loadName }
  }

  /**
   * For `host-natives`: a fresh index, and for [platform] either what each of [apks] needs or, with
   * none named, each library's newest build (every build with [allVersions]), so a later offline
   * launch finds its libraries. Into the cache, or with [dir] into that directory along with the
   * index it was filled from ([HostNatives.PROVISIONED_INDEX]), for [HOST_NATIVES_DIR_ENV] or a
   * simulator service's `SIM_HOST_NATIVES_DIR`. [indexLocation] is an `https://` URL or a file, by
   * default [INDEX_ENV]'s or `main`'s. Every build's sha256 is checked against the index. The root
   * filled, or null when the index could not be read or a build failed.
   */
  fun provisionAll(
    apks: List<File> = emptyList(),
    fetcher: Fetcher = defaultFetcher,
    env: (String) -> String? = System::getenv,
    userHome: String = System.getProperty("user.home") ?: ".",
    log: (String) -> Unit = { System.err.println(it) },
    noNetwork: Boolean =
      ee.schimke.composeai.cli.simulator.SimulatorHostEnvironment.defaultIsNetworkDisabled(),
    platform: String? = currentPlatformToken(),
    dir: File? = null,
    indexLocation: String? = null,
    allVersions: Boolean = false,
  ): File? {
    val fetcher = retrying(fetcher, log = log)
    if (platform == null) {
      log(
        "host-natives: ${HostNatives.currentUnsupportedHost() ?: "no host builds target this platform"}; " +
          "nothing to provision",
      )
      return null
    }
    val indexEnv: (String) -> String? =
      if (indexLocation != null) { name -> if (name == INDEX_ENV) indexLocation else env(name) }
      else env
    val root = dir ?: cacheRoot(env, userHome)
    val index: Index
    if (dir == null) {
      index = loadIndex(root, fetcher, indexEnv, noNetwork, log, refresh = true) ?: return null
    } else {
      // Exactly the index named, never a cached copy: the directory records what it was filled
      // from.
      val location = indexEnv(INDEX_ENV)?.takeIf { it.isNotBlank() } ?: DEFAULT_INDEX_URL
      val text =
        try {
          if (location.startsWith("https://")) {
            check(!noNetwork) { "the network is off" }
            dir.mkdirs()
            val tmp = File(dir, ".index-${UUID.randomUUID()}.json")
            try {
              fetcher.fetchTo(location, tmp)
              tmp.readText()
            } finally {
              tmp.delete()
            }
          } else {
            File(location).readText()
          }
        } catch (e: Exception) {
          log("host-natives: could not read the index $location (${e.message})")
          return null
        }
      index =
        runCatching { HostNatives.parseIndex(text) }
          .onFailure { log("host-natives: could not parse the index $location (${it.message})") }
          .getOrNull() ?: return null
      dir.mkdirs()
      File(dir, HostNatives.PROVISIONED_INDEX).writeText(text)
    }
    var choices = provisionChoices(index, platform, apks, allVersions, log)
    if (dir != null) {
      // A provisioned directory holds each build under its own load name, whatever APK asked for
      // it: a launch that wants another name (a versioned one) aliases it outside the directory.
      choices =
        choices
          .map { it.copy(loadName = HostNatives.loadNameOf(it.library, it.entry)) }
          .distinctBy { it.entry.sha256 }
    }
    var ok = true
    for (choice in choices) {
      if (ensureFile(root, choice, platform, fetcher, noNetwork, log) == null) ok = false
    }
    return root.takeIf { ok }
  }
}
