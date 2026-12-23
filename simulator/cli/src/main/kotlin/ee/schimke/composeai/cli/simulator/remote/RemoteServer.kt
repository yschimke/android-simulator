package ee.schimke.composeai.cli.simulator.remote

import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Duration
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * A deployed `simulator-service` (sim.coo.ee): its REST API and session sockets, as the operator
 * (`X-Simulator-Admin-Token`), a signed-in account (`remote login`'s bearer token) or anonymously.
 *
 * Every request goes to [baseUrl] alone and follows no redirect, so no credential is ever sent to
 * another host; https is required but for a server on this machine.
 */
internal class RemoteServer(
  val baseUrl: String,
  val auth: RemoteAuth,
  private val http: HttpClient = defaultHttp(),
  private val userAgent: String = "android-simulator/${cliVersion()}",
) {

  /** The service's refusal: its `code` and `reason`, and the HTTP status. */
  class RemoteException(val status: Int, val code: String, reason: String) :
    IOException("$reason ($code, HTTP $status)")

  /** What a started session returned: its id, capability and devices. */
  data class Session(
    val id: String,
    val secret: String,
    val appId: String,
    val mode: String,
    val devices: List<String>,
    val tier: String,
    val version: String?,
    /** Joined with an agent's link (`remote attach`): what the person there sees it called. */
    val agentName: String? = null,
    /** An adb device ([openAdb]); false from a server that knows none, however it was asked. */
    val adb: Boolean = false,
  )

  /** One adb session allowed in the browser: its one-time code, and what proves who asked. */
  class AdbApproval(val code: String, val verifier: String)

  /** A downloaded APK, checked against the hash the service sent with it. */
  data class Apk(val file: File, val sha256: String, val packageName: String?, val version: String?)

  /** `GET /api/simulator/v1/apps`: the apps this caller may start. */
  fun apps(): List<JsonObject> = getJson("$API/apps").jsonArray.map { it.jsonObject }

  /** `GET /auth/github/whoami`: the signed-in login, or null. */
  fun whoami(): JsonObject? {
    val response = send(request("/auth/github/whoami").GET().build())
    return if (response.statusCode() == 200) parse(response.body()).jsonObject else null
  }

  /** Whether this server has the page adb is allowed on: it then refuses this for its arguments. */
  fun approvesAdb(): Boolean = send(request("/auth/adb").GET().build()).statusCode() == 400

  fun adbApprovalUrl(appId: String, port: Int, challenge: String): String =
    "$baseUrl/auth/adb?app=${segment(appId)}&port=$port&challenge=$challenge"

  fun start(appId: String, mode: String?, version: String?, adb: AdbApproval? = null): Session {
    val body = buildJsonObject {
      mode?.let { put("mode", it) }
      version?.let { put("version", it) }
      adb?.let {
        put("adb", true)
        put(
          "adbApproval",
          buildJsonObject {
            put("code", it.code)
            put("verifier", it.verifier)
          },
        )
      }
    }
    val started =
      postJson("$API/apps/${segment(appId)}/sessions", body.toString(), expect = 201).jsonObject
    return Session(
      id = started.string("sessionId")!!,
      secret = started.string("secret")!!,
      appId = started.string("appId") ?: appId,
      mode = started.string("mode") ?: mode.orEmpty(),
      devices =
        started["devices"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
      tier = started.string("tier") ?: "viewer",
      version = started.string("version"),
      adb = started.string("adbPath") != null,
    )
  }

  fun status(session: Session): JsonObject =
    getJson("$API/sessions/${session.id}", session).jsonObject

  /** One command over REST, answered: `{"type":"result","ok":…,"result"|"error":…}`. */
  fun command(session: Session, command: JsonObject): JsonObject {
    val response =
      send(
        request("$API/sessions/${session.id}/commands", session)
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(command.toString()))
          .build(),
      )
    if (response.statusCode() != 200 && response.statusCode() != 422) throw problem(response)
    return parse(response.body()).jsonObject
  }

  /**
   * `POST …/sessions/{id}/handoff`: a one-time code for this session's other side, `stream` (the
   * same session) or `resume` (its state).
   */
  fun handoff(session: Session, kind: String): JsonObject {
    val response =
      send(
        request("$API/sessions/${session.id}/handoff", session)
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString("""{"kind":"$kind"}"""))
          .build(),
      )
    if (response.statusCode() != 201) throw problem(response)
    return parse(response.body()).jsonObject
  }

  /** `POST …/handoffs/{code}`: what a handoff carries, once; the code is the credential. */
  fun redeem(code: String): JsonObject =
    postJson("$API/handoffs/${segment(code)}", "", expect = 200).jsonObject

  /** `POST …/apps/{appId}/handoffs`: this machine's state of [appId], for a browser to resume. */
  fun uploadResume(appId: String, body: JsonObject): JsonObject =
    postJson("$API/apps/${segment(appId)}/handoffs", body.toString(), expect = 201).jsonObject

  /** The device's current screen, as PNG. */
  fun screenshot(session: Session, device: String): ByteArray {
    val response =
      http.send(
        request("$API/sessions/${session.id}/screenshot?device=${segment(device)}", session)
          .GET()
          .build(),
        HttpResponse.BodyHandlers.ofByteArray(),
      )
    if (response.statusCode() != 200) {
      throw problem(response.statusCode(), response.body().decodeToString())
    }
    return response.body()
  }

  /** Ends the session; a session already gone is not an error. */
  fun end(session: Session) {
    val response = send(request("$API/sessions/${session.id}", session).DELETE().build())
    if (response.statusCode() != 204 && response.statusCode() != 404) throw problem(response)
  }

  /** Opens the session's socket, its capability in a header rather than the URL. */
  fun openSocket(session: Session, listener: WebSocket.Listener): WebSocket =
    openSocket(session, "ws", listener)

  /** Opens a connection to the adb transport of a session [start]ed with `adb`. */
  fun openAdb(session: Session, listener: WebSocket.Listener): WebSocket =
    openSocket(session, "adb", listener)

  private fun openSocket(session: Session, name: String, listener: WebSocket.Listener): WebSocket {
    val ws = baseUrl.replaceFirst("http", "ws") + "$API/sessions/${session.id}/$name"
    return http
      .newWebSocketBuilder()
      .header("User-Agent", userAgent)
      .header(SECRET_HEADER, session.secret)
      .connectTimeout(Duration.ofSeconds(20))
      .buildAsync(URI(ws), listener)
      .get()
  }

  /**
   * Downloads [appId]'s APK for [device] (its release [version], or the current one) into [dir],
   * kept only if its SHA-256 is the one the service sent.
   */
  fun downloadApk(appId: String, device: String, version: String?, dir: File): Apk {
    val query = version?.let { "?version=${segment(it)}" }.orEmpty()
    dir.mkdirs()
    val partial = File.createTempFile("download-", ".apk.part", dir)
    try {
      val response =
        http.send(
          request("$API/apps/${segment(appId)}/apks/${segment(device)}$query").GET().build(),
          HttpResponse.BodyHandlers.ofFile(partial.toPath()),
        )
      if (response.statusCode() != 200) {
        throw problem(response.statusCode(), partial.readText())
      }
      val expected =
        response.headers().firstValue(APK_SHA256_HEADER).orElse(null)?.lowercase()
          ?: throw IOException("the server sent no $APK_SHA256_HEADER for the APK")
      val actual = sha256(partial)
      if (actual != expected) {
        throw IOException("the APK's SHA-256 is $actual, not the $expected the server named")
      }
      val packageName = response.headers().firstValue(APK_PACKAGE_HEADER).orElse(null)
      val tag = response.headers().firstValue(APK_VERSION_HEADER).orElse(null)
      val name = buildString {
        append(appId).append('-').append(device)
        tag?.let { append('-').append(it.replace(Regex("[^A-Za-z0-9._+-]"), "_")) }
        append('-').append(expected.take(12)).append(".apk")
      }
      val target = File(dir, name)
      Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
      return Apk(target, expected, packageName, tag)
    } finally {
      partial.delete()
    }
  }

  /** `remote login`'s last step: the code and the verifier for a token. */
  fun exchangeCliCode(code: String, verifier: String): JsonObject {
    val body = buildJsonObject {
      put("code", code)
      put("verifier", verifier)
    }
    return postJson("/auth/cli/token", body.toString(), expect = 200).jsonObject
  }

  private fun getJson(path: String, session: Session? = null): JsonElement {
    val response = send(request(path, session).GET().build())
    if (response.statusCode() != 200) throw problem(response)
    return parse(response.body())
  }

  private fun postJson(path: String, body: String, expect: Int): JsonElement {
    val response =
      send(
        request(path)
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(body))
          .build(),
      )
    if (response.statusCode() != expect) throw problem(response)
    return parse(response.body())
  }

  private fun request(path: String, session: Session? = null): HttpRequest.Builder =
    HttpRequest.newBuilder(URI(baseUrl + path))
      .timeout(Duration.ofSeconds(120))
      .header("User-Agent", userAgent)
      .header("Accept", "application/json")
      .also { builder ->
        // A session's routes need only its secret; the account's credential goes no further.
        if (session != null) {
          builder.header(SECRET_HEADER, session.secret)
          session.agentName?.let { builder.header(AGENT_NAME_HEADER, headerValue(it)) }
        } else
          when (auth) {
            is RemoteAuth.Operator -> builder.header(ADMIN_HEADER, auth.token)
            is RemoteAuth.Bearer -> builder.header("Authorization", "Bearer ${auth.token}")
            RemoteAuth.Anonymous -> Unit
          }
      }

  private fun send(request: HttpRequest): HttpResponse<String> =
    http.send(request, HttpResponse.BodyHandlers.ofString())

  private fun problem(response: HttpResponse<String>) =
    problem(response.statusCode(), response.body())

  private fun problem(status: Int, body: String): RemoteException {
    val json = runCatching { parse(body) as JsonObject }.getOrNull()
    val code =
      json?.string("code")
        ?: when (status) {
          401 -> "unauthorized"
          403 -> "forbidden"
          404 -> "not_found"
          else -> "http_$status"
        }
    val reason = json?.string("reason") ?: body.take(200).ifBlank { "HTTP $status" }
    return RemoteException(status, code, reason)
  }

  companion object {
    const val DEFAULT_SERVER = "https://sim.coo.ee"
    const val API = "/api/simulator/v1"
    const val SECRET_HEADER = "X-Simulator-Session-Secret"
    const val AGENT_NAME_HEADER = "X-Simulator-Agent-Name"
    const val ADMIN_HEADER = "X-Simulator-Admin-Token"
    const val APK_SHA256_HEADER = "X-Simulator-Apk-Sha256"
    const val APK_PACKAGE_HEADER = "X-Simulator-Apk-Package"
    const val APK_VERSION_HEADER = "X-Simulator-Apk-Version"

    private val json = Json { ignoreUnknownKeys = true }

    fun defaultHttp(): HttpClient =
      HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(20))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    /**
     * `sim.coo.ee`, `https://sim.coo.ee/` → `https://sim.coo.ee`: an origin, https unless it is
     * this machine.
     */
    fun normalizeUrl(raw: String): String {
      val trimmed = raw.trim().trimEnd('/')
      require(trimmed.isNotEmpty()) { "the server is a URL such as $DEFAULT_SERVER" }
      val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
      val uri = runCatching { URI(withScheme) }.getOrNull()
      val scheme = uri?.scheme?.lowercase()
      val host = uri?.host?.lowercase()
      require(uri != null && host != null && (scheme == "https" || scheme == "http")) {
        "not a server URL: $raw"
      }
      require(uri.rawPath.isNullOrEmpty() && uri.rawQuery == null && uri.rawUserInfo == null) {
        "the server is an origin, scheme://host[:port], with no path: $raw"
      }
      require(scheme == "https" || host == "localhost" || host == "127.0.0.1" || host == "[::1]") {
        "the server must use https (plain http only for one on this machine): $raw"
      }
      return "$scheme://$host" + if (uri.port >= 0) ":${uri.port}" else ""
    }

    /** [name] as a header may carry it: printable ASCII. */
    private fun headerValue(name: String) =
      name.map { if (it in ' '..'~') it else '?' }.joinToString("")

    /**
     * An agent's link, `https://<server>/agent#<session>.<token>`, as its server, session and
     * token.
     */
    fun agentLink(link: String): Triple<String, String, String> {
      val match =
        AGENT_LINK.matchEntire(link.trim())
          ?: throw IllegalArgumentException(
            "not a link to a shared session (https://<server>/agent#<session>.<token>); copy it " +
              "from \"Share with an agent\" on the session's page",
          )
      val (server, id, token) = match.destructured
      return Triple(normalizeUrl(server), id, token)
    }

    private val AGENT_LINK = Regex("(https?://[^/#?]+)/agent#([A-Za-z0-9_-]+)\\.([A-Za-z0-9_-]+)")

    fun parse(text: String): JsonElement = json.parseToJsonElement(text)

    fun sha256(file: File): String {
      val digest = MessageDigest.getInstance("SHA-256")
      file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
          val n = input.read(buffer)
          if (n < 0) break
          digest.update(buffer, 0, n)
        }
      }
      return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun segment(value: String) = URLEncoder.encode(value, Charsets.UTF_8)

    fun cliVersion(): String = RemoteServer::class.java.`package`?.implementationVersion ?: "dev"
  }
}

/** How a request to the service says who sends it. */
internal sealed interface RemoteAuth {
  /** The operator's admin token: every app, at the operator tier. */
  data class Operator(val token: String) : RemoteAuth {
    override fun toString() = "Operator(…)"
  }

  /** A signed-in account's token from `remote login`: `signed-in` apps, at the viewer tier. */
  data class Bearer(val token: String, val login: String?) : RemoteAuth {
    override fun toString() = "Bearer($login)"
  }

  data object Anonymous : RemoteAuth
}

/**
 * The servers `remote login` signed in to, and which is the default: `remote.json` in the per-user
 * config directory, readable by its owner alone, since each token runs sessions as them.
 */
internal class RemoteCredentials(val file: File = defaultFile()) {

  data class Entry(val token: String, val login: String?, val expiresAtEpochMillis: Long?)

  fun defaultServer(): String? = read()?.string("default")

  fun entry(server: String): Entry? {
    val obj =
      read()?.get("servers")?.let { it as? JsonObject }?.get(server) as? JsonObject ?: return null
    val token = obj.string("token") ?: return null
    return Entry(token, obj.string("login"), obj["expiresAtEpochMillis"]?.jsonPrimitive?.longOrNull)
  }

  fun save(server: String, entry: Entry, makeDefault: Boolean) {
    val current = read() ?: JsonObject(emptyMap())
    val servers = (current["servers"] as? JsonObject).orEmpty().toMutableMap()
    servers[server] = buildJsonObject {
      put("token", entry.token)
      entry.login?.let { put("login", it) }
      entry.expiresAtEpochMillis?.let { put("expiresAtEpochMillis", it) }
    }
    val default = if (makeDefault) server else current.string("default")
    write(
      JsonObject(
        buildMap {
          default?.let { put("default", JsonPrimitive(it)) }
          put("servers", JsonObject(servers))
        },
      ),
    )
  }

  /** Forgets [server]'s token; whether there was one. */
  fun remove(server: String): Boolean {
    val current = read() ?: return false
    val servers = (current["servers"] as? JsonObject).orEmpty().toMutableMap()
    val had = servers.remove(server) != null
    write(
      JsonObject(
        buildMap {
          current.string("default")?.let { put("default", JsonPrimitive(it)) }
          put("servers", JsonObject(servers))
        },
      ),
    )
    return had
  }

  private fun read(): JsonObject? =
    file
      .takeIf { it.isFile }
      ?.let { runCatching { RemoteServer.parse(it.readText()).jsonObject }.getOrNull() }

  private fun write(value: JsonObject) {
    val dir = file.absoluteFile.parentFile
    dir.mkdirs()
    val temp = File.createTempFile("remote-", ".json", dir)
    runCatching {
      Files.setPosixFilePermissions(temp.toPath(), PosixFilePermissions.fromString("rw-------"))
    }
    temp.writeText(value.toString())
    Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
  }

  companion object {
    /** `$XDG_CONFIG_HOME` (`~/.config`), `~/Library/Application Support` or `%APPDATA%`. */
    fun defaultFile(
      env: Map<String, String> = System.getenv(),
      osName: String = System.getProperty("os.name") ?: "",
      home: String = System.getProperty("user.home") ?: ".",
    ): File {
      val base =
        when {
          osName.startsWith("Mac") -> File(home, "Library/Application Support")
          osName.startsWith("Windows") ->
            env["APPDATA"]?.let(::File) ?: File(home, "AppData/Roaming")
          else ->
            env["XDG_CONFIG_HOME"]?.takeIf { it.isNotEmpty() }?.let(::File) ?: File(home, ".config")
        }
      return File(base, "android-simulator/remote.json")
    }
  }
}

internal fun JsonObject.string(key: String): String? =
  (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

internal fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

internal fun JsonObject?.orEmpty(): Map<String, JsonElement> = this ?: emptyMap()
