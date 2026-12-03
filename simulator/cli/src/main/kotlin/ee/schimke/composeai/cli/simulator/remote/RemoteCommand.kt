package ee.schimke.composeai.cli.simulator.remote

import com.sun.net.httpserver.HttpServer
import ee.schimke.composeai.io.composeAiCacheDir
import java.awt.Desktop
import java.awt.GraphicsEnvironment
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.system.exitProcess
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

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
        "pull" -> pull(rest)
        "local" -> local(rest)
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
    val verifier = B64.encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
    val challenge =
      B64.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
    val code = CompletableFuture<String>()
    val callback = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    callback.createContext("/callback") { exchange ->
      val query =
        exchange.requestURI.rawQuery
          .orEmpty()
          .split('&')
          .mapNotNull { part ->
            val k = part.substringBefore('=', "")
            if (k.isEmpty()) null
            else k to URLDecoder.decode(part.substringAfter('='), Charsets.UTF_8)
          }
          .toMap()
      val got = query["code"]
      val page =
        if (got != null) "Signed in. You can close this tab and return to the terminal."
        else "Sign-in did not complete. Run `android-simulator remote login` again."
      val bytes =
        "<!doctype html><meta charset=utf-8><title>android-simulator</title><p>$page</p>"
          .toByteArray()
      exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
      exchange.responseHeaders.add("Cache-Control", "no-store")
      exchange.sendResponseHeaders(if (got != null) 200 else 400, bytes.size.toLong())
      exchange.responseBody.use { it.write(bytes) }
      if (got != null) code.complete(got)
    }
    callback.start()
    try {
      val start = "$url/auth/cli/start?port=${callback.address.port}&challenge=$challenge"
      System.err.println("Sign in to $url in your browser:\n\n  $start\n")
      if ("--no-browser" !in rest) openBrowser(start)
      val received =
        try {
          code.get(5, TimeUnit.MINUTES)
        } catch (_: TimeoutException) {
          fail("no sign-in came back within 5 minutes; run `android-simulator remote login` again")
        }
      val token = server.exchangeCliCode(received, verifier)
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
    } finally {
      callback.stop(0)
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
        appId == null && !arg.startsWith("-") -> {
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
    private val B64 = Base64.getUrlEncoder().withoutPadding()
    private val VALUE_FLAGS =
      setOf(
        "--server",
        "--admin-token-file",
        "--mode",
        "--version",
        "--device",
        "--transport",
        "-o",
        "--out",
      )
    private val SWITCHES = setOf("--window", "--keep", "--no-browser", "--json")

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
        pull <app> [--device phone|watch] [--version <tag>] [-o <dir>]
                                    download the app's APKs, checked against their SHA-256
        local <app> [--mode …] [--version <tag>] [launch flags…]
                                    download the APKs and run them here, as
                                    android-simulator <phone.apk> [--pair <watch.apk>] would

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
