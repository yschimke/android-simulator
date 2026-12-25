package ee.schimke.composeai.simulator.service

import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLBuilder
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveStream
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingContext
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Who is signed in: a member (admitted by the lists or the repository), or a guest. */
data class SimSignedIn(
  val login: String,
  val guest: Boolean = false,
  /**
   * What names this account alone, for what outlives its sessions ([SimulatorKeptData]): GitHub's
   * number for it, since a login can be given up and taken by someone else. Null when that is not
   * known: a sign-in from before it was recorded, or a shared token's.
   */
  val id: String? = null,
)

/** What sim.coo.ee's own GitHub sign-in needs: its OAuth App, and who it admits. */
data class SimGithubAuthConfig(
  val clientId: String,
  val clientSecret: String,
  /** This service's own: never another host's. Signs the session and state cookies. */
  val cookieSecret: String,
  /** `https://sim.coo.ee`: where GitHub returns to, and whether the cookies are `__Host-`. */
  val publicUrl: String,
  /** Accounts admitted by name. */
  val allowedUsers: Set<String> = emptySet(),
  /** Organizations whose active members are admitted (asks GitHub for `read:org`). */
  val allowedOrgs: Set<String> = emptySet(),
  /**
   * `owner/name`: when set, an account is admitted only with access to it as well: write on a
   * public repository (where every account can read), any grant on a private one. Asks for no
   * repository scope; GitHub reports the account's own permissions on `GET /repos/{repository}`.
   */
  val repository: String? = null,
) {
  init {
    require(publicUrl.matches(Regex("https?://[A-Za-z0-9.-]+(:[0-9]+)?"))) {
      "the public URL is scheme://host[:port], with no path"
    }
    require(cookieSecret.length >= 32) { "the cookie secret is at least 32 characters" }
    require(allowedUsers.all { it.matches(LOGIN) }) { "allowed users are GitHub logins" }
    require(allowedOrgs.all { it.matches(LOGIN) }) { "allowed orgs are GitHub organization names" }
    require(repository == null || repository.matches(REPOSITORY)) { "the repository is owner/name" }
    // Nothing to admit by would admit every GitHub account.
    require(allowedUsers.isNotEmpty() || allowedOrgs.isNotEmpty() || repository != null) {
      "sign-in admits by allowed users, allowed orgs or repository access; with none, every " +
        "GitHub account would be admitted"
    }
  }

  private companion object {
    val LOGIN = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})")
    val REPOSITORY = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})/[A-Za-z0-9._-]{1,100}")
  }
}

/**
 * sim.coo.ee's GitHub sign-in, and nothing else: OAuth with its own GitHub App, an allowlist of
 * accounts or organizations and/or a repository's collaborators, and a session cookie signed with
 * its own secret. It shares no code, no cookie and no secret with preview.coo.ee's sign-in, and
 * needs none of its other features (cross-host handoff, agent grants). An account it does not admit
 * gets no session at all, so every session is one that may run `signed-in` apps.
 *
 * - **The flow:** [START_PATH] sets a random state in a short-lived cookie and sends the browser to
 *   GitHub. [CALLBACK_PATH] checks the state, exchanges the code, reads `/user` (and, for
 *   [SimGithubAuthConfig.allowedOrgs], each org membership; for [SimGithubAuthConfig.repository],
 *   the account's permissions on it), then discards the token: none is kept.
 * - **The session:** `login` and an expiry, HMAC-SHA256-signed with the cookie secret, in an
 *   `HttpOnly`, `SameSite=Lax` cookie. Over HTTPS its name is `__Host-`, so no sibling `*.coo.ee`
 *   host can plant one, and it is `Secure`.
 * - **Guests:** while [guests] says they are on, an account none of the above admits signs in as a
 *   guest (when it is at least [guestMinAccountAgeDays] old), its cookie marked so. A guest's
 *   cookie signs nobody in once guests are off, so switching them off takes effect at once.
 * - **Leaving:** [LOGOUT_PATH] (a `POST`; the service's same-origin check refuses one from another
 *   page) clears it. A session also ends at [SESSION_SECONDS].
 * - **The command line:** `android-simulator remote login` signs in through the browser and is
 *   handed a bearer token of its own (RFC 8252's loopback redirect, with a PKCE-style challenge).
 *   The CLI listens on `127.0.0.1:<port>` and opens [CLI_START_PATH] with that port and
 *   `base64url(SHA-256(verifier))`; a signed-in visitor is asked to allow it, and the link they
 *   follow carries a code, signed and bound to the challenge, to the CLI alone. The CLI trades it
 *   with the verifier at [CLI_TOKEN_PATH] for a token ([CLI_TOKEN_SECONDS]), which it sends as
 *   `Authorization: Bearer`. A code is useless without the verifier, which never leaves the CLI; a
 *   token is no cookie and a cookie no token (each payload says what it is), and a guest's token
 *   signs nobody in once guests are off, as a guest's cookie does.
 */
class SimGithubAuth(
  private val config: SimGithubAuthConfig,
  /** GitHub's web and API origins, for tests. */
  private val githubWeb: String = "https://github.com",
  private val githubApi: String = "https://api.github.com",
  private val clock: () -> Long = System::currentTimeMillis,
  /** Whether accounts the config does not admit sign in as guests now ([SimulatorGuests]). */
  private val guests: () -> Boolean = { false },
  /** How old a guest's GitHub account must be, in days. */
  private val guestMinAccountAgeDays: Int = 0,
  private val http: HttpClient =
    HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(10))
      .followRedirects(HttpClient.Redirect.NEVER)
      .build(),
) {
  private val secure = config.publicUrl.startsWith("https://")
  private val sessionCookie = if (secure) "__Host-$SESSION" else SESSION
  private val stateCookie = if (secure) "__Host-$STATE" else STATE

  /** The signed-in account's login, or null. */
  fun currentSignedInLogin(call: ApplicationCall): String? = currentSignedIn(call)?.login

  /**
   * The signed-in account, or null; a guest only while guests are on. The session cookie, else a
   * command-line token ([CLI_TOKEN_PATH]) as `Authorization: Bearer`.
   */
  fun currentSignedIn(call: ApplicationCall): SimSignedIn? {
    call.request.cookies.rawCookies[sessionCookie]?.let { raw ->
      return signedIn(raw, type = null)
    }
    val bearer =
      call.request.headers[HttpHeaders.Authorization]
        ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
        ?.substring("Bearer ".length)
        ?.trim() ?: return null
    return signedIn(bearer, type = CLI_TOKEN)
  }

  /**
   * The account this browser signed in as within the last [RECENT_SECONDS], or null: for what a
   * week-old cookie should not be enough for. Never a command-line token's.
   */
  fun recentlySignedIn(call: ApplicationCall): SimSignedIn? {
    val raw = call.request.cookies.rawCookies[sessionCookie] ?: return null
    val expires = claims(raw)?.get("exp")?.jsonPrimitive?.longOrNull ?: return null
    if (clock() / 1000 - (expires - SESSION_SECONDS) > RECENT_SECONDS) return null
    return signedIn(raw, type = null)
  }

  /**
   * Who a signed value of [type] names, while it lasts: a cookie has no `typ`, a CLI token
   * [CLI_TOKEN], so neither stands in for the other, and a code ([CLI_CODE]) for neither.
   */
  private fun signedIn(signed: String, type: String?): SimSignedIn? {
    val claims = claims(signed) ?: return null
    if (claims["typ"]?.jsonPrimitive?.contentOrNull != type) return null
    val login = claims["login"]?.jsonPrimitive?.contentOrNull ?: return null
    val guest = claims["guest"]?.jsonPrimitive?.contentOrNull == "true"
    if (guest && !guests()) return null
    return SimSignedIn(login, guest, id = claims["uid"]?.jsonPrimitive?.contentOrNull)
  }

  /** The claims of a value this service signed, while it has not expired; else null. */
  private fun claims(signed: String): JsonObject? {
    val payload = verify(signed) ?: return null
    val claims = runCatching { Json.parseToJsonElement(payload) as JsonObject }.getOrNull()
    val expires = claims?.get("exp")?.jsonPrimitive?.longOrNull ?: return null
    if (clock() / 1000 >= expires) return null
    return claims
  }

  /**
   * [CLI_START_PATH]`?port=&challenge=`: signed out, to sign-in and back here; signed in, a page
   * asking to allow the CLI, whose link takes a code bound to the challenge to the CLI's loopback
   * listener. The code is minted for the page, which another site can neither frame nor read, and
   * is worth nothing to anyone without the CLI's verifier.
   */
  suspend fun RoutingContext.handleCliStart() {
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    val port = call.request.queryParameters["port"]?.toIntOrNull()?.takeIf { it in 1024..65535 }
    val challenge = call.request.queryParameters["challenge"]?.takeIf { it.matches(CHALLENGE) }
    if (port == null || challenge == null) {
      return call.respondText(
        "a command-line sign-in names its loopback port and challenge; start it again with " +
          "`android-simulator remote login`",
        ContentType.Text.Plain,
        HttpStatusCode.BadRequest,
      )
    }
    val signedIn = currentSignedIn(call)
    if (signedIn == null) {
      val back = "$CLI_START_PATH?port=$port&challenge=$challenge"
      return call.respondRedirect(
        "$START_PATH?return=${URLEncoder.encode(back, Charsets.UTF_8)}",
      )
    }
    val code =
      sign(
        buildJsonObject {
          put("typ", CLI_CODE)
          put("login", signedIn.login)
          signedIn.id?.let { put("uid", it) }
          if (signedIn.guest) put("guest", true)
          put("ch", challenge)
          put("exp", clock() / 1000 + CLI_CODE_SECONDS)
        }
          .toString(),
      )
    val target = "http://127.0.0.1:$port/callback?code=$code"
    val login = htmlText(signedIn.login)
    val host = htmlText(config.publicUrl.substringAfter("://"))
    call.respondText(
      """<!doctype html><html lang="en"><head><meta charset="utf-8">""" +
        """<meta name="viewport" content="width=device-width, initial-scale=1">""" +
        "<title>Allow android-simulator</title></head><body>" +
        "<h1>Allow android-simulator on this computer?</h1>" +
        "<p>The <code>android-simulator</code> command line asked to run simulator sessions on " +
        "$host as <strong>$login</strong>, for ${CLI_TOKEN_SECONDS / 86_400} days. Allow it only " +
        "if you just ran <code>android-simulator remote login</code> yourself.</p>" +
        """<p><a href="${htmlText(target)}">Allow</a> &middot; <a href="/">Cancel</a></p>""" +
        "</body></html>",
      ContentType.Text.Html,
    )
  }

  /**
   * [CLI_TOKEN_PATH] `{"code":…,"verifier":…}` → `{"token","login","guest","expiresAtEpochMillis"}`
   * when the verifier hashes to the challenge the code was minted for; `400` otherwise.
   */
  suspend fun RoutingContext.handleCliToken() {
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    val body =
      withContext(Dispatchers.IO) { call.receiveStream().use { readCapped(it, 4096) } }
        ?.let {
          runCatching { Json.parseToJsonElement(it.decodeToString()) as JsonObject }.getOrNull()
        }
    val code = body?.get("code")?.jsonPrimitive?.contentOrNull
    val verifier = body?.get("verifier")?.jsonPrimitive?.contentOrNull
    val claims = code?.let(::claims)?.takeIf { it["typ"]?.jsonPrimitive?.contentOrNull == CLI_CODE }
    val challenge = claims?.get("ch")?.jsonPrimitive?.contentOrNull
    val login = claims?.get("login")?.jsonPrimitive?.contentOrNull
    if (
      verifier == null ||
        !verifier.matches(VERIFIER) ||
        challenge == null ||
        login == null ||
        !tokensMatch(challenge, challengeOf(verifier))
    ) {
      return call.respondText(
        """{"code":"sim_cli_code_invalid","reason":"the code is unknown, expired or not yours"}""",
        ContentType.Application.Json,
        HttpStatusCode.BadRequest,
      )
    }
    val guest = claims["guest"]?.jsonPrimitive?.contentOrNull == "true"
    if (guest && !guests()) {
      return call.respondText(
        """{"code":"sim_cli_code_invalid","reason":"guests are not admitted now"}""",
        ContentType.Application.Json,
        HttpStatusCode.BadRequest,
      )
    }
    val expires = clock() / 1000 + CLI_TOKEN_SECONDS
    val token =
      sign(
        buildJsonObject {
          put("typ", CLI_TOKEN)
          put("login", login)
          claims["uid"]?.let { put("uid", it) }
          if (guest) put("guest", true)
          put("exp", expires)
        }
          .toString(),
      )
    call.respondText(
      buildJsonObject {
        put("token", token)
        put("login", login)
        put("guest", guest)
        put("expiresAtEpochMillis", expires * 1000)
      }
        .toString(),
      ContentType.Application.Json,
    )
  }

  suspend fun RoutingContext.handleStart() {
    val state = token()
    // Where to come back to: a path on this host only, carried signed beside the state.
    val back = localPath(call.request.queryParameters["return"])
    call.response.cookies.append(cookie(stateCookie, sign("$state\n$back"), STATE_SECONDS))
    val scope = if (config.allowedOrgs.isEmpty()) "" else "read:org"
    val url =
      URLBuilder("$githubWeb/login/oauth/authorize")
        .apply {
          parameters.append("client_id", config.clientId)
          parameters.append("redirect_uri", config.publicUrl + CALLBACK_PATH)
          parameters.append("state", state)
          parameters.append("allow_signup", "false")
          if (scope.isNotEmpty()) parameters.append("scope", scope)
        }
        .buildString()
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    call.respondRedirect(url)
  }

  suspend fun RoutingContext.handleCallback() {
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    // The state is single-use: cleared whatever happens next.
    call.response.cookies.append(cookie(stateCookie, "", 0))
    val saved = call.request.cookies.rawCookies[stateCookie]?.let(::verify)
    val expected = saved?.substringBefore('\n')
    val back = localPath(saved?.substringAfter('\n', "/"))
    val state = call.request.queryParameters["state"]
    val code = call.request.queryParameters["code"]
    if (expected == null || state == null || code == null || !tokensMatch(expected, state)) {
      return call.respondText(
        "sign-in failed: start again",
        ContentType.Text.Plain,
        HttpStatusCode.BadRequest,
      )
    }
    // GitHub's answers take network time: off the request's own thread.
    val signedIn =
      withContext(Dispatchers.IO) { runCatching { admitted(exchange(code)) }.getOrNull() }
        ?: return call.respondText(
          "this GitHub account is not admitted to sim.coo.ee",
          ContentType.Text.Plain,
          HttpStatusCode.Forbidden,
        )
    val payload = buildJsonObject {
      put("login", signedIn.login)
      signedIn.id?.let { put("uid", it) }
      put("exp", clock() / 1000 + SESSION_SECONDS)
      if (signedIn.guest) put("guest", true)
    }
      .toString()
    call.response.cookies.append(cookie(sessionCookie, sign(payload), SESSION_SECONDS.toInt()))
    call.respondRedirect(back)
  }

  suspend fun RoutingContext.handleWhoami() {
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    val signedIn = currentSignedIn(call)
    val login = signedIn?.login
    val body = buildJsonObject {
      if (login == null) put("login", null as String?) else put("login", login)
      if (signedIn != null) put("guest", signedIn.guest)
    }
    call.respondText(
      body.toString(),
      ContentType.Application.Json,
      if (login == null) HttpStatusCode.Unauthorized else HttpStatusCode.OK,
    )
  }

  suspend fun RoutingContext.handleLogout() {
    call.response.cookies.append(cookie(sessionCookie, "", 0))
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    call.respond(HttpStatusCode.NoContent)
  }

  /** The code exchanged for an access token, at GitHub. */
  private fun exchange(code: String): String {
    val form =
      listOf(
          "client_id" to config.clientId,
          "client_secret" to config.clientSecret,
          "code" to code,
          "redirect_uri" to config.publicUrl + CALLBACK_PATH,
        )
        .joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, Charsets.UTF_8)}" }
    val response =
      http.send(
        HttpRequest.newBuilder(URI("$githubWeb/login/oauth/access_token"))
          .timeout(TIMEOUT)
          .header("Accept", "application/json")
          .header("Content-Type", "application/x-www-form-urlencoded")
          .POST(HttpRequest.BodyPublishers.ofString(form))
          .build(),
        HttpResponse.BodyHandlers.ofString(),
      )
    check(response.statusCode() == 200) { "token exchange ${response.statusCode()}" }
    val body = Json.parseToJsonElement(response.body()) as JsonObject
    return checkNotNull((body["access_token"] as? JsonPrimitive)?.contentOrNull) {
      "no access token"
    }
  }

  /** The token's account, when this service admits it, as a member or a guest; null otherwise. */
  private fun admitted(token: String): SimSignedIn? {
    val user = Json.parseToJsonElement(api(token, "/user").second) as JsonObject
    val login = (user["login"] as? JsonPrimitive)?.contentOrNull ?: return null
    val id = (user["id"] as? JsonPrimitive)?.longOrNull?.let { "github:$it" }
    if (member(token, login)) return SimSignedIn(login, id = id)
    if (!guests()) return null
    // A throwaway account made to get around a guest's limits is a few minutes old.
    val created =
      (user["created_at"] as? JsonPrimitive)?.contentOrNull?.let {
        runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull()
      }
    if (guestMinAccountAgeDays > 0) {
      val minMillis = guestMinAccountAgeDays * 24L * 60 * 60 * 1000
      if (created == null || clock() - created < minMillis) return null
    }
    return SimSignedIn(login, guest = true, id = id)
  }

  private fun member(token: String, login: String): Boolean {
    val listed = config.allowedUsers.isNotEmpty() || config.allowedOrgs.isNotEmpty()
    if (listed && !listed(token, login)) return false
    config.repository?.let { if (!hasRepositoryAccess(token, it)) return false }
    return true
  }

  private fun listed(token: String, login: String): Boolean {
    if (config.allowedUsers.any { it.equals(login, ignoreCase = true) }) return true
    return config.allowedOrgs.any { org ->
      val (status, body) = api(token, "/user/memberships/orgs/$org")
      val state =
        ((Json.parseToJsonElement(body) as? JsonObject)?.get("state") as? JsonPrimitive)?.takeIf {
          status == 200
        }
      state?.contentOrNull == "active"
    }
  }

  /**
   * Write on a public [repository], any grant on a private one; no for anything unreadable or
   * without a `permissions` block, the safe side.
   */
  private fun hasRepositoryAccess(token: String, repository: String): Boolean {
    val (status, body) = api(token, "/repos/$repository")
    if (status != 200) return false
    val repo = Json.parseToJsonElement(body) as? JsonObject ?: return false
    val permissions = repo["permissions"] as? JsonObject ?: return false
    fun granted(name: String) = (permissions[name] as? JsonPrimitive)?.contentOrNull == "true"
    val write = granted("admin") || granted("maintain") || granted("push")
    val private = (repo["private"] as? JsonPrimitive)?.contentOrNull == "true"
    return write || (private && (granted("triage") || granted("pull")))
  }

  private fun api(token: String, path: String): Pair<Int, String> {
    val response =
      http.send(
        HttpRequest.newBuilder(URI(githubApi + path))
          .timeout(TIMEOUT)
          .header("Accept", "application/vnd.github+json")
          .header("Authorization", "Bearer $token")
          .GET()
          .build(),
        HttpResponse.BodyHandlers.ofString(),
      )
    return response.statusCode() to response.body()
  }

  private fun cookie(name: String, value: String, maxAge: Int) =
    Cookie(
      name = name,
      value = value,
      path = "/",
      maxAge = maxAge,
      secure = secure,
      httpOnly = true,
      encoding = CookieEncoding.RAW,
      extensions = mapOf("SameSite" to "Lax"),
    )

  /** `base64url(payload).base64url(hmac)`. */
  private fun sign(payload: String): String {
    val body = B64.encodeToString(payload.toByteArray(Charsets.UTF_8))
    return "$body.${B64.encodeToString(mac(body))}"
  }

  /** The payload of a value [sign] made with this service's secret, or null. */
  private fun verify(signed: String): String? {
    val body = signed.substringBefore('.', "")
    val tag = signed.substringAfter('.', "")
    if (body.isEmpty() || tag.isEmpty()) return null
    val expected = mac(body)
    val presented = runCatching { Base64.getUrlDecoder().decode(tag) }.getOrNull() ?: return null
    if (!MessageDigest.isEqual(expected, presented)) return null
    return runCatching { String(Base64.getUrlDecoder().decode(body), Charsets.UTF_8) }.getOrNull()
  }

  private fun mac(body: String): ByteArray =
    Mac.getInstance("HmacSHA256")
      .apply { init(SecretKeySpec(config.cookieSecret.toByteArray(Charsets.UTF_8), "HmacSHA256")) }
      .doFinal(body.toByteArray(Charsets.UTF_8))

  companion object {
    const val START_PATH = "/auth/github/start"
    const val CALLBACK_PATH = "/auth/github/callback"
    const val WHOAMI_PATH = "/auth/github/whoami"
    const val LOGOUT_PATH = "/auth/github/logout"
    /** Where `android-simulator remote login` sends the browser. */
    const val CLI_START_PATH = "/auth/cli/start"
    /** Where it trades the code and its verifier for a token. */
    const val CLI_TOKEN_PATH = "/auth/cli/token"

    /** A command-line token's life: a week, then `remote login` again. */
    const val CLI_TOKEN_SECONDS = 7L * 24 * 60 * 60
    /** A code's life: long enough to come back from the browser, no longer. */
    private const val CLI_CODE_SECONDS = 120L
    private const val CLI_CODE = "cli-code"
    private const val CLI_TOKEN = "cli"
    /** `base64url(SHA-256(verifier))`, unpadded. */
    private val CHALLENGE = Regex("[A-Za-z0-9_-]{43}")
    /** RFC 7636's verifier: 43 to 128 unreserved characters. */
    private val VERIFIER = Regex("[A-Za-z0-9._~-]{43,128}")

    /** The challenge a [verifier] answers. */
    fun challengeOf(verifier: String): String =
      B64.encodeToString(
        MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
      )

    private fun htmlText(value: String): String =
      value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")

    /** The session cookie's name over plain HTTP; `__Host-` prefixed over HTTPS. */
    const val SESSION = "sim_session"
    private const val STATE = "sim_oauth_state"

    /**
     * A session's life: a week, as a command-line token's ([CLI_TOKEN_SECONDS]). It is signed with
     * the cookie secret alone, so it outlives restarts and deploys; rotating that secret ends it.
     * Access is checked at sign-in, so an account that loses it keeps its session until then.
     */
    const val SESSION_SECONDS = 7L * 24 * 60 * 60
    private const val STATE_SECONDS = 600
    /** [recentlySignedIn]'s: long enough to read a page and decide. */
    private const val RECENT_SECONDS = 15L * 60
    private val TIMEOUT = Duration.ofSeconds(15)
    private val B64 = Base64.getUrlEncoder().withoutPadding()
    private val RANDOM = SecureRandom()

    /** [path] when it is a path on this host (not `//host` or `/\\host`); otherwise `/`. */
    internal fun localPath(path: String?): String =
      path?.takeIf {
        it.length <= 512 &&
          it.startsWith("/") &&
          !it.startsWith("//") &&
          !it.startsWith("/\\") &&
          it.none { c -> c.isWhitespace() || c.code < 0x20 }
      } ?: "/"

    private fun token(): String = B64.encodeToString(ByteArray(32).also(RANDOM::nextBytes))
  }
}

/** Constant-time comparison of a secret with what a request presented. */
internal fun tokensMatch(expected: String, provided: String?): Boolean =
  provided != null &&
    MessageDigest.isEqual(
      expected.toByteArray(Charsets.UTF_8),
      provided.toByteArray(Charsets.UTF_8),
    )

/**
 * A secret from the environment, or the Docker-secret way from the file `NAME_FILE` names (which
 * wins, and keeps the value out of the process's environment). Unreadable or empty reads as unset.
 */
internal fun readSecret(
  name: String,
  env: Map<String, String>,
  warn: (String) -> Unit = System.err::println,
): String? {
  val direct = env[name]?.trim()?.takeIf { it.isNotEmpty() }
  val path = env[name + "_FILE"]?.trim()?.takeIf { it.isNotEmpty() } ?: return direct
  if (direct != null) warn("simulator-service: both $name and ${name}_FILE are set; using the file")
  val value = runCatching {
    java.io.File(path).readText().trim()
  }
    .getOrElse {
      warn("simulator-service: ${name}_FILE names $path, which could not be read")
      return null
    }
  if (value.isEmpty()) warn("simulator-service: ${name}_FILE names $path, which is empty")
  return value.ifEmpty { null }
}
