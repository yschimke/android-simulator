package ee.schimke.composeai.simulator.service

import java.io.File

/**
 * What `simulator-service` runs with, read once from its environment (`SIM_*`). Secrets are read
 * the Docker-secret way too (`NAME_FILE`, [readSecret]) so a deployment can keep them out of the
 * process's environment, which a same-user child could otherwise read.
 *
 * It fails closed: no admin token, an unparseable setting, or a sandbox that cannot run here is an
 * error at startup, never a quietly weaker service. Running apps unsandboxed takes two settings,
 * `SIM_SANDBOX=none` and `SIM_ALLOW_UNSANDBOXED=1`, for a host whose every app its operator built.
 */
data class SimulatorServiceConfig(
  /**
   * `sim-run`'s socket: for the web service, run simulators there instead of in this process; for
   * `simulator-service runner`, where to listen.
   */
  val runnerSocket: File?,
  val host: String,
  val port: Int,
  /** The registry (`apps/`), the simulators' state (`state/`) and the embed key. */
  val stateDir: File,
  /** The operator's token, on every `/admin/simulator/…` route. */
  val adminToken: String,
  /** The android-simulator distribution; null finds it as the launcher does. */
  val simulatorHome: File?,
  /** Run every simulator JVM in bubblewrap; false only with [allowUnsandboxed]. */
  val sandboxed: Boolean,
  /** The apps' network: null is none at all; otherwise the jail's proxy, to these hosts. */
  val allowHosts: Set<String>?,
  val maxSessions: Int?,
  val memoryBudgetMb: Long?,
  val maxHeap: String?,
  /** Robolectric's provisioned `android-all` directory, which a jail cannot download into. */
  val robolectricDepsDir: File?,
  /**
   * `SIM_EGRESS_PROXY`: an HTTP proxy's Unix socket through which an app with `allowHosts` reaches
   * those hosts. For `sim-run` in a guest with no network card, the socket its bridge to the host's
   * egress proxy listens on. Null: `allowHosts` changes nothing.
   */
  val egressProxy: File? = null,
  /**
   * `SIM_EGRESS_GRANTS`: a directory the host's egress proxy also reads, where sim-web writes each
   * host an operator allows in a session of an app with `hostApproval` ([SimulatorEgressGrants]).
   * Null: such a host reaches no further than the egress proxy's own `SIM_EGRESS_HOSTS`.
   */
  val egressGrants: File? = null,
  /**
   * `SIM_DWF_RUNTIME_APK`: Google's `DeclarativeWatchFaceRuntime.apk`, the operator's own copy
   * (from a Wear OS emulator; it is never downloaded or uploaded). A watch app that is a Watch Face
   * Format face then runs on it, as `android-simulator --dwf-runtime`. Null runs a face as it is.
   */
  val dwfRuntimeApk: File? = null,
  /** `SIM_APKSIM_HOME`: an Android CLI's `$HOME` with its apksim, to offer as a backend. */
  val apksimHome: File? = null,
  /** `SIM_AGLOSE_APKSIM`: an installed build of aglose's apksim, to offer as a backend. */
  val agloseApksim: File? = null,
  /**
   * `SIM_DEFAULT_BACKEND`: what runs a session that names no backend, of an app that names none
   * ([SimulatorAppConfig.backend]). Null is the simulator.
   */
  val defaultBackend: String? = null,
  /**
   * Whether the service is behind a proxy it trusts to append the visitor's address to
   * `X-Forwarded-For` (the edge Caddy): per-address limits then key on the visitor, not the proxy.
   */
  val trustForwarded: Boolean,
  /** GitHub sign-in, for apps whose access is `signed-in`; null admits only the operator. */
  val github: SimGithubAuthConfig?,
  /**
   * `SIM_SIGN_IN_TOKEN` (or `_FILE`): sign-in for a self-hosted service with no GitHub App
   * ([SimTokenAuth]). Whoever holds it runs the `signed-in` apps, as a member. Never with [github].
   */
  val signInToken: String? = null,
  /**
   * `SIM_RELEASE_REFRESH_MINUTES`: how often apps with a release source are brought up to their
   * repository's releases. 0 fetches at start, when a config changes and when the operator asks.
   */
  val releaseRefreshMinutes: Long = DEFAULT_RELEASE_REFRESH_MINUTES,
  /** `SIM_PUBLIC_URL`: public origin (`https://sim.coo.ee`), also used as the OIDC audience. */
  val publicUrl: String? = null,
  /** `SIM_GITHUB_APP_ID`: GitHub App ID for live repository permission & PR head SHA checks. */
  val githubAppId: String? = null,
  /** `SIM_GITHUB_APP_PRIVATE_KEY` (or `_FILE`): GitHub App RSA private key PEM. */
  val githubAppPrivateKeyPem: String? = null,
  /** `SIM_GITHUB_WEBHOOK_SECRET` (or `_FILE`): HMAC-SHA256 secret for `POST /github/webhook`. */
  val githubWebhookSecret: String? = null,
  /**
   * `SIM_ALLOWED_PUBLISH_WORKFLOWS`: comma-separated allowed reusable `job_workflow_ref` prefixes.
   */
  val allowedPublishWorkflows: List<String> = GithubOidcVerifier.DEFAULT_REUSABLE_WORKFLOW_PREFIXES,
  /**
   * `SIM_GUESTS=on`: any GitHub account sign-in does not otherwise admit signs in as a guest, with
   * the `SIM_GUEST_*` limits. Null (`off`, the default): only members sign in.
   */
  val guests: SimulatorGuestPolicy? = null,
  /**
   * `SIM_STARTUP_SHOT_FILL_MINUTES`: how often an idle host boots the apps with no startup screen
   * on the index yet ([SimulatorStartupShotFiller]). 0 leaves them to visitors' sessions.
   */
  val startupShotFillMinutes: Long = DEFAULT_STARTUP_SHOT_FILL_MINUTES,
  /**
   * `SIM_LOCATION`: default startup location for every simulator session (a city name such as
   * `London`, `lat,lng`, or `none`). Null uses the simulator's default (`Mountain View`).
   */
  val defaultLocation: String? = null,
  /**
   * `SIM_GENAI_URL`: an OpenAI-compatible server's base (`http://nano:8080/v1`), the on-device
   * model every session's apps share ([SimulatorSharedModel]). Null: a prompt no fixture answers
   * fails.
   */
  val genAiUrl: String? = null,
  /**
   * `SIM_HOST_NATIVES_DIR`: host builds of apps' native libraries (AndroidX `sqlite-bundled`'s
   * `sqliteJni`, graphics-path, Ink, …), filled ahead of time by `android-simulator host-natives
   * --dir` for this host's platform. Each simulator reads the builds its APK needs there,
   * read-only, since a jail has no network to download them. Null: an app's native code does not
   * load.
   */
  val hostNativesDir: File? = null,
  /**
   * `SIM_FONTS_DIR`: where Google Fonts are kept for apps ([GoogleFonts]): what Play services'
   * fonts provider serves a Compose or View app, and what a Flutter app's `google_fonts` fetches. A
   * font missing from it is fetched on demand, through [egressProxy] when one is set, whose
   * `SIM_EGRESS_HOSTS` must then name `fonts.googleapis.com` and `fonts.gstatic.com`, and kept.
   * Null: no app has Google Fonts, as offline.
   */
  val fontsDir: File? = null,
  /**
   * `SIM_POOL`: simulator JVMs kept prepared before their app is known, by device id (`phone`,
   * `phone:2,watch:1`), or `none`; one phone and one watch by default. A session of one app on one
   * of those devices starts on one, in about half the time; each waiting JVM holds about 250 MB,
   * outside [memoryBudgetMb].
   */
  val pool: Map<String, Int> = DEFAULT_POOL,
  /**
   * `SIM_KEEP_DATA_DAYS` and `SIM_KEEP_DATA_MB`: how long app data that a signed-in person asked to
   * keep between their sessions lasts unused, and how much is kept in all ([SimulatorKeptData]).
   * Null (0 days) keeps none, and deletes what was kept.
   */
  val keptData: SimulatorKeptData.Policy? = SimulatorKeptData.Policy(),
) {
  override fun toString(): String =
    "SimulatorServiceConfig(host=$host, port=$port, stateDir=$stateDir, " +
      "sandboxed=$sandboxed, network=${allowHosts?.let { "proxy $it" } ?: "none"}, " +
      "egress=${egressProxy ?: "none"}, egressGrants=${egressGrants ?: "none"}, fonts=${fontsDir ?: "none"}, " +
      "signIn=${if (github != null) "github" else if (signInToken != null) "token" else "none"}, guests=${guests ?: "off"}, buildsApp=${githubAppId != null})"

  companion object {
    const val MIN_ADMIN_TOKEN_CHARS = 32
    const val DEFAULT_RELEASE_REFRESH_MINUTES = 30L
    const val DEFAULT_STARTUP_SHOT_FILL_MINUTES = 30L

    /**
     * One phone and one watch JVM prepared: what most sessions run. Other devices are prepared only
     * when `SIM_POOL` names them.
     */
    val DEFAULT_POOL: Map<String, Int> = mapOf("phone" to 1, "watch" to 1)

    /** The devices `SIM_POOL` may name. */
    val POOL_DEVICES: Set<String> = setOf("phone", "watch", "tv", "car", "xr", "glimmer", "quest")

    /** `SIM_POOL`'s value: `none`, or `device[:n]` entries, comma-separated. */
    internal fun pool(raw: String?): Map<String, Int> {
      if (raw == null) return DEFAULT_POOL
      if (raw == "none") return emptyMap()
      return raw
        .split(',')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .associate { entry ->
          val device = entry.substringBefore(':')
          require(device in POOL_DEVICES) {
            "SIM_POOL names devices (${POOL_DEVICES.joinToString()}), not $device"
          }
          val n = if (':' in entry) entry.substringAfter(':').toIntOrNull() else 1
          require(n != null && n in 0..8) { "SIM_POOL's count for $device is 0..8, not $entry" }
          device to n
        }
        .filterValues { it > 0 }
    }

    /** What `sim-run` must never be given: every secret the web service holds. */
    val RUNNER_FORBIDDEN: List<String> =
      listOf(
        "SIM_ADMIN_TOKEN",
        "SIM_SIGN_IN_TOKEN",
        "SIM_GITHUB_CLIENT_SECRET",
        "SIM_GITHUB_COOKIE_SECRET",
        "SIM_GITHUB_APP_PRIVATE_KEY",
        "SIM_GITHUB_WEBHOOK_SECRET",
      )

    /** Reads the configuration; throws [IllegalArgumentException] naming what is wrong. */
    fun fromEnv(
      env: Map<String, String> = System.getenv(),
      defaultStateDir: () -> File = {
        ee.schimke.composeai.io.composeAiCacheDir("simulator-service")
      },
      /**
       * Read for `simulator-service runner` (`sim-run`): no admin token or sign-in, and any secret
       * set is refused, since this is the process that runs app code.
       */
      runner: Boolean = false,
    ): SimulatorServiceConfig {
      fun value(name: String): String? = env[name]?.trim()?.takeIf { it.isNotEmpty() }
      fun secret(name: String): String? = readSecret(name, env)
      fun int(name: String, range: IntRange): Int? =
        value(name)?.let {
          val n = requireNotNull(it.toIntOrNull()) { "$name is a number, not $it" }
          require(n in range) { "$name is ${range.first}..${range.last}, not $n" }
          n
        }

      val runnerSocket = value("SIM_RUNNER_SOCKET")?.let(::File)
      if (runner) {
        requireNotNull(runnerSocket) { "simulator-service runner needs SIM_RUNNER_SOCKET" }
        val secrets = RUNNER_FORBIDDEN.filter {
          env.containsKey(it) || env.containsKey(it + "_FILE")
        }
        require(secrets.isEmpty()) {
          "the runner runs app code and holds no secret; unset ${secrets.joinToString(", ")}"
        }
      }
      val adminToken =
        if (runner) ""
        else
          requireNotNull(secret("SIM_ADMIN_TOKEN")) {
            "SIM_ADMIN_TOKEN (or SIM_ADMIN_TOKEN_FILE) is required: the operator's token"
          }
      require(runner || adminToken.length >= MIN_ADMIN_TOKEN_CHARS) {
        "SIM_ADMIN_TOKEN must be at least $MIN_ADMIN_TOKEN_CHARS characters"
      }
      val sandbox = value("SIM_SANDBOX") ?: "bwrap"
      require(sandbox in setOf("bwrap", "none")) { "SIM_SANDBOX is bwrap or none, not $sandbox" }
      if (sandbox == "none") {
        require(value("SIM_ALLOW_UNSANDBOXED") == "1") {
          "SIM_SANDBOX=none runs every app's code as this service's user: set " +
            "SIM_ALLOW_UNSANDBOXED=1 too, and only where the operator built every app"
        }
      }
      val network = value("SIM_NETWORK") ?: "none"
      require(network in setOf("none", "proxy")) { "SIM_NETWORK is none or proxy, not $network" }
      val allowHosts =
        value("SIM_ALLOW_HOSTS")
          ?.split(',')
          ?.map { it.trim().lowercase() }
          ?.filter { it.isNotEmpty() }
          ?.toSet()
          .orEmpty()
      if (network == "proxy") {
        // An empty list would let the proxy reach every public host; say which, or say none.
        require(allowHosts.isNotEmpty()) { "SIM_NETWORK=proxy needs SIM_ALLOW_HOSTS" }
        require(allowHosts.all { HOST.matches(it) }) {
          "SIM_ALLOW_HOSTS are host names, comma-separated"
        }
      } else {
        require(allowHosts.isEmpty()) { "SIM_ALLOW_HOSTS is for SIM_NETWORK=proxy" }
      }
      val clientId = value("SIM_GITHUB_CLIENT_ID")?.takeUnless { runner }
      // `allowlist` (the default): SIM_GITHUB_ALLOWED_USERS / _ORGS, and SIM_GITHUB_REPOSITORY is
      // not consulted. `repository`: access to SIM_GITHUB_REPOSITORY, and the lists, when set,
      // as well.
      val access = value("SIM_GITHUB_ACCESS") ?: "allowlist"
      require(access in setOf("allowlist", "repository")) {
        "SIM_GITHUB_ACCESS is allowlist or repository, not $access"
      }
      val github = clientId?.let {
        SimGithubAuthConfig(
          clientId = it,
          clientSecret =
            requireNotNull(secret("SIM_GITHUB_CLIENT_SECRET")) {
              "SIM_GITHUB_CLIENT_ID needs SIM_GITHUB_CLIENT_SECRET (or _FILE)"
            },
          cookieSecret =
            requireNotNull(secret("SIM_GITHUB_COOKIE_SECRET")) {
              "SIM_GITHUB_CLIENT_ID needs SIM_GITHUB_COOKIE_SECRET (or _FILE), this service's " +
                "own: never another host's"
            },
          publicUrl =
            requireNotNull(value("SIM_PUBLIC_URL")) {
              "SIM_GITHUB_CLIENT_ID needs SIM_PUBLIC_URL, where GitHub returns to"
            },
          allowedUsers = list(value("SIM_GITHUB_ALLOWED_USERS")),
          allowedOrgs = list(value("SIM_GITHUB_ALLOWED_ORGS")),
          repository =
            if (access == "repository")
              requireNotNull(value("SIM_GITHUB_REPOSITORY")) {
                "SIM_GITHUB_ACCESS=repository needs SIM_GITHUB_REPOSITORY"
              }
            else null,
        )
      }
      val signInToken = if (runner) null else secret("SIM_SIGN_IN_TOKEN")
      if (signInToken != null) {
        require(github == null) {
          "SIM_SIGN_IN_TOKEN is for a service with no GitHub sign-in; unset it or " +
            "SIM_GITHUB_CLIENT_ID"
        }
        require(signInToken.length >= MIN_ADMIN_TOKEN_CHARS) {
          "SIM_SIGN_IN_TOKEN must be at least $MIN_ADMIN_TOKEN_CHARS characters"
        }
        // It is handed to everyone who may run an app: the operator's would hand them /admin too.
        require(signInToken != adminToken) {
          "SIM_SIGN_IN_TOKEN is shared with visitors: it must not be SIM_ADMIN_TOKEN"
        }
      }
      val publicUrl = value("SIM_PUBLIC_URL")?.takeUnless { runner }
      val githubAppId = value("SIM_GITHUB_APP_ID")?.takeUnless { runner }
      val githubAppPrivateKeyPem =
        if (runner) null
        else
          githubAppId?.let {
            requireNotNull(secret("SIM_GITHUB_APP_PRIVATE_KEY")) {
              "SIM_GITHUB_APP_ID needs SIM_GITHUB_APP_PRIVATE_KEY (or _FILE)"
            }
          }
      val githubWebhookSecret = if (runner) null else secret("SIM_GITHUB_WEBHOOK_SECRET")
      val allowedPublishWorkflows =
        value("SIM_ALLOWED_PUBLISH_WORKFLOWS")
          ?.split(',')
          ?.map { it.trim() }
          ?.filter { it.isNotEmpty() }
          ?.takeIf { it.isNotEmpty() } ?: GithubOidcVerifier.DEFAULT_REUSABLE_WORKFLOW_PREFIXES
      val guestsSetting = value("SIM_GUESTS") ?: "off"
      require(guestsSetting in setOf("on", "off")) { "SIM_GUESTS is on or off, not $guestsSetting" }
      val guests =
        if (runner || guestsSetting == "off") null
        else {
          requireNotNull(github) { "SIM_GUESTS=on needs GitHub sign-in (SIM_GITHUB_CLIENT_ID)" }
          val defaults = SimulatorGuestPolicy()
          SimulatorGuestPolicy(
            maxUsers = int("SIM_GUEST_MAX_USERS", 1..99) ?: defaults.maxUsers,
            sessionMinutes =
              int("SIM_GUEST_SESSION_MINUTES", 1..SimulatorAppConfig.MAX_SESSION_MINUTES)
                ?: defaults.sessionMinutes,
            startsPerHour = int("SIM_GUEST_STARTS_PER_HOUR", 1..999) ?: defaults.startsPerHour,
            minAccountAgeDays =
              int("SIM_GUEST_MIN_ACCOUNT_DAYS", 0..3650) ?: defaults.minAccountAgeDays,
          )
        }
      return SimulatorServiceConfig(
        runnerSocket = runnerSocket,
        host = value("SIM_HOST") ?: "0.0.0.0",
        port = int("SIM_PORT", 1..65535) ?: 8080,
        stateDir = value("SIM_STATE_DIR")?.let(::File) ?: defaultStateDir(),
        adminToken = adminToken,
        simulatorHome = value("SIM_SIMULATOR_HOME")?.let(::File),
        sandboxed = sandbox == "bwrap",
        allowHosts = if (network == "proxy") allowHosts else null,
        maxSessions = int("SIM_MAX_SESSIONS", 1..99),
        memoryBudgetMb =
          value("SIM_MEMORY_BUDGET_MB")?.let {
            val mb = requireNotNull(it.toLongOrNull()) { "SIM_MEMORY_BUDGET_MB is a number" }
            require(mb >= 512) { "SIM_MEMORY_BUDGET_MB is at least 512" }
            mb
          },
        maxHeap = value("SIM_MAX_HEAP"),
        robolectricDepsDir = value("SIM_ROBOLECTRIC_DEPS_DIR")?.let(::File),
        genAiUrl =
          value("SIM_GENAI_URL")
            ?.takeUnless { runner }
            ?.also {
              require(Regex("https?://[^\\s?#]+").matches(it)) { "SIM_GENAI_URL is an http(s) URL" }
            },
        hostNativesDir =
          value("SIM_HOST_NATIVES_DIR")?.let {
            require(it.startsWith("/")) { "SIM_HOST_NATIVES_DIR is an absolute directory" }
            File(it)
          },
        fontsDir =
          value("SIM_FONTS_DIR")?.let {
            require(it.startsWith("/")) { "SIM_FONTS_DIR is an absolute directory" }
            File(it)
          },
        egressProxy =
          value("SIM_EGRESS_PROXY")?.let {
            require(it.startsWith("/")) { "SIM_EGRESS_PROXY is an absolute socket path" }
            File(it)
          },
        egressGrants =
          value("SIM_EGRESS_GRANTS")?.let {
            require(it.startsWith("/")) { "SIM_EGRESS_GRANTS is an absolute directory" }
            File(it)
          },
        dwfRuntimeApk =
          value("SIM_DWF_RUNTIME_APK")?.let {
            require(it.startsWith("/")) { "SIM_DWF_RUNTIME_APK is an absolute path" }
            File(it).also { apk ->
              require(apk.isFile) { "SIM_DWF_RUNTIME_APK names no file: $it" }
            }
          },
        apksimHome =
          value("SIM_APKSIM_HOME")?.let {
            require(it.startsWith("/")) { "SIM_APKSIM_HOME is an absolute directory" }
            File(it)
          },
        agloseApksim =
          value("SIM_AGLOSE_APKSIM")?.let {
            require(it.startsWith("/")) { "SIM_AGLOSE_APKSIM is an absolute directory" }
            File(it)
          },
        defaultBackend =
          value("SIM_DEFAULT_BACKEND")?.also {
            require(it in SimulatorBackends.DEFAULTS) {
              "SIM_DEFAULT_BACKEND is one of ${SimulatorBackends.DEFAULTS}"
            }
          },
        trustForwarded = value("SIM_TRUST_FORWARDED") == "1",
        github = github,
        signInToken = signInToken,
        releaseRefreshMinutes =
          int("SIM_RELEASE_REFRESH_MINUTES", 0..24 * 60)?.toLong()
            ?: DEFAULT_RELEASE_REFRESH_MINUTES,
        publicUrl = publicUrl,
        githubAppId = githubAppId,
        githubAppPrivateKeyPem = githubAppPrivateKeyPem,
        githubWebhookSecret = githubWebhookSecret,
        allowedPublishWorkflows = allowedPublishWorkflows,
        guests = guests,
        startupShotFillMinutes =
          int("SIM_STARTUP_SHOT_FILL_MINUTES", 0..7 * 24 * 60)?.toLong()
            ?: DEFAULT_STARTUP_SHOT_FILL_MINUTES,
        defaultLocation = value("SIM_LOCATION"),
        pool = pool(value("SIM_POOL")),
        keptData =
          (int("SIM_KEEP_DATA_DAYS", 0..365) ?: SimulatorKeptData.DEFAULT_DAYS)
            .takeIf { it > 0 }
            ?.let { days ->
              val mb = int("SIM_KEEP_DATA_MB", 1..1_048_576) ?: SimulatorKeptData.DEFAULT_MAX_MB
              SimulatorKeptData.Policy(days = days, maxBytes = mb * 1024L * 1024)
            },
      )
    }

    private val HOST = Regex("""[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+""")

    private fun list(raw: String?): Set<String> =
      raw?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty()
  }
}
