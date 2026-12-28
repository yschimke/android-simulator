package ee.schimke.composeai.simulator.service

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** A device of a simulator session. The ids are the CLI's own `--pair` device names. */
enum class SimulatorDevice(val id: String) {
  PHONE("phone"),
  WATCH("watch"),
  TV("tv"),
  GLIMMER("glimmer"),
  XR("xr"),
  QUEST("quest"),
  CAR("car");

  companion object {
    fun of(id: String?): SimulatorDevice? = entries.firstOrNull { it.id == id }
  }
}

/**
 * What one session runs: a single form factor (phone, watch, TV, AI glasses, XR, Quest, or car), or
 * a phone and watch paired over the simulated Wearable Data Layer (`android-simulator phone.apk
 * --pair watch.apk`).
 */
enum class SimulatorMode(val id: String, val devices: List<SimulatorDevice>) {
  PHONE("phone", listOf(SimulatorDevice.PHONE)),
  WATCH("watch", listOf(SimulatorDevice.WATCH)),
  PAIRED("paired", listOf(SimulatorDevice.PHONE, SimulatorDevice.WATCH)),
  TV("tv", listOf(SimulatorDevice.TV)),
  GLIMMER("glimmer", listOf(SimulatorDevice.GLIMMER)),
  XR("xr", listOf(SimulatorDevice.XR)),
  QUEST("quest", listOf(SimulatorDevice.QUEST)),
  CAR("car", listOf(SimulatorDevice.CAR));

  companion object {
    fun of(id: String?): SimulatorMode? = entries.firstOrNull { it.id == id }

    /** The modes an app with these APKs can run, in the order a picker offers them. */
    fun available(devices: Set<SimulatorDevice>): List<SimulatorMode> = entries.filter {
      devices.containsAll(it.devices)
    }
  }
}

/**
 * How an operator lets people run a registered app. Every field has a safe default: only the
 * operator may start a session, the app has no network, and it cannot be embedded.
 */
@Serializable
data class SimulatorAppConfig(
  val label: String? = null,
  val description: String? = null,
  /**
   * The GitHub repository the app comes from (`owner/repo`): the index groups apps by it. Null
   * falls back to [release]'s repository; an app with neither is listed under "Other apps".
   */
  val repository: String? = null,
  /**
   * Who may start a session on this server's own page and API: [ACCESS_OPERATOR] (the admin token)
   * or [ACCESS_SIGNED_IN] (any signed-in account). Embeds are governed by [embed] alone.
   */
  val access: String = ACCESS_OPERATOR,
  /**
   * The network the app starts on, as `android-simulator --network` takes it. `offline` by default:
   * a simulated app's connections are real sockets from this host.
   */
  val network: String = "offline",
  /**
   * `--launcher`: the system UI around the app, a home screen, notification shade and quick
   * settings on a phone, a watch face, tiles and quick settings on a watch. On by default: without
   * it the app is alone on a blank device, Home and the shade go nowhere. False for a bare app.
   */
  val launcher: Boolean = true,
  /** The longest a session may live, in minutes, however active. */
  val maxSessionMinutes: Int = 15,
  val embed: SimulatorEmbedPolicy = SimulatorEmbedPolicy(),
  /**
   * Test devices and data every session starts with ([SimulatorFixture]): Bluetooth headphones and
   * peripherals, the battery, a location fix, permissions. The `--state` format; null for none.
   */
  val fixture: JsonObject? = null,
  /**
   * How those test devices answer the app ([SimulatorResponders]): rules matching its Bluetooth
   * traffic, each sending fixture-style steps back. Null for none.
   */
  val responders: JsonArray? = null,
  /**
   * The hosts this app may reach, exactly or as a suffix after a dot (`example.com` takes
   * `api.example.com`), at ports 80 and 443 only, through its jail's filtering proxy. Empty (the
   * default) leaves the app on the runner's own network, which is none where the runner has none. A
   * runner reaches them through its egress proxy (`SIM_EGRESS_PROXY`), which has its own list: a
   * host off that one is refused there too. Needs a [network] other than `offline`.
   */
  val allowHosts: List<String> = emptyList(),
  /**
   * Whether a host off [allowHosts] waits for an operator's answer in a session instead of being
   * refused: the app's jail asks (a `hostRequest` event, to operators only), and an operator's
   * `hosts` command, or the viewer's Allow and Block, decides it for that session. An allowed host
   * also gets past the runner's egress list (`SIM_EGRESS_GRANTS`), for that session only. Off by
   * default. Needs a [network] other than `offline`, and not [httpProxy].
   */
  val hostApproval: Boolean = false,
  /**
   * Where the app's APKs come from, instead of an upload: a GitHub repository's releases
   * ([SimulatorReleaseSource]). Null (the default) runs only what the operator uploads.
   */
  val release: SimulatorReleaseSource? = null,
  /**
   * More memory for this app, in MB per simulator JVM (each device's), for an app the default
   * leaves short: its heap (`-Xmx`) is three quarters of it ([heapFor]), and the pool reserves at
   * least this much per device when admitting its sessions, so fewer others share the host with it.
   * Null (the default) keeps the runner's heap (`SIM_MAX_HEAP`, else an eighth of the machine, 768
   * MB to 2 GB) and charges what the session measures.
   */
  val memoryMb: Int? = null,
  /**
   * Whether whoever may start the app may also download its APKs (`GET
   * /api/simulator/v1/apps/{app}/apks/{device}`), to run on their own machine with
   * `android-simulator remote local`. Off by default: an upload is the operator's to share. The
   * operator may always download.
   */
  val download: Boolean = false,
  /**
   * `host:port` of an HTTP proxy all of the app's HTTP and HTTPS traffic goes to, as
   * `android-simulator --http-proxy`: a MockServer the operator programs over its own API, so every
   * session sees the same made-up backend. Only on a runner without a jail (`SIM_SANDBOX=none`): a
   * jailed app has no route but its jail's proxy. Needs a [network] other than `offline`.
   */
  val httpProxy: String? = null,
  /**
   * PEM certificates the app trusts besides the usual roots, as `--proxy-ca`: the CA [httpProxy]
   * signs its HTTPS answers with (MockServer's `CertificateAuthorityCertificate.pem`).
   */
  val proxyCaPem: String? = null,
  /**
   * Whether the app's Firebase Auth, if it has it, starts on the simulator's own Auth emulator, as
   * the simulator does by default: Firebase refuses the simulated Google account, so an app that
   * signs in with Google through Firebase stays signed out without it. It runs in the session's own
   * JVM and needs no network. False is `android-simulator --firebase-emulator auth=none`; either
   * way the Firebase control panel's "Auth emulator" turns it on or off in a running session.
   *
   * It replaces `firebaseAuthEmulator`, off by default and stored as such with every app, which is
   * no longer read.
   */
  val builtInFirebaseAuth: Boolean = true,
  /**
   * Whether [adbUsers] may start this app's session as an adb device and connect adb to it
   * (`android-simulator remote adb`): install and run other APKs, a shell, files, UI test tools.
   * Off by default, and it needs a runner with a jail, which holds whatever adb runs.
   */
  val adb: Boolean = false,
  /**
   * The GitHub accounts that may use [adb], by login: nobody else, the operator's token included.
   * Each session is approved by one of them in the browser ([SimulatorAdbApprovals]).
   */
  val adbUsers: List<String> = emptyList(),
  /**
   * What runs a session of this app that names no backend: one of [SimulatorBackends.DEFAULTS],
   * null for the server's own default (`SIM_DEFAULT_BACKEND`). A session that backend cannot run is
   * the simulator's ([SimulatorSessions.start]).
   */
  val backend: String? = null,
) {
  /** Whether the GitHub account [login] may use adb with this app. */
  fun allowsAdb(login: String): Boolean =
    adb && adbUsers.any { it.equals(login, ignoreCase = true) }

  /** Why this config cannot be stored, or null. */
  fun problem(): String? {
    release?.problem()?.let {
      return "release: $it"
    }
    if ((label?.length ?: 0) > 80) return "label is longer than 80 characters"
    if ((description?.length ?: 0) > 500) return "description is longer than 500 characters"
    if (repository != null && !SimulatorReleaseSource.REPOSITORY.matches(repository)) {
      return "repository must be a GitHub owner/repo"
    }
    if (access !in ACCESS_LEVELS) return "access must be one of $ACCESS_LEVELS"
    if (backend != null && backend !in SimulatorBackends.DEFAULTS) {
      return "backend must be one of ${SimulatorBackends.DEFAULTS}"
    }
    if (network !in NETWORK_MODES) return "network must be one of $NETWORK_MODES"
    if (allowHosts.size > MAX_ALLOW_HOSTS)
      return "allowHosts lists more than $MAX_ALLOW_HOSTS hosts"
    allowHosts
      // The last label has a letter: `10.0.0.5` is an address, not a name.
      .firstOrNull { !ALLOW_HOST.matches(it) || it.substringAfterLast('.').none(Char::isLetter) }
      ?.let {
        return "allowHosts entry '$it' is not a lower-case host name (example.com)"
      }
    if (allowHosts.isNotEmpty() && network == "offline") {
      return "allowHosts needs a network other than offline: the app would think it has none"
    }
    if (hostApproval && network == "offline") {
      return "hostApproval needs a network other than offline: the app would think it has none"
    }
    httpProxy?.let { proxy ->
      val port = proxy.substringAfterLast(':', "").toIntOrNull()
      if (!HTTP_PROXY.matches(proxy) || port == null || port !in 1..65535) {
        return "httpProxy must be host:port"
      }
      if (allowHosts.isNotEmpty()) return "httpProxy and allowHosts are two ways out; pick one"
      if (hostApproval) return "httpProxy and hostApproval are two ways out; pick one"
      if (network == "offline") return "httpProxy needs a network other than offline"
    }
    proxyCaPem?.let { pem ->
      if (pem.length > MAX_PROXY_CA_PEM) return "proxyCaPem is longer than $MAX_PROXY_CA_PEM"
      if ("-----BEGIN CERTIFICATE-----" !in pem) return "proxyCaPem holds no PEM certificate"
      if ("PRIVATE KEY" in pem) return "proxyCaPem holds a private key: give the certificate only"
    }
    if (memoryMb != null && memoryMb !in MEMORY_MB_RANGE) {
      return "memoryMb must be ${MEMORY_MB_RANGE.first}..${MEMORY_MB_RANGE.last}"
    }
    if (maxSessionMinutes !in 1..MAX_SESSION_MINUTES) {
      return "maxSessionMinutes must be 1..$MAX_SESSION_MINUTES"
    }
    if (adbUsers.size > MAX_ADB_USERS) return "adbUsers lists more than $MAX_ADB_USERS accounts"
    adbUsers
      .firstOrNull { !GITHUB_LOGIN.matches(it) }
      ?.let {
        return "adbUsers entry '$it' is not a GitHub login"
      }
    fixture?.let(SimulatorFixture::problem)?.let {
      return "fixture: $it"
    }
    responders?.let(SimulatorResponders::problem)?.let {
      return "responders: $it"
    }
    return embed.problem()
  }

  companion object {
    const val ACCESS_OPERATOR = "operator"
    const val ACCESS_SIGNED_IN = "signed-in"
    val ACCESS_LEVELS = listOf(ACCESS_OPERATOR, ACCESS_SIGNED_IN)

    /** `android-simulator --network`, without `airplane` (a person can turn that on). */
    val NETWORK_MODES =
      listOf("offline", "wifi", "cellular", "ethernet", "vpn", "captive", "bluetooth")

    const val MAX_SESSION_MINUTES = 120

    /** An adb session's limit, where [maxSessionMinutes] is longer. */
    const val MAX_ADB_SESSION_MINUTES = 30

    const val MAX_ADB_USERS = 20
    private val GITHUB_LOGIN = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})")

    const val MAX_ALLOW_HOSTS = 20

    /** [proxyCaPem]'s bound: a handful of certificates. */
    const val MAX_PROXY_CA_PEM = 16_384

    /** [httpProxy]: a name or IPv4 address, then a port. */
    val HTTP_PROXY = Regex("""[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?:[0-9]{1,5}""")

    /** [memoryMb]'s bounds: a simulator JVM needs about 768 MB; 16 GB is a whole large host. */
    val MEMORY_MB_RANGE = 1_024..16_384

    /** The `-Xmx` for [memoryMb]: three quarters, the rest for native memory and threads. */
    fun heapFor(memoryMb: Int): String = "${memoryMb / 4 * 3}m"

    /** A DNS name of two labels or more: no address literal, no wildcard, no port. */
    val ALLOW_HOST = Regex("""[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+""")
  }
}

/**
 * Whether, and where, an app may be embedded in another site's page ([SimulatorEmbed]). Off by
 * default; on, only [origins] may frame it (`Content-Security-Policy: frame-ancestors`).
 */
@Serializable
data class SimulatorEmbedPolicy(
  val enabled: Boolean = false,
  /** Exact origins, `https://host[:port]` (or `http://localhost[:port]` for development). */
  val origins: List<String> = emptyList(),
  /**
   * Anyone who loads an allowed embed may start a session, without a token. Off: the embedding site
   * mints a short-lived signed token server-side (`POST /admin/simulator/apps/{id}/embed-tokens`)
   * and puts it in the iframe's URL.
   */
  val anonymous: Boolean = false,
  /** An embedded session's lifetime, in minutes: short, since a stranger holds it. */
  val maxSessionMinutes: Int = 5,
  /** Embedded sessions this app may run at once, across every viewer. */
  val maxConcurrentSessions: Int = 1,
) {
  fun problem(): String? {
    if (!enabled) return null
    if (origins.isEmpty())
      return "embed.origins must list at least one origin when embed is enabled"
    if (origins.size > 20) return "embed.origins lists more than 20 origins"
    origins
      .firstOrNull { !isOrigin(it) }
      ?.let {
        return "embed.origins entry '$it' is not an origin (https://host[:port], or http://localhost)"
      }
    if (maxSessionMinutes !in 1..30) return "embed.maxSessionMinutes must be 1..30"
    if (maxConcurrentSessions !in 1..16) return "embed.maxConcurrentSessions must be 1..16"
    return null
  }

  companion object {
    private val HTTPS_ORIGIN = Regex("""https://[a-z0-9]([a-z0-9.-]*[a-z0-9])?(:[0-9]{1,5})?""")
    private val LOCAL_ORIGIN = Regex("""http://(localhost|127\.0\.0\.1)(:[0-9]{1,5})?""")

    /** An origin a CSP `frame-ancestors` source can name exactly: no path, no wildcard. */
    fun isOrigin(value: String): Boolean =
      HTTPS_ORIGIN.matches(value) || LOCAL_ORIGIN.matches(value)
  }
}

/**
 * A GitHub repository whose releases supply an app's APKs ([SimulatorReleaseSync]). The operator
 * names the repository and the assets; from then on **whoever can publish a release there chooses
 * the code this service runs for the app**, as the operator did with an upload.
 *
 * An asset name may hold `{version}` (the tag without a leading `v`) and `{tag}` (the tag as it
 * is): `app-{version}.apk` is `app-1.2.3.apk` in release `v1.2.3`. A release counts only when it is
 * published, has every asset named here, and, unless [prereleases], is not a prerelease. The newest
 * is what a session runs by default; the newest [versions] can be asked for by tag.
 */
@Serializable
data class SimulatorReleaseSource(
  /** `owner/name` on github.com; public, since the service reads it with no token. */
  val repository: String,
  val phoneAsset: String? = null,
  val watchAsset: String? = null,
  /** How many of the newest releases stay installed and selectable. */
  val versions: Int = 3,
  val prereleases: Boolean = false,
  val tvAsset: String? = null,
  val glimmerAsset: String? = null,
  val xrAsset: String? = null,
  val questAsset: String? = null,
  val carAsset: String? = null,
) {
  /** Whether [other] names the same files: releases installed from one are the other's too. */
  fun sameFiles(other: SimulatorReleaseSource?): Boolean =
    other != null && repository == other.repository && assets() == other.assets()

  /** The asset each device's APK is, by device. */
  fun assets(): Map<SimulatorDevice, String> =
    listOfNotNull(
        phoneAsset?.let { SimulatorDevice.PHONE to it },
        watchAsset?.let { SimulatorDevice.WATCH to it },
        tvAsset?.let { SimulatorDevice.TV to it },
        glimmerAsset?.let { SimulatorDevice.GLIMMER to it },
        xrAsset?.let { SimulatorDevice.XR to it },
        questAsset?.let { SimulatorDevice.QUEST to it },
        carAsset?.let { SimulatorDevice.CAR to it },
      )
      .toMap()

  fun problem(): String? {
    if (!REPOSITORY.matches(repository)) return "repository is owner/name on github.com"
    val named = assets().values
    if (named.isEmpty()) return "name at least one device asset"
    named
      .firstOrNull { !ASSET.matches(it) }
      ?.let {
        return "asset '$it' is not an .apk file name ({version} and {tag} stand for the release's)"
      }
    if (versions !in 1..MAX_VERSIONS) return "versions must be 1..$MAX_VERSIONS"
    return null
  }

  companion object {
    const val MAX_VERSIONS = 10
    internal val REPOSITORY = Regex("""[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9._-]{1,100}""")
    private val ASSET = Regex("""([A-Za-z0-9._+-]|\{version\}|\{tag\}){1,120}\.apk""")

    /** [pattern] for the release tagged [tag]. */
    fun assetName(pattern: String, tag: String): String =
      pattern.replace("{version}", tag.removePrefix("v")).replace("{tag}", tag)
  }
}

/** One installed APK of an app. */
@Serializable
data class SimulatorApkV1(
  val device: String,
  val packageName: String,
  val sha256: String,
  val sizeBytes: Long,
  val installedAtEpochMillis: Long,
  /** The release this APK came from ([SimulatorReleaseSource]); null for an upload. */
  val version: String? = null,
)

/** One release of an app kept installed, which a session can ask for by [version]. */
@Serializable
data class SimulatorAppVersionV1(
  val version: String,
  val apks: List<SimulatorApkV1>,
  val modes: List<String>,
  val publishedAtEpochMillis: Long? = null,
)

@Serializable
data class SimulatorAppV1(
  val schema: String = "compose-preview/simulator-app/v1",
  val appId: String,
  val config: SimulatorAppConfig,
  val apks: List<SimulatorApkV1>,
  /** [SimulatorMode] ids this app can start, from which APKs it has. */
  val modes: List<String>,
  /** What will not work as the operator may expect, e.g. a pair the Data Layer cannot join. */
  val warnings: List<String> = emptyList(),
  /**
   * The releases kept installed, newest first ([SimulatorReleaseSource]); empty for an app that
   * runs uploads. [apks] are the newest's.
   */
  val versions: List<SimulatorAppVersionV1> = emptyList(),
)

/**
 * The operator's registry of APKs the simulator may run. **Nothing else runs**: a session names an
 * app id, never an APK, so the only code a simulator executes is code an operator uploaded with the
 * admin token. Robolectric is not a sandbox — the app's code runs in an ordinary JVM on this host —
 * which is why registration is an operator act and not a visitor's.
 *
 * Layout under [root]: `<appId>/config.json`, and per device `<appId>/<device>.json` naming the
 * content-addressed `<appId>/apks/<sha256>.apk`. A replaced APK's file is kept until the next
 * replacement, so a session that started on it is not pulled out from under. An app fed by releases
 * ([SimulatorReleaseSource]) also has `<appId>/versions/<version>/<device>.json`, one directory per
 * release kept, naming the same content-addressed files.
 */
class SimulatorAppRegistry(
  private val root: File,
  private val clock: () -> Long = System::currentTimeMillis,
  private val onLog: (String) -> Unit = { System.err.println(it) },
) {
  sealed interface Result {
    data class Ok(val app: SimulatorAppV1) : Result

    /** The request cannot be stored: a 400. */
    data class Invalid(val reason: String) : Result

    data object NotFound : Result
  }

  private val lock = Any()

  /**
   * The APK files open sessions still run, or will run when they boot or wake: never pruned while
   * they are, whatever has been uploaded since. [SimulatorSessions] sets it; a later upload removes
   * them once those sessions have ended.
   */
  @Volatile internal var apksInUse: () -> Set<File> = { emptySet() }

  /**
   * Called (under the registry's lock: it must only schedule work) when an app's current APKs may
   * have changed, so [SimulatorPrewarm] converts the new ones before anyone launches them.
   */
  @Volatile internal var onApksChanged: () -> Unit = {}

  /**
   * Where an APK is written on its way in (an upload's body, a release's download) before
   * [installApk] takes it: beside the apps, so installing it is a rename, and not an app's own
   * directory, which an app id that does not validate must never create. Whatever a process that
   * died mid-upload left here goes when the registry starts.
   */
  private val staging = File(root, STAGING_DIR)

  init {
    staging.listFiles().orEmpty().forEach { it.delete() }
  }

  /**
   * A new empty file for an APK on its way to [installApk], which consumes it. A caller that does
   * not hand it on deletes it.
   */
  fun stagingFile(): File {
    staging.mkdirs()
    return Files.createTempFile(staging.toPath(), ".upload-", ".apk.tmp").toFile()
  }

  /** Every app's current APK files, each device's: what [SimulatorPrewarm] keeps converted. */
  fun currentApkFiles(): List<File> =
    list().flatMap { app -> SimulatorDevice.entries.mapNotNull { apkFile(app.appId, it) } }

  fun list(): List<SimulatorAppV1> =
    synchronized(lock) {
      root
        .listFiles { f -> f.isDirectory && isAppId(f.name) }
        .orEmpty()
        .sortedBy { it.name }
        .mapNotNull { read(it.name) }
    }

  fun get(appId: String): SimulatorAppV1? =
    if (!isAppId(appId)) null else synchronized(lock) { read(appId) }

  /**
   * The APK a session of [appId] runs on [device], or null when none is installed: the app's
   * current one, or with [version] that release's.
   */
  fun apkFile(appId: String, device: SimulatorDevice, version: String? = null): File? =
    if (!isAppId(appId) || (version != null && !isVersion(version))) null
    else
      synchronized(lock) {
        val meta = readApk(appId, device, version) ?: return null
        blob(appId, meta.sha256).takeIf { it.isFile }
      }

  private val frameworkBySha = java.util.concurrent.ConcurrentHashMap<String, String>()

  /**
   * The app frameworks [app]'s current APKs are built with ([frameworkOf]), in device order without
   * repeats: what the index's platform filter matches. Each APK is read once, by its SHA-256.
   */
  fun frameworks(app: SimulatorAppV1): List<String> =
    app.apks
      .mapNotNull { apk ->
        frameworkBySha[apk.sha256]
          ?: blob(app.appId, apk.sha256)
            .takeIf { it.isFile }
            ?.let(::frameworkOf)
            ?.also { frameworkBySha[apk.sha256] = it }
      }
      .distinct()

  /** [appId]'s release [version], or null when it is not installed. */
  fun version(appId: String, version: String): SimulatorAppVersionV1? =
    if (!isAppId(appId) || !isVersion(version)) null
    else synchronized(lock) { readVersion(appId, version) }

  /**
   * Make release [version] what [appId] runs by default: each device's slot names that release's
   * APK, and a device the release has none for loses its slot.
   */
  fun selectVersion(appId: String, version: String): Result {
    if (!isAppId(appId) || !isVersion(version)) return Result.NotFound
    return synchronized(lock) {
      val release = readVersion(appId, version) ?: return Result.NotFound
      for (device in SimulatorDevice.entries) {
        val apk = release.apks.firstOrNull { it.device == device.id }
        if (apk == null) apkMeta(appId, device).delete()
        else
          writeAtomically(
            apkMeta(appId, device),
            JSON.encodeToString(SimulatorApkV1.serializer(), apk),
          )
      }
      prune(appId, graceMillis = PRUNE_GRACE_MILLIS)
      onApksChanged()
      Result.Ok(read(appId) ?: return Result.NotFound)
    }
  }

  /** Forget release [version] of [appId]. */
  fun removeVersion(appId: String, version: String) {
    if (!isAppId(appId) || !isVersion(version)) return
    synchronized(lock) {
      File(versionsDir(appId), version).deleteRecursively()
      prune(appId, graceMillis = PRUNE_GRACE_MILLIS)
    }
  }

  /**
   * Finish a fetch of [source]'s releases: forget every release of [appId] but [keep] (their files
   * go once no session runs them) and make [current] what it runs by default. Refused, changing
   * nothing, when the app is gone or no longer names [source]'s files: a fetch that outlived the
   * config it started from.
   */
  fun publishVersions(
    appId: String,
    source: SimulatorReleaseSource,
    keep: Set<String>,
    current: String,
  ): Result {
    if (!isAppId(appId)) return Result.NotFound
    return synchronized(lock) {
      if (!source.sameFiles(read(appId)?.config?.release)) return Result.NotFound
      versionsDir(appId)
        .listFiles { f -> f.isDirectory && f.name !in keep }
        .orEmpty()
        .forEach { it.deleteRecursively() }
      selectVersion(appId, current)
    }
  }

  /** Create the app, or replace its config; its APKs are untouched. */
  fun putConfig(appId: String, config: SimulatorAppConfig): Result {
    if (!isAppId(appId)) return Result.Invalid(APP_ID_RULE)
    config.problem()?.let {
      return Result.Invalid(it)
    }
    return synchronized(lock) {
      val dir = appDir(appId).apply { mkdirs() }
      // Releases installed from another repository or under other asset names are not this
      // source's, whatever their tags: forget them. The app keeps the APKs it runs now.
      val before = read(appId)?.config?.release
      if (before != null && !before.sameFiles(config.release)) {
        versionsDir(appId).deleteRecursively()
      }
      writeAtomically(
        File(dir, CONFIG_FILE),
        JSON.encodeToString(SimulatorAppConfig.serializer(), config),
      )
      prune(appId, graceMillis = PRUNE_GRACE_MILLIS)
      Result.Ok(read(appId)!!)
    }
  }

  /**
   * Validate and install [bytes] as [appId]'s [device] APK, creating the app with the default
   * config when it has none. A phone slot refuses a watch-only APK and the watch slot refuses one
   * that does not require `android.hardware.type.watch`: the CLI picks the form factor from the
   * manifest, so a mismatch would boot the wrong device.
   *
   * With [version], the APK is that release's ([SimulatorReleaseSource]) and the app's current APKs
   * are untouched until [selectVersion]. With [source] too, it is installed only while the app
   * still names that source's files, and never creates the app.
   */
  fun installApk(
    appId: String,
    device: SimulatorDevice,
    bytes: ByteArray,
    version: String? = null,
    publishedAtEpochMillis: Long? = null,
    source: SimulatorReleaseSource? = null,
  ): Result {
    val apk = stagingFile()
    try {
      apk.writeBytes(bytes)
    } catch (e: java.io.IOException) {
      apk.delete()
      throw e
    }
    return installApk(appId, device, apk, version, publishedAtEpochMillis, source)
  }

  /**
   * [installApk] from a file, which this consumes whatever the outcome: on success it is renamed
   * into place (best from [stagingFile], on the same file system), and otherwise deleted. The APK
   * is never read into memory whole.
   */
  fun installApk(
    appId: String,
    device: SimulatorDevice,
    apk: File,
    version: String? = null,
    publishedAtEpochMillis: Long? = null,
    source: SimulatorReleaseSource? = null,
  ): Result {
    try {
      if (!isAppId(appId)) return Result.Invalid(APP_ID_RULE)
      if (version != null && !isVersion(version)) return Result.Invalid(VERSION_RULE)
      val size = apk.length()
      if (size == 0L) return Result.Invalid("request body is empty; expected an APK")
      return synchronized(lock) {
        if (source != null && !source.sameFiles(read(appId)?.config?.release)) {
          return Result.NotFound
        }
        val dir = appDir(appId).apply { mkdirs() }
        File(dir, APK_DIR).mkdirs()
        val info =
          inspectApk(apk)
            ?: return Result.Invalid(
              "not an APK: expected a zip with AndroidManifest.xml and classes*.dex " +
                "(or a Watch Face Format face)",
            )
        if (device == SimulatorDevice.WATCH && !info.watch) {
          return Result.Invalid(
            "${info.packageName} does not declare android.hardware.type.watch; install it as the phone app",
          )
        }
        if (device != SimulatorDevice.WATCH && info.watch) {
          return Result.Invalid("${info.packageName} is a Wear OS app; install it as the watch app")
        }
        val sha = sha256(apk)
        val previous = readApk(appId, device, version)
        move(apk, blob(appId, sha))
        val meta =
          SimulatorApkV1(
            device = device.id,
            packageName = info.packageName,
            sha256 = sha,
            sizeBytes = size,
            installedAtEpochMillis = clock(),
            version = version,
          )
        if (version != null) {
          val versionDir = File(versionsDir(appId), version).apply { mkdirs() }
          writeAtomically(
            File(versionDir, VERSION_FILE),
            JSON.encodeToString(VersionInfo.serializer(), VersionInfo(publishedAtEpochMillis)),
          )
        }
        writeAtomically(
          apkMeta(appId, device, version),
          JSON.encodeToString(SimulatorApkV1.serializer(), meta),
        )
        if (!File(dir, CONFIG_FILE).isFile) {
          writeAtomically(
            File(dir, CONFIG_FILE),
            JSON.encodeToString(SimulatorAppConfig.serializer(), SimulatorAppConfig()),
          )
        }
        prune(appId, keep = setOfNotNull(previous?.sha256))
        if (version == null) onApksChanged()
        onLog(
          "serve: simulator app $appId: installed ${device.id} APK ${info.packageName} " +
            "sha256=$sha${version?.let { " ($it)" }.orEmpty()}",
        )
        Result.Ok(read(appId)!!)
      }
    } finally {
      apk.delete()
    }
  }

  fun removeApk(appId: String, device: SimulatorDevice): Result {
    if (!isAppId(appId)) return Result.NotFound
    return synchronized(lock) {
      val meta = apkMeta(appId, device)
      if (!meta.isFile) return Result.NotFound
      meta.delete()
      Result.Ok(read(appId) ?: return Result.NotFound)
    }
  }

  fun delete(appId: String): Result {
    if (!isAppId(appId)) return Result.NotFound
    return synchronized(lock) {
      val app = read(appId) ?: return Result.NotFound
      appDir(appId).deleteRecursively()
      unreferencedSince.keys.removeAll { it.startsWith("$appId/") }
      onLog("serve: simulator app $appId deleted")
      Result.Ok(app)
    }
  }

  private fun read(appId: String): SimulatorAppV1? {
    val configFile = File(appDir(appId), CONFIG_FILE)
    if (!configFile.isFile) return null
    val config = runCatching {
      JSON.decodeFromString(SimulatorAppConfig.serializer(), configFile.readText())
    }
      .getOrElse {
        return null
      }
    val apks = SimulatorDevice.entries.mapNotNull { readApk(appId, it) }
    val packages = apks.map { it.packageName }.distinct()
    val warnings =
      if (apks.size == 2 && packages.size == 2)
        listOf(
          "the phone (${packages[0]}) and watch (${packages[1]}) apps have different packages: " +
            "the Wearable Data Layer delivers messages and data only between apps of the same " +
            "package, on a device and in the simulator, so a paired session's apps will not hear " +
            "each other",
        )
      else emptyList()
    return SimulatorAppV1(
      warnings = warnings,
      appId = appId,
      config = config,
      apks = apks,
      modes = modes(apks),
      versions = readVersions(appId),
    )
  }

  private fun modes(apks: List<SimulatorApkV1>): List<String> =
    SimulatorMode.available(apks.mapNotNull { SimulatorDevice.of(it.device) }.toSet()).map { it.id }

  private fun readApk(
    appId: String,
    device: SimulatorDevice,
    version: String? = null,
  ): SimulatorApkV1? {
    val file = apkMeta(appId, device, version)
    if (!file.isFile) return null
    return runCatching { JSON.decodeFromString(SimulatorApkV1.serializer(), file.readText()) }
      .getOrNull()
      ?.takeIf { blob(appId, it.sha256).isFile }
  }

  private fun readVersion(appId: String, version: String): SimulatorAppVersionV1? {
    val dir = File(versionsDir(appId), version)
    if (!dir.isDirectory) return null
    val apks = SimulatorDevice.entries.mapNotNull { readApk(appId, it, version) }
    if (apks.isEmpty()) return null
    val info = runCatching {
      JSON.decodeFromString(VersionInfo.serializer(), File(dir, VERSION_FILE).readText())
    }
      .getOrNull()
    return SimulatorAppVersionV1(version, apks, modes(apks), info?.publishedAtEpochMillis)
  }

  /** Newest first: by when each was published, then by name. */
  private fun readVersions(appId: String): List<SimulatorAppVersionV1> =
    versionsDir(appId)
      .listFiles { f -> f.isDirectory && isVersion(f.name) }
      .orEmpty()
      .mapNotNull { readVersion(appId, it.name) }
      .sortedWith(
        compareByDescending<SimulatorAppVersionV1> { it.publishedAtEpochMillis ?: 0L }
          .thenByDescending { it.version },
      )

  private fun inUseShas(appId: String): Set<String> {
    val dir = File(appDir(appId), APK_DIR).absoluteFile
    return apksInUse()
      .map { it.absoluteFile }
      .filter { it.parentFile == dir && it.name.endsWith(".apk") }
      .map { it.name.removeSuffix(".apk") }
      .toSet()
  }

  /** Every APK file [appId] still names: its current ones and each kept release's. */
  private fun referencedShas(appId: String): Set<String> =
    (SimulatorDevice.entries.mapNotNull { readApk(appId, it)?.sha256 } +
        readVersions(appId).flatMap { v -> v.apks.map { it.sha256 } })
      .toSet()

  /** When each APK file nothing names was first seen so, by `appId/sha256`. */
  private val unreferencedSince = HashMap<String, Long>()

  /**
   * Drop the APK files nothing names, no open session runs, and [keep] does not hold on to. With
   * [graceMillis], only once they have been so for that long: where releases replace one another
   * with no upload to say when, a session being started on a file that has just been superseded
   * still finds it. Such a file goes at the app's next fetch or upload.
   */
  private fun prune(appId: String, keep: Set<String> = emptySet(), graceMillis: Long = 0) {
    @Suppress("NAME_SHADOWING") val keep = keep + referencedShas(appId) + inUseShas(appId)
    val now = clock()
    File(appDir(appId), APK_DIR)
      .listFiles { f -> f.name.endsWith(".apk") }
      .orEmpty()
      .forEach { file ->
        val key = "$appId/${file.name.removeSuffix(".apk")}"
        if (file.name.removeSuffix(".apk") in keep) {
          unreferencedSince.remove(key)
        } else if (now - unreferencedSince.getOrPut(key) { now } >= graceMillis) {
          file.delete()
          unreferencedSince.remove(key)
        }
      }
  }

  private fun appDir(appId: String) = File(root, appId)

  private fun versionsDir(appId: String) = File(appDir(appId), VERSIONS_DIR)

  private fun apkMeta(appId: String, device: SimulatorDevice, version: String? = null) =
    File(version?.let { File(versionsDir(appId), it) } ?: appDir(appId), "${device.id}.json")

  @Serializable private data class VersionInfo(val publishedAtEpochMillis: Long? = null)

  private fun blob(appId: String, sha: String) = File(File(appDir(appId), APK_DIR), "$sha.apk")

  companion object {
    const val MAX_APK_BYTES: Long = 512L * 1024 * 1024

    /** Far above any real binary `AndroidManifest.xml`; see [inspectApk]. */
    internal const val MAX_MANIFEST_BYTES: Int = 4 * 1024 * 1024
    private const val CONFIG_FILE = "config.json"
    private const val APK_DIR = "apks"
    private const val STAGING_DIR = ".staging"
    private const val VERSIONS_DIR = "versions"

    /** How long a superseded APK file stays, for a session that was just handed it. */
    const val PRUNE_GRACE_MILLIS = 60_000L
    private const val VERSION_FILE = "version.json"
    private val VERSION = Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,63}")
    const val VERSION_RULE =
      "a version is 1-64 letters, digits, dots, dashes, underscores and pluses, starting with a " +
        "letter or digit"

    /** A release tag this registry can keep: a file name, and never `.` or `..`. */
    fun isVersion(value: String): Boolean = VERSION.matches(value)

    private const val WATCH_FEATURE = "android.hardware.type.watch"
    private val APP_ID = Regex("[a-z0-9][a-z0-9-]{0,62}")
    const val APP_ID_RULE =
      "an app id is 1-63 lowercase letters, digits and dashes, starting with a letter or digit"

    private val JSON = Json {
      prettyPrint = true
      encodeDefaults = true
      ignoreUnknownKeys = true
    }

    fun isAppId(value: String): Boolean = APP_ID.matches(value)

    internal data class ApkInfo(val packageName: String, val watch: Boolean)

    /**
     * The facts the registry needs from an APK, or null when it is not one. `watch` is the
     * manifest's string pool naming `android.hardware.type.watch`, which a Wear app's required
     * `<uses-feature>` puts there.
     */
    internal fun inspectApk(apk: File): ApkInfo? = runCatching {
      ZipFile(apk).use { zip ->
        val manifest = zip.getEntry("AndroidManifest.xml") ?: return null
        val hasDex =
          zip.entries().asSequence().any {
            !it.isDirectory && it.name.startsWith("classes") && it.name.endsWith(".dex")
          }
        // Read with a cap: the entry's declared size can lie, and a highly compressed manifest
        // would
        // otherwise inflate into this process's heap.
        val bytes = zip.getInputStream(manifest).use { it.readNBytes(MAX_MANIFEST_BYTES + 1) }
        if (bytes.size > MAX_MANIFEST_BYTES) return null
        if (!ApkManifest.isBinaryXml(bytes)) return null
        // A Watch Face Format face has no code: it runs on the DWF runtime instead.
        if (!hasDex && !isWatchFaceFormat(zip, bytes)) return null
        val pkg = ApkManifest.readBinaryXmlPackageName(bytes)?.takeIf { it.isNotBlank() }
        ApkInfo(
          packageName = pkg ?: return null,
          watch = ApkManifest.binaryXmlContainsString(bytes, WATCH_FEATURE),
        )
      }
    }
      .getOrNull()

    private const val WATCH_FACE_FORMAT_PROPERTY = "com.google.wear.watchface.format.version"

    /** The frameworks [frameworkOf] names, in the order the index offers them. */
    val FRAMEWORKS: List<String> =
      listOf("compose", "views", "flutter", "react-native", "unity", "watch-face")

    /**
     * The UI framework an APK is built with, from its file names alone: `flutter` (it carries
     * Flutter's engine), `react-native` (React Native's or Hermes's library, or a JS bundle),
     * `unity`, `watch-face` (a Watch Face Format face, no code), `compose` (Compose's runtime
     * version marker), else `views`. Null when it cannot be read as a zip.
     */
    internal fun frameworkOf(apk: File): String? = runCatching {
      ZipFile(apk).use { zip ->
        val names = zip.entries().asSequence().filter { !it.isDirectory }.map { it.name }.toList()
        fun lib(name: String) = names.any { it.startsWith("lib/") && it.endsWith("/$name") }
        when {
          lib("libflutter.so") -> "flutter"
          lib("libreactnativejni.so") ||
            lib("libhermes.so") ||
            "assets/index.android.bundle" in names -> "react-native"
          lib("libunity.so") -> "unity"
          names.none { it.startsWith("classes") && it.endsWith(".dex") } &&
            "res/raw/watchface.xml" in names -> "watch-face"
          names.any {
            it.startsWith("META-INF/androidx.compose.runtime_runtime") && it.endsWith(".version")
          } -> "compose"
          else -> "views"
        }
      }
    }
      .getOrNull()

    /**
     * Whether [apk] has no activity a launcher starts, no Car App Library service and no tile: a
     * media app for a car's own player, say, or complications, which another app shows.
     */
    fun hasNoScreen(apk: File): Boolean = runCatching {
      ZipFile(apk).use { zip ->
        val manifest = zip.getInputStream(zip.getEntry("AndroidManifest.xml")).readBytes()
        SCREENS.none { ApkManifest.binaryXmlContainsString(manifest, it) }
      }
    }
      .getOrDefault(false)

    private val SCREENS =
      listOf(
        "android.intent.category.LAUNCHER",
        "android.intent.category.LEANBACK_LAUNCHER",
        "android.intent.category.HOME",
        "androidx.car.app.CarAppService",
        "androidx.wear.tiles.action.BIND_TILE_PROVIDER",
      )

    /** Whether [apk] is only resources, as a Watch Face Format face is. */
    fun hasNoCode(apk: File): Boolean = runCatching {
      ZipFile(apk).use { it.getEntry("classes.dex") == null }
    }
      .getOrDefault(false)

    /**
     * Whether the APK is a Watch Face Format face: its manifest names the format's version
     * property, or it carries `res/raw/watchface.xml`. Such a face is resources only.
     */
    private fun isWatchFaceFormat(zip: ZipFile, manifest: ByteArray): Boolean =
      ApkManifest.binaryXmlContainsString(manifest, WATCH_FACE_FORMAT_PROPERTY) ||
        zip.getEntry("res/raw/watchface.xml") != null

    /** [file]'s SHA-256 in lowercase hex, read through a small buffer. */
    internal fun sha256(file: File): String {
      val md = MessageDigest.getInstance("SHA-256")
      file.inputStream().use { input ->
        val buf = ByteArray(64 * 1024)
        while (true) {
          val r = input.read(buf)
          if (r <= 0) break
          md.update(buf, 0, r)
        }
      }
      return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun writeAtomically(target: File, text: String) {
      val temp = Files.createTempFile(target.parentFile.toPath(), ".write-", ".tmp").toFile()
      temp.writeText(text)
      move(temp, target)
    }

    private fun move(source: File, target: File) {
      try {
        Files.move(
          source.toPath(),
          target.toPath(),
          StandardCopyOption.ATOMIC_MOVE,
          StandardCopyOption.REPLACE_EXISTING,
        )
      } catch (_: AtomicMoveNotSupportedException) {
        Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
      }
    }
  }
}
