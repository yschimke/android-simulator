package ee.schimke.composeai.cli.simulator.remote

import ee.schimke.composeai.cli.simulator.aglose.AgloseDesktopData
import ee.schimke.composeai.cli.simulator.aglose.AgloseLaunch
import ee.schimke.composeai.cli.simulator.flagValue
import ee.schimke.composeai.io.composeAiCacheDir
import ee.schimke.composeai.simulator.launch.AppDataArchive
import java.awt.Desktop
import java.awt.GraphicsEnvironment
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.time.Instant
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * `android-simulator remote …`: apps on a deployed simulator service (sim.coo.ee), run there and
 * driven from here, or downloaded and run on this machine.
 *
 * [launchLocal] runs `android-simulator` itself with the downloaded APKs, for `remote local`.
 */
internal class RemoteCommand(
  private val args: List<String>,
  private val env: Map<String, String> = System.getenv(),
  private val credentials: RemoteCredentials = RemoteCredentials(),
  private val launchLocal: (List<String>) -> Unit,
) {

  fun run() {
    val verb = args.firstOrNull()
    val rest = args.drop(1)
    if (verb == null || verb == "--help" || verb == "-h" || "--help" in rest || "-h" in rest) {
      println(USAGE)
      return
    }
    try {
      when (verb) {
        "login" -> login(rest)
        "logout" -> logout(rest)
        "whoami" -> whoami(rest)
        "apps" -> apps(rest)
        "run" -> exitProcess(runRemote(rest))
        "adb" -> exitProcess(adb(rest))
        "pull" -> pull(rest)
        "local" -> local(rest)
        "handoff" -> exitProcess(handoff(rest))
        "attach" -> exitProcess(attach(rest))
        else -> fail("unknown remote command: $verb\n\n$USAGE")
      }
    } catch (e: RemoteServer.RemoteException) {
      fail(explain(e))
    } catch (e: IllegalArgumentException) {
      fail(e.message ?: "invalid arguments")
    } catch (e: java.io.IOException) {
      fail("${e.message ?: e.javaClass.simpleName}")
    }
  }

  // --- Who and where -------------------------------------------------------------------------

  /** The server these arguments name: `--server`, `ANDROID_SIMULATOR_SERVER`, the default. */
  fun serverUrl(rest: List<String>): String =
    RemoteServer.normalizeUrl(
      rest.option("--server")
        ?: env["ANDROID_SIMULATOR_SERVER"]?.takeIf { it.isNotBlank() }
        ?: credentials.defaultServer()
        ?: RemoteServer.DEFAULT_SERVER,
    )

  /**
   * How to sign requests to [server]: the operator's token (`--admin-token-file`,
   * `ANDROID_SIMULATOR_ADMIN_TOKEN`), a token (`ANDROID_SIMULATOR_TOKEN`), `remote login`'s, or
   * none.
   */
  fun auth(server: String, rest: List<String>): RemoteAuth {
    rest.option("--admin-token-file")?.let { path ->
      val token = File(path).readText().trim()
      require(token.isNotEmpty()) { "--admin-token-file $path is empty" }
      return RemoteAuth.Operator(token)
    }
    env["ANDROID_SIMULATOR_ADMIN_TOKEN"]
      ?.trim()
      ?.takeIf { it.isNotEmpty() }
      ?.let {
        return RemoteAuth.Operator(it)
      }
    env["ANDROID_SIMULATOR_TOKEN"]
      ?.trim()
      ?.takeIf { it.isNotEmpty() }
      ?.let {
        return RemoteAuth.Bearer(it, login = null)
      }
    val stored = credentials.entry(server) ?: return RemoteAuth.Anonymous
    val expires = stored.expiresAtEpochMillis
    if (expires != null && expires <= System.currentTimeMillis()) {
      System.err.println(
        "[remote] the sign-in for $server expired; run: android-simulator remote login" +
          serverFlag(server),
      )
      return RemoteAuth.Anonymous
    }
    return RemoteAuth.Bearer(stored.token, stored.login)
  }

  private fun connect(rest: List<String>): RemoteServer {
    val url = serverUrl(rest)
    return RemoteServer(url, auth(url, rest))
  }

  // --- Verbs ---------------------------------------------------------------------------------

  private fun login(rest: List<String>) {
    val url = serverUrl(rest)
    val server = RemoteServer(url, RemoteAuth.Anonymous)
    BrowserCallback(
        done = "Signed in. You can close this tab and return to the terminal.",
        failed = "Sign-in did not complete. Run `android-simulator remote login` again.",
      )
      .use { callback ->
        val start = "$url/auth/cli/start?port=${callback.port}&challenge=${callback.challenge}"
        System.err.println("Sign in to $url in your browser:\n\n  $start\n")
        if ("--no-browser" !in rest) openBrowser(start)
        val received =
          callback.await()
            ?: fail(
              "no sign-in came back within ${BrowserCallback.WAIT_MINUTES} minutes; run " +
                "`android-simulator remote login` again",
            )
        val token = server.exchangeCliCode(received, callback.verifier)
        val login = token.string("login")
        val expires = token["expiresAtEpochMillis"]?.jsonPrimitive?.longOrNull
        credentials.save(
          url,
          RemoteCredentials.Entry(token.string("token")!!, login, expires),
          makeDefault = true,
        )
        val guest = if (token.bool("guest") == true) " (as a guest)" else ""
        println(
          "Signed in to $url as $login$guest" +
            (expires?.let { " until ${Instant.ofEpochMilli(it)}" } ?: "") +
            "; saved in ${credentials.file}",
        )
      }
  }

  private fun logout(rest: List<String>) {
    val url = serverUrl(rest)
    val had = credentials.remove(url)
    println(if (had) "Signed out of $url" else "Not signed in to $url")
  }

  private fun whoami(rest: List<String>) {
    val server = connect(rest)
    when (val auth = server.auth) {
      is RemoteAuth.Operator -> println("${server.baseUrl}: the operator (admin token)")
      RemoteAuth.Anonymous ->
        println(
          "${server.baseUrl}: not signed in; run android-simulator remote login" +
            serverFlag(server.baseUrl),
        )
      is RemoteAuth.Bearer -> {
        val me = server.whoami()
        val login = me?.string("login")
        if (login == null) {
          fail(
            "${server.baseUrl} does not accept the saved sign-in" +
              (auth.login?.let { " for $it" } ?: "") +
              "; run android-simulator remote login" +
              serverFlag(server.baseUrl),
          )
        }
        println(
          "${server.baseUrl}: $login" + if (me.bool("guest") == true) " (guest)" else "",
        )
      }
    }
  }

  private fun apps(rest: List<String>) {
    val server = connect(rest)
    val apps = server.apps()
    if ("--json" in rest) {
      println(JsonArray(apps).toString())
      return
    }
    if (apps.isEmpty()) {
      println(
        "No apps you can start on ${server.baseUrl}" +
          if (server.auth == RemoteAuth.Anonymous) {
            "; sign in first: android-simulator remote login" + serverFlag(server.baseUrl)
          } else "",
      )
      return
    }
    for (app in apps) {
      val modes = app["modes"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
      val version = app.string("version")
      val download = if (app.bool("downloadable") == true) "  [download]" else ""
      println(
        "${app.string("appId")!!.padEnd(28)} ${modes.joinToString("|").padEnd(20)} " +
          "${version.orEmpty().padEnd(12)}${app.string("label").orEmpty()}$download",
      )
    }
  }

  /** `remote run <app>`: the session behind `--control stdio`. Returns the exit status. */
  fun runRemote(rest: List<String>): Int {
    val parsed = parse(rest)
    val appId = parsed.appId ?: fail("remote run takes an app id\n\n$USAGE")
    val server = connect(rest)
    val bridge =
      RemoteBridge(
        server,
        out = System.out,
        err = System.err,
        window = "--window" in rest,
        keep = "--keep" in rest,
        transport =
          when (val t = rest.option("--transport") ?: "auto") {
            "auto" -> RemoteBridge.Transport.AUTO
            "socket" -> RemoteBridge.Transport.SOCKET
            "rest" -> RemoteBridge.Transport.REST
            else -> fail("--transport is auto, socket or rest, not $t")
          },
      )
    return bridge.run(
      appId,
      rest.option("--mode"),
      rest.option("--version"),
      System.`in`.bufferedReader(Charsets.UTF_8),
    )
  }

  /**
   * `remote adb <app>`: a session there as a device on this machine's adb, once its person allows
   * that one session in the browser. No saved or given credential is used, or would do.
   */
  private fun adb(rest: List<String>): Int {
    val appId = parse(rest).appId ?: fail("remote adb takes an app id\n\n$USAGE")
    val port =
      rest.option("--port")?.let {
        it.toIntOrNull()?.takeIf { p -> p in 1..65535 } ?: fail("--port takes a port, not $it")
      } ?: 0
    if (rest.option("--admin-token-file") != null) {
      fail("remote adb takes no token: you allow each session in the browser")
    }
    val server = RemoteServer(serverUrl(rest), RemoteAuth.Anonymous)
    return RemoteAdb(server, System.out, System.err, { approveAdb(server, appId, rest) })
      .run(
        appId,
        rest.option("--mode"),
        rest.option("--version"),
        port,
        connect = "--no-connect" !in rest,
      )
  }

  private fun approveAdb(
    server: RemoteServer,
    appId: String,
    rest: List<String>,
  ): RemoteServer.AdbApproval {
    if (!server.approvesAdb()) {
      fail(
        "${server.baseUrl} has no page to allow adb on: it runs an older version of the service, " +
          "or has no GitHub sign-in",
      )
    }
    return BrowserCallback(
        done = "Allowed. You can close this tab and return to the terminal.",
        failed = "Not allowed. Run `android-simulator remote adb` again.",
      )
      .use { callback ->
        val page = server.adbApprovalUrl(appId, callback.port, callback.challenge)
        System.err.println(
          "Allow adb to $appId in your browser, if it shows the code " +
            "${BrowserCallback.checkCode(callback.challenge)}:\n\n  $page\n",
        )
        if ("--no-browser" !in rest) openBrowser(page)
        val code =
          callback.await()
            ?: fail("adb was not allowed within ${BrowserCallback.WAIT_MINUTES} minutes")
        RemoteServer.AdbApproval(code, callback.verifier)
      }
  }

  private fun pull(rest: List<String>) {
    val parsed = parse(rest)
    val appId = parsed.appId ?: fail("remote pull takes an app id\n\n$USAGE")
    val server = connect(rest)
    val dir = File(rest.option("-o") ?: rest.option("--out") ?: ".")
    val devices = rest.option("--device")?.let(::listOf) ?: devicesOf(server, appId, mode = null)
    for (device in devices) {
      val apk = server.downloadApk(appId, device, rest.option("--version"), dir)
      println(apk.file.path)
    }
  }

  private fun local(rest: List<String>) {
    val parsed = parse(rest, passThrough = true)
    val appId = parsed.appId ?: fail("remote local takes an app id\n\n$USAGE")
    val server = connect(rest)
    val mode = rest.option("--mode")
    val devices = devicesOf(server, appId, mode)
    val dir =
      File(
        composeAiCacheDir("simulator"),
        "remote/${server.baseUrl.substringAfter("://")
        .replace(Regex("[^A-Za-z0-9.-]"), "_")}",
      )
    val apks = devices.associateWith { device ->
      server.downloadApk(appId, device, rest.option("--version"), dir).also {
        System.err.println(
          "[remote] $appId $device APK" + (it.version?.let { v -> " $v" } ?: "") + ": ${it.file}",
        )
      }
    }
    // A desktop window of a server's app can continue in the browser: it says where from.
    if ("--desktop" in rest && "--no-profile" !in rest) {
      for ((device, apk) in apks) {
        val pkg =
          apk.packageName ?: ee.schimke.composeai.cli.simulator.ApkFormFactor.packageOf(apk.file)
        pkg?.let {
          writeOrigin(
            desktopProfile(it, rest),
            server,
            appId,
            device,
            mode,
            rest.option("--version"),
          )
        }
      }
    }
    // The rest goes to the local launch as it would on the command line.
    val launch = buildList {
      val phone = apks["phone"]
      val watch = apks["watch"]
      when {
        phone != null && watch != null -> {
          add(phone.file.path)
          add("--pair")
          add(watch.file.path)
        }
        else -> add((phone ?: watch)!!.file.path)
      }
      addAll(parsed.passThrough)
    }
    launchLocal(launch)
  }

  /**
   * `remote handoff <link>`: carry on here with a session the web viewer handed over
   * (`android-simulator://handoff?server=…&code=…`, from its "Continue on desktop"). A `stream`
   * joins that same session in a window; a `resume` downloads the app, puts the state it carried
   * (its data, screen and display settings) in the app's desktop profile, and runs it here.
   */
  fun handoff(rest: List<String>): Int {
    val arg =
      parse(rest, passThrough = true).appId
        ?: fail("remote handoff takes the link the web viewer gave\n\n$USAGE")
    val (linkServer, code) = handoffLink(arg)
    val url = RemoteServer.normalizeUrl(linkServer ?: serverUrl(rest))
    if (linkServer != null && !trusted(url, rest)) {
      fail("not continuing a session from $url, a server this machine has not used")
    }
    val server = RemoteServer(url, auth(url, rest))
    val handed = server.redeem(code)
    val appId = handed.string("appId") ?: fail("the handoff names no app")
    return when (handed.string("kind")) {
      "stream" -> {
        val s =
          handed["session"] as? kotlinx.serialization.json.JsonObject
            ?: fail("the handoff carries no session")
        val session =
          RemoteServer.Session(
            id = s.string("sessionId")!!,
            secret = s.string("secret")!!,
            appId = appId,
            mode = s.string("mode").orEmpty(),
            devices =
              s["devices"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
            tier = s.string("tier") ?: "viewer",
            version = s.string("version"),
          )
        System.err.println("[remote] continuing session ${session.id} of $appId from the browser")
        // Kept running when this window closes: the page, or a later visit, may still use it.
        // Its input is the window alone, so nothing here ever reads a line.
        val noInput = java.io.BufferedReader(java.io.PipedReader(java.io.PipedWriter()))
        RemoteBridge(server, System.out, System.err, window = true, keep = true)
          .run(appId, null, null, noInput, attach = session)
      }
      "resume" -> {
        resumeHere(server, appId, handed, rest)
        0
      }
      else -> fail("this version cannot continue a '${handed.string("kind")}' handoff; update it")
    }
  }

  /**
   * `remote attach <link>`: drive a session its person shared ("Share with an agent" on its page)
   * beside them. `-` reads the link from the first line of stdin, which keeps its token off the
   * command line. The link is all it takes: this machine's own sign-in is not sent to its server.
   */
  fun attach(
    rest: List<String>,
    input: java.io.BufferedReader = System.`in`.bufferedReader(Charsets.UTF_8),
    out: java.io.PrintStream = System.out,
  ): Int {
    val arg =
      parse(rest).appId ?: fail("remote attach takes the link the session's page gave\n\n$USAGE")
    val link = if (arg == "-") input.readLine() ?: fail("no link on stdin") else arg
    val (url, id, token) = RemoteServer.agentLink(link)
    val server = RemoteServer(url, RemoteAuth.Anonymous)
    val asked =
      RemoteServer.Session(
        id = id,
        secret = token,
        appId = "",
        mode = "",
        devices = emptyList(),
        tier = "viewer",
        version = null,
        agentName = rest.option("--name") ?: "Agent",
      )
    val status =
      try {
        server.status(asked)
      } catch (e: RemoteServer.RemoteException) {
        if (e.status != 404) throw e
        fail("that session has ended, or the person stopped sharing it; ask them for a new link")
      }
    val session =
      asked.copy(
        appId = status.string("appId").orEmpty(),
        mode = status.string("mode").orEmpty(),
        devices =
          status["devices"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
        tier = status.string("tier") ?: "viewer",
        version = status.string("version"),
      )
    return RemoteBridge(
        server,
        out = out,
        err = System.err,
        window = "--window" in rest,
        keep = true,
      )
      .run(session.appId, null, null, input, attach = session)
  }

  /** A handoff link's server (absent for a bare code) and code. */
  private fun handoffLink(arg: String): Pair<String?, String> {
    if (!arg.startsWith("$HANDOFF_SCHEME://")) return null to arg
    val query =
      URI(arg)
        .rawQuery
        .orEmpty()
        .split('&')
        .filter { '=' in it }
        .associate {
          URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) to
            URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8)
        }
    val code = query["code"] ?: fail("the link has no code: $arg")
    return query["server"] to code
  }

  /**
   * Whether a link may name [url]: the default server, one signed in to, or the one `--server` or
   * the environment names. Any other asks first where there is a screen to ask on, since a resume
   * runs that server's APK on this machine.
   */
  private fun trusted(url: String, rest: List<String>): Boolean {
    val known =
      setOfNotNull(
          RemoteServer.DEFAULT_SERVER,
          credentials.defaultServer(),
          rest.option("--server"),
          env["ANDROID_SIMULATOR_SERVER"],
        )
        .map(RemoteServer::normalizeUrl)
    if (url in known || credentials.entry(url) != null) return true
    if (GraphicsEnvironment.isHeadless()) return false
    return javax.swing.JOptionPane.showConfirmDialog(
      null,
      "Continue a session from $url?\n\nOnly if you just chose \"Continue on desktop\" there: " +
        "running it here runs that server's app on this computer.",
      "Android Simulator",
      javax.swing.JOptionPane.OK_CANCEL_OPTION,
      javax.swing.JOptionPane.WARNING_MESSAGE,
    ) == javax.swing.JOptionPane.OK_OPTION
  }

  /** The handed-over state into each app's desktop profile, then the apps, run here. */
  private fun resumeHere(
    server: RemoteServer,
    appId: String,
    handed: kotlinx.serialization.json.JsonObject,
    rest: List<String>,
  ) {
    val version = handed.string("version")
    val handedDevices =
      handed["devices"]
        ?.jsonArray
        ?.mapNotNull { it as? kotlinx.serialization.json.JsonObject }
        .orEmpty()
    // A desktop window runs one app (--desktop takes no --pair): the phone's of a paired session,
    // otherwise the one device handed over, whichever form factor it is.
    val chosen =
      handedDevices.firstOrNull { it.string("device") == "phone" }
        ?: handedDevices.firstOrNull()
        ?: fail("the handoff carries no device")
    val devices = listOf(chosen)
    handedDevices
      .filter { it !== chosen }
      .forEach {
        System.err.println(
          "[remote] ${it.string("device")} not resumed: a desktop window runs one device",
        )
      }
    val dir = downloadDir(server)
    val apks = devices.associate { d ->
      val device = d.string("device")!!
      device to
        runCatching { server.downloadApk(appId, device, version, dir) }
          .getOrElse {
            fail(
              "could not download $appId's $device APK to run here (${it.message}); " +
                "stream it instead, or sign in: android-simulator remote login" +
                serverFlag(server.baseUrl),
            )
          }
    }
    var backend = emptyList<String>()
    for (d in devices) {
      val device = d.string("device")!!
      val apk = apks.getValue(device)
      val pkg =
        apk.packageName
          ?: ee.schimke.composeai.cli.simulator.ApkFormFactor.packageOf(apk.file)
          ?: fail("could not read the package of ${apk.file}")
      // The profile the launch below uses: --profile <dir> when given, else the app's default.
      if ("--no-profile" in rest)
        fail("resuming here keeps the app's data in a profile; drop --no-profile")
      val data = d.string("data")?.let { Base64.getDecoder().decode(it) }
      val isApksims = data != null && AppDataArchive.layoutOf(data) == AppDataArchive.Layout.APKSIM
      if (isApksims) {
        // Only apksim reads its data, and no other engine may start without it unasked.
        if (device != "phone")
          fail("the $device ran on apksim, whose windows here are phones only; stream it instead")
        if (rest.flagValue("--backend").let { it != null && it != AgloseLaunch.BACKEND })
          fail("the app ran on apksim there, and only that reads its data; drop --backend")
        if (rest.flagValue("--backend") == null) {
          backend = listOf("--backend", AgloseLaunch.BACKEND)
        }
      }
      val profile = AgloseDesktopData.handedOver(desktopProfile(pkg, rest), data)
      profile.dir.mkdirs()
      profile.resumeFile.writeText(
        kotlinx.serialization.json
          .buildJsonObject {
            put("package", pkg)
            d.string("activity")?.let { put("activity", it) }
            d.string("savedState")?.let { put("savedState", it) }
            d.bool("night")?.let { put("night", it) }
            // A JSON number, which [string] does not read.
            (d["fontScale"] as? kotlinx.serialization.json.JsonPrimitive)
              ?.contentOrNull
              ?.toDoubleOrNull()
              ?.let { put("fontScale", it) }
          }
          .toString(),
      )
      writeOrigin(profile, server, appId, device, handed.string("mode"), version)
      System.err.println("[remote] resuming $appId's $device here, from ${server.baseUrl}")
    }
    val apk = apks.getValue(chosen.string("device")!!)
    launchLocal(
      listOf(apk.file.path) +
        parse(rest, passThrough = true).passThrough.filter { it != "--desktop" } +
        backend +
        "--desktop",
    )
  }

  /**
   * The profile a desktop launch with [rest] keeps [pkg]'s data in, as `AndroidSimulatorCommand`
   * chooses it: `--profile <dir>` when given, else the app's default.
   */
  private fun desktopProfile(
    pkg: String,
    rest: List<String>,
  ): ee.schimke.composeai.cli.simulator.desktop.DesktopProfile =
    (rest.indexOf("--profile").takeIf { it >= 0 }?.let { rest.getOrNull(it + 1) }
        ?: rest.firstOrNull { it.startsWith("--profile=") }?.substringAfter('='))
      ?.let { ee.schimke.composeai.cli.simulator.desktop.DesktopProfile(File(it).absoluteFile) }
      ?: ee.schimke.composeai.cli.simulator.desktop.DesktopProfile.defaultFor(pkg)

  private fun writeOrigin(
    profile: ee.schimke.composeai.cli.simulator.desktop.DesktopProfile,
    server: RemoteServer,
    appId: String,
    device: String,
    mode: String?,
    version: String?,
  ) {
    profile.dir.mkdirs()
    profile.originFile.writeText(
      kotlinx.serialization.json
        .buildJsonObject {
          put("server", server.baseUrl)
          put("appId", appId)
          put("device", device)
          mode?.let { put("mode", it) }
          version?.let { put("version", it) }
        }
        .toString(),
    )
  }

  private fun downloadDir(server: RemoteServer) =
    File(
      composeAiCacheDir("simulator"),
      "remote/${server.baseUrl.substringAfter("://").replace(Regex("[^A-Za-z0-9.-]"), "_")}",
    )

  /** A local launch of [apks]: the phone's, paired with the watch's where there are both. */
  private fun launchArgs(apks: Map<String, RemoteServer.Apk>, rest: List<String>): List<String> =
    buildList {
      val phone = apks["phone"]
      val watch = apks["watch"]
      when {
        phone != null && watch != null -> {
          add(phone.file.path)
          add("--pair")
          add(watch.file.path)
        }
        else -> add((phone ?: watch)!!.file.path)
      }
      addAll(parse(rest, passThrough = true).passThrough.filter { it != "--desktop" })
    }

  /** The devices [mode] (or the app's first mode) of [appId] runs on. */
  private fun devicesOf(server: RemoteServer, appId: String, mode: String?): List<String> {
    val app =
      server.apps().firstOrNull { it.string("appId") == appId }
        ?: fail("no app '$appId' you can start on ${server.baseUrl}")
    val modes = app["modes"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
    if (app.bool("downloadable") != true) {
      fail(
        "$appId cannot be downloaded from ${server.baseUrl}: its operator has not allowed it " +
          "(the app's config \"download\": true). Run it there instead: " +
          "android-simulator remote run $appId",
      )
    }
    val chosen = mode ?: modes.firstOrNull() ?: fail("$appId has no APK")
    if (chosen !in modes) fail("$appId runs as ${modes.joinToString(", ")}, not $chosen")
    return if (chosen == "paired") listOf("phone", "watch") else listOf(chosen)
  }

  private class Parsed(val appId: String?, val passThrough: List<String>)

  /**
   * The app id (the first bare argument), and everything that is not one of `remote`'s own flags:
   * `local`'s launch flags, an error anywhere else. For `run`, `--control stdio` and `--headless`,
   * which a harness adds to every launch, are what it is already, and are dropped.
   */
  private fun parse(rest: List<String>, passThrough: Boolean = false): Parsed {
    var appId: String? = null
    val others = mutableListOf<String>()
    var i = 0
    while (i < rest.size) {
      val arg = rest[i]
      when {
        arg in VALUE_FLAGS -> i += 2
        arg.substringBefore('=') in VALUE_FLAGS -> i++
        arg in SWITCHES -> i++
        // `remote run` is the control channel already; a local launch takes them as they are.
        !passThrough && (arg == "--headless" || arg.startsWith("--control=")) -> i++
        !passThrough && arg == "--control" -> i += 2
        // A bare `-` is stdin, where `attach` reads its link.
        appId == null && (arg == "-" || !arg.startsWith("-")) -> {
          appId = arg
          i++
        }
        else -> {
          others += arg
          i++
        }
      }
    }
    if (!passThrough && others.isNotEmpty()) {
      fail("unknown argument${if (others.size > 1) "s" else ""}: ${others.joinToString(" ")}")
    }
    return Parsed(appId, others)
  }

  private fun explain(e: RemoteServer.RemoteException): String =
    when (e.code) {
      "simulator_sign_in_required",
      "unauthorized" -> "${e.message}\nSign in first: android-simulator remote login"
      "simulator_busy" -> "${e.message}\nThe server is full; try again in a minute."
      else -> e.message ?: e.code
    }

  private fun serverFlag(server: String) =
    if (server == RemoteServer.DEFAULT_SERVER) "" else " --server $server"

  private fun openBrowser(url: String) {
    val opened = runCatching {
      if (
        !GraphicsEnvironment.isHeadless() &&
          Desktop.isDesktopSupported() &&
          Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)
      ) {
        Desktop.getDesktop().browse(URI(url))
        true
      } else {
        val os = System.getProperty("os.name").orEmpty()
        val command =
          when {
            os.startsWith("Mac") -> listOf("open", url)
            os.startsWith("Windows") -> listOf("rundll32", "url.dll,FileProtocolHandler", url)
            else -> listOf("xdg-open", url)
          }
        ProcessBuilder(command).redirectErrorStream(true).start().waitFor(5, TimeUnit.SECONDS)
      }
    }
    if (opened.getOrNull() != true) System.err.println("(open that URL yourself)")
  }

  private fun fail(message: String): Nothing {
    System.err.println("android-simulator remote: $message")
    exitProcess(1)
  }

  companion object {
    /**
     * The URL scheme the web viewer opens the desktop app with: `android-simulator://handoff?…`.
     */
    const val HANDOFF_SCHEME = "android-simulator"
    private val VALUE_FLAGS =
      setOf(
        "--server",
        "--admin-token-file",
        "--mode",
        "--version",
        "--device",
        "--name",
        "--transport",
        "--port",
        "-o",
        "--out",
      )
    private val SWITCHES = setOf("--window", "--keep", "--no-browser", "--no-connect", "--json")

    val USAGE =
      """
      Usage: android-simulator remote <command> [--server <url>] ...

      Apps on a deployed simulator service (default ${RemoteServer.DEFAULT_SERVER}), run there and
      driven from here, or downloaded and run on this machine.

        login [--no-browser]        sign in through the browser; saves a token for a week
        logout                      forget this server's token
        whoami                      who the server takes you for
        apps [--json]               the apps you may start ([download]: and download)
        run <app> [--mode phone|watch|paired] [--version <tag>] [--window] [--keep]
            [--transport auto|socket|rest]
                                    start a session there and speak `--control stdio` to it:
                                    commands on stdin, replies and events on stdout, as a local
                                    launch. --window shows its screens and takes input; --keep
                                    leaves it running at the end. --transport rest skips the
                                    WebSocket (no events; a proxy that drops upgrades falls back
                                    to it by itself). Also: android-simulator start
                                    --server <url> <app> [--mode …], then cmd / events / stop.
        adb <app> [--mode phone|watch] [--version <tag>] [--port <n>] [--no-connect]
            [--no-browser]
                                    start a session there as an adb device and `adb connect` to
                                    it: adb, scrcpy, Maestro and Android Studio use it as any
                                    device, by the serial printed on stdout. Ctrl-C ends it. You
                                    allow each session in the browser, signed in with a GitHub
                                    account that the app's config names in "adbUsers"; the
                                    credentials below are not used.
        pull <app> [--device phone|watch] [--version <tag>] [-o <dir>]
                                    download the app's APKs, checked against their SHA-256
        local <app> [--mode …] [--version <tag>] [launch flags…]
                                    download the APKs and run them here, as
                                    android-simulator <phone.apk> [--pair <watch.apk>] would
        handoff <link>              continue a session the web viewer handed over ("Continue on
                                    desktop"): android-simulator://handoff?server=…&code=…;
                                    streamed in a window, or resumed here from its state
        attach <link|-> [--name <what to call you>] [--window]
                                    join a session its person shared with "Share with an agent"
                                    (https://<server>/agent#…) and drive it beside them, as `run`
                                    does; what they do arrives as `input` events. The end of
                                    stdin leaves it running. `-` reads the link from stdin.

      Credentials, first match wins: --admin-token-file <file> or ANDROID_SIMULATOR_ADMIN_TOKEN
      (the operator), ANDROID_SIMULATOR_TOKEN (a token from login), then the one `remote login`
      saved for that server. ANDROID_SIMULATOR_SERVER sets the server.
      """
        .trimIndent()
  }
}

private fun List<String>.option(flag: String): String? {
  for ((i, arg) in withIndex()) {
    if (arg == flag) return getOrNull(i + 1)
    if (arg.startsWith("$flag=")) return arg.substringAfter('=')
  }
  return null
}
