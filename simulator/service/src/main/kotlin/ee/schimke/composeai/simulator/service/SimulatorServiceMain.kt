package ee.schimke.composeai.simulator.service

import ee.schimke.composeai.simulator.launch.AndroidAllProvision
import ee.schimke.composeai.simulator.launch.AppSimulatorDevice
import ee.schimke.composeai.simulator.launch.AppSimulatorLaunch
import ee.schimke.composeai.simulator.launch.AppSimulatorNetwork
import ee.schimke.composeai.simulator.launch.AppSimulatorSandbox
import ee.schimke.composeai.simulator.launch.RobolectricAndroidAll
import ee.schimke.composeai.simulator.launch.sandbox.Bubblewrap
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * `simulator-service`: the Robolectric simulator on its own (`sim.coo.ee`), apart from the preview
 * server. Configured by [SimulatorServiceConfig]; refuses to start rather than run apps less
 * contained than it was told to.
 */
fun main(args: Array<String>) {
  // For an image build: the android-all jar this distribution's Robolectric needs, to bake in.
  if (args.firstOrNull() == "--android-all-name") {
    val home =
      args.getOrNull(1)?.let { java.io.File(it) }
        ?: LauncherSimulatorRuntime.locateHome()
        ?: run {
          System.err.println("simulator-service: no android-simulator distribution")
          exitProcess(2)
        }
    val jars = home.resolve("lib-robolectric").listFiles { f -> f.name.endsWith(".jar") }.orEmpty()
    val sdk = args.getOrNull(2)?.toIntOrNull() ?: AppSimulatorLaunch.DEFAULT_SDK
    val name = RobolectricAndroidAll.fileName(jars.toList(), sdk)
    if (name == null) {
      System.err.println("simulator-service: no Robolectric in $home/lib-robolectric")
      exitProcess(1)
    }
    println(name)
    return
  }
  // The host's egress proxy for a runner with no network: SIM_EGRESS_LISTEN, SIM_EGRESS_HOSTS,
  // and SIM_EGRESS_GRANTS for the hosts operators allowed in sessions.
  if (args.firstOrNull() == "egress") {
    val config =
      try {
        SimulatorEgressConfig.fromEnv()
      } catch (e: IllegalArgumentException) {
        System.err.println("simulator-service egress: ${e.message}")
        exitProcess(2)
      }
    val proxy = serveEgress(config)
    Runtime.getRuntime().addShutdownHook(Thread { proxy.close() })
    Thread.currentThread().join()
    return
  }
  // sim-run: the half that runs app code, with no secret, serving sim-web on SIM_RUNNER_SOCKET.
  if (args.firstOrNull() == "runner") {
    val config =
      try {
        SimulatorServiceConfig.fromEnv(runner = true)
      } catch (e: IllegalArgumentException) {
        System.err.println("simulator-service runner: ${e.message}")
        exitProcess(2)
      }
    val runner =
      try {
        SimulatorRunner(
            SimulatorService.localRuntime(config),
            apkStore = config.stateDir.resolve("runner-apks"),
          )
          .serve(requireNotNull(config.runnerSocket))
      } catch (e: IllegalStateException) {
        System.err.println("simulator-service runner: ${e.message}")
        exitProcess(1)
      }
    Runtime.getRuntime().addShutdownHook(Thread { runner.close() })
    Thread.currentThread().join()
    return
  }
  val config =
    try {
      SimulatorServiceConfig.fromEnv()
    } catch (e: IllegalArgumentException) {
      System.err.println("simulator-service: ${e.message}")
      exitProcess(2)
    }
  val service =
    try {
      SimulatorService.start(config)
    } catch (e: IllegalStateException) {
      System.err.println("simulator-service: ${e.message}")
      exitProcess(1)
    }
  Runtime.getRuntime().addShutdownHook(Thread { service.close() })
  embeddedServer(CIO, port = config.port, host = config.host) { service.install(this) }
    .start(wait = true)
}

/** The service's parts, built from a [SimulatorServiceConfig], and the routes that serve them. */
class SimulatorService
private constructor(
  private val config: SimulatorServiceConfig,
  val simulator: ServeSimulator,
  private val githubAuth: SimGithubAuth?,
  private val tokenAuth: SimTokenAuth?,
  private val builds: SimulatorBuildRegistry,
  private val oidcVerifier: GithubOidcVerifier?,
  private val githubApp: SimulatorGithubClient?,
  /** Whether a build's APKs are converted, so its link boots at once; null for an unknown build. */
  private val buildReady: (String) -> Boolean?,
) : AutoCloseable {

  fun install(application: Application) {
    application.install(WebSockets) {
      // A command is at most MAX_COMMAND_BYTES; nothing a viewer sends is larger.
      maxFrameSize = 8L * 1024 * 1024
    }
    // A request a browser sends on the strength of the session cookie alone is accepted only from a
    // page this service served, and a body it posts only as the JSON a page's own fetch labels:
    // every *.coo.ee page is same-site, so SameSite=Lax alone lets a sibling host start sessions as
    // the visitor. Machine clients (a header credential, or no Origin and no Sec-Fetch-Site) are
    // unaffected.
    application.intercept(ApplicationCallPipeline.Plugins) {
      if (refusesBrowserRequest(call, config.trustForwarded)) {
        call.respondText(
          "refused: a signed-in request from another page",
          ContentType.Text.Plain,
          HttpStatusCode.Forbidden,
        )
        finish()
      }
    }
    application.routing {
      get("/healthz") { call.respondText("ok", ContentType.Text.Plain) }
      githubAuth?.let { auth ->
        get(SimGithubAuth.START_PATH) { with(auth) { handleStart() } }
        get(SimGithubAuth.CALLBACK_PATH) { with(auth) { handleCallback() } }
        get(SimGithubAuth.WHOAMI_PATH) { with(auth) { handleWhoami() } }
        post(SimGithubAuth.LOGOUT_PATH) { with(auth) { handleLogout() } }
        get(SimGithubAuth.CLI_START_PATH) { with(auth) { handleCliStart() } }
        post(SimGithubAuth.CLI_TOKEN_PATH) { with(auth) { handleCliToken() } }
      }
      tokenAuth?.let { auth ->
        get(SimTokenAuth.START_PATH) { with(auth) { handleStart() } }
        post(SimTokenAuth.START_PATH) { with(auth) { handleSignIn() } }
        // Where `android-simulator remote whoami` and the pages' sign-out ask, whatever signs in.
        get(SimGithubAuth.WHOAMI_PATH) { with(auth) { handleWhoami() } }
        post(SimGithubAuth.LOGOUT_PATH) { with(auth) { handleLogout() } }
      }
      val signedIn: (io.ktor.server.application.ApplicationCall) -> SimSignedIn? = { call ->
        githubAuth?.currentSignedIn(call) ?: tokenAuth?.currentSignedIn(call)
      }
      val operatorCheck: (io.ktor.server.application.ApplicationCall) -> Boolean = { call ->
        tokensMatch(config.adminToken, call.request.headers[SIMULATOR_ADMIN_HEADER])
      }
      val signIn =
        when {
          githubAuth != null -> SimulatorSignIn(SimGithubAuth.START_PATH, SimGithubAuth.LOGOUT_PATH)
          tokenAuth != null ->
            SimulatorSignIn(SimTokenAuth.START_PATH, SimGithubAuth.LOGOUT_PATH, label = "Sign in")
          else -> null
        }
      installSimulatorRoutes(
        simulator,
        isOperator = operatorCheck,
        // A signed-in GitHub account, named as the preview server named it; none without sign-in.
        signedInActor = { call -> signedIn(call)?.let { "github:${it.login}" } },
        signedInAccount = { call -> signedIn(call) },
        clientAddress = { call -> clientAddress(call, config.trustForwarded) },
        signIn = signIn,
        // GitHub accounts only: a shared sign-in token names nobody an app's `adbUsers` could.
        adbSignIn =
          githubAuth?.let { auth ->
            SimulatorAdbSignIn(auth::recentlySignedIn, SimGithubAuth.START_PATH)
          },
      )
      installSimulatorBuildRoutes(
        simulator = simulator,
        builds = builds,
        oidcVerifier = oidcVerifier,
        github = githubApp,
        publicUrl = config.publicUrl ?: config.github?.publicUrl,
        webhookSecret = config.githubWebhookSecret,
        isOperator = operatorCheck,
        signedInLogin = { call -> signedIn(call)?.login },
        signedInAccount = { call -> signedIn(call) },
        signIn = signIn,
        buildReady = buildReady,
      )
    }
  }

  override fun close() = simulator.close()

  companion object {
    /**
     * The launcher this process runs simulators with, in the jail it was told to use. Throws
     * [IllegalStateException] when that jail cannot run here: nothing starts unjailed by accident.
     */
    fun localRuntime(
      config: SimulatorServiceConfig,
      onLog: (String) -> Unit = System.err::println,
    ): LauncherSimulatorRuntime {
      val state = config.stateDir.resolve("state")
      val sandbox =
        if (!config.sandboxed) null
        else
          AppSimulatorSandbox(
            Bubblewrap(),
            workDir = state.resolve("jails"),
            network =
              config.allowHosts?.let { AppSimulatorNetwork.Proxy(allowHosts = it) }
                ?: AppSimulatorNetwork.None,
          )
      sandbox?.unavailableReason()?.let {
        throw IllegalStateException(
          "the sandbox cannot run here ($it); refusing to run apps without it",
        )
      }
      if (sandbox == null) {
        onLog("simulator-service: WARNING: apps run UNSANDBOXED (SIM_SANDBOX=none)")
      }
      val home = config.simulatorHome ?: LauncherSimulatorRuntime.locateHome()
      if (home != null) provisionAndroidAll(home, config.robolectricDepsDir, onLog)
      return LauncherSimulatorRuntime(
        home = { config.simulatorHome ?: LauncherSimulatorRuntime.locateHome() },
        stateDir = state,
        appsDir = config.stateDir.resolve("runner-apks"),
        sandbox = sandbox,
        robolectricDepsDir = config.robolectricDepsDir,
        hostNativesDir = config.hostNativesDir,
        fontsDir = config.fontsDir,
        maxHeap = config.maxHeap,
        egress = config.egressProxy,
        dwfRuntime = config.dwfRuntimeApk,
        apksimHome = config.apksimHome,
        agloseApksim = config.agloseApksim,
        defaultLocation = config.defaultLocation,
        poolSizes =
          config.pool.mapKeys { (id, _) -> AppSimulatorDevice.entries.single { it.id == id } },
      )
    }

    /**
     * Robolectric's `android-all` jar for the default API level (about 250 MB), downloaded here on
     * a first start as `android-simulator` does: a jail has no network to fetch it. An image that
     * bakes it in ([depsDir]) downloads nothing. A failure is logged and the service still starts;
     * its status then says what is missing.
     */
    private fun provisionAndroidAll(
      home: java.io.File,
      depsDir: java.io.File?,
      onLog: (String) -> Unit,
    ) {
      val jars =
        home.resolve("lib-robolectric").listFiles { f -> f.name.endsWith(".jar") }.orEmpty()
      if (jars.isEmpty()) return
      try {
        AndroidAllProvision.provision(
          jars.toList(),
          AppSimulatorLaunch.DEFAULT_SDK,
          dir = depsDir?.absoluteFile ?: AndroidAllProvision.defaultDir(),
          log = { onLog("simulator-service: $it") },
        )
      } catch (e: java.io.IOException) {
        onLog("simulator-service: no android-all: ${e.message}")
      }
    }

    fun start(
      config: SimulatorServiceConfig,
      onLog: (String) -> Unit = System.err::println,
    ): SimulatorService {
      val apps = config.stateDir.resolve("apps")
      // With a runner, simulators run in sim-run, as another user: this process never starts one.
      val runtime: SimulatorRuntime =
        config.runnerSocket?.let { RemoteSimulatorRuntime(it, onLog) } ?: localRuntime(config)
      val registry = SimulatorAppRegistry(apps)
      val guests = SimulatorGuests(config.guests, config.stateDir.resolve("guests-off"))
      // Beside the registry, in sim-web's own state: sim-run, which runs app code, never sees it.
      val keptDir = config.stateDir.resolve("kept-data")
      if (config.keptData == null) keptDir.deleteRecursively()
      val sessions =
        SimulatorSessions(
          registry,
          runtime,
          kept = config.keptData?.let { SimulatorKeptData(keptDir, it, onLog = onLog) },
          capacity =
            SimulatorSessions.Capacity(
              maxSessions = config.maxSessions ?: SimulatorSessions.DEFAULT_MAX_SESSIONS,
              memoryBudgetMb = config.memoryBudgetMb ?: SimulatorSessions.defaultMemoryBudgetMb(),
              maxGuestUsers = config.guests?.maxUsers ?: 0,
              guestSessionMinutes = config.guests?.sessionMinutes ?: 5,
            ),
          // Every launch's phases, kept for analysis and to learn each app's progress from.
          timings = SimulatorLaunchTimings(config.stateDir.resolve("sim-launches.jsonl")),
          // No session outlives this process, so neither does a host one allowed.
          sharedModel = config.genAiUrl?.let { SimulatorSharedModel(it) },
          egressGrants = config.egressGrants?.let { SimulatorEgressGrants(it).apply { clear() } },
          defaultBackend = config.defaultBackend,
        )
      val githubApp: SimulatorGithubClient? =
        if (config.githubAppId != null && config.githubAppPrivateKeyPem != null) {
          GithubAppClient(config.githubAppId, config.githubAppPrivateKeyPem)
        } else null
      val publicUrl = config.publicUrl ?: config.github?.publicUrl
      val oidcVerifier = publicUrl?.let { audience ->
        GithubOidcVerifier(
          expectedAudience = audience,
          allowedReusableWorkflowPrefixes = config.allowedPublishWorkflows,
        )
      }
      val builds =
        SimulatorBuildRegistry(
            root = config.stateDir.resolve("sim-builds"),
            github = githubApp,
            onLog = onLog,
          )
          .also { b ->
            b.onBuildExpired = { id -> sessions.closeByAppId("build:$id", "build expired") }
            b.startSweeper()
          }
      // Every registered app's and live build's APKs are converted ahead of any launch, and again
      // after a deploy whose converter changed: a launch then never shows "converting".
      val prewarm =
        SimulatorPrewarm(
            runtime,
            wanted = { registry.currentApkFiles() + builds.liveApkFiles() },
            onLog = onLog,
          )
          .start()
      // Each app's startup screen, from the first sessions that boot it, for the index page.
      val startupShots =
        SimulatorStartupShots(config.stateDir.resolve("startup-shots"), onLog = onLog)
      sessions.onStartupFrame = { session, frame ->
        if (!session.appId.startsWith("build:")) {
          startupShots.offer(session.appId, session.version, frame, session.profile(frame.device))
        }
      }
      // And, while nobody else is using the host, from sessions of its own for apps none has had.
      val startupShotFiller =
        config.startupShotFillMinutes
          .takeIf { it > 0 }
          ?.let { minutes ->
            SimulatorStartupShotFiller(
                sessions,
                registry,
                startupShots,
                intervalMillis = TimeUnit.MINUTES.toMillis(minutes),
                onLog = onLog,
              )
              .start()
          }
      registry.onApksChanged = {
        prewarm.request()
        startupShotFiller?.request()
      }
      // A new build's link is about to be posted on its PR: its APKs go ahead of any pass.
      builds.onBuildCreated = { id -> prewarm.requestFirst(builds.buildApkFiles(id)) }
      onLog(
        "simulator-service: $config, ${sessions.capacity}; " +
          when (val a = runtime.availability()) {
            SimulatorRuntime.Availability.Ready -> "runtime ready"
            is SimulatorRuntime.Availability.Unavailable -> "runtime unavailable: ${a.reason}"
          },
      )
      val simulator =
        ServeSimulator(
          registry = registry,
          sessions = sessions,
          embedTokens = SimulatorEmbedTokens.fromFile(config.stateDir.resolve("embed-key")),
          releases =
            SimulatorReleaseSync(registry, GithubReleaseHost(), onLog).also {
              it.start(config.releaseRefreshMinutes)
            },
          builds = builds,
          startupShots = startupShots,
          startupShotFiller = startupShotFiller,
          guests = guests,
        )
      return SimulatorService(
        config = config,
        simulator = simulator,
        githubAuth =
          config.github?.let {
            SimGithubAuth(
              it,
              guests = { guests.enabled },
              guestMinAccountAgeDays = config.guests?.minAccountAgeDays ?: 0,
            )
          },
        tokenAuth =
          config.signInToken?.let {
            SimTokenAuth(it, secure = config.publicUrl?.startsWith("https://") == true)
          },
        builds = builds,
        oidcVerifier = oidcVerifier,
        githubApp = githubApp,
        buildReady = { id ->
          builds.buildApkFiles(id).takeIf { it.isNotEmpty() }?.let(prewarm::isReady)
        },
      )
    }
  }
}
