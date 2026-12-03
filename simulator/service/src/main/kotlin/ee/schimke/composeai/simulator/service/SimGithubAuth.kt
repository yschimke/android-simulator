package ee.schimke.composeai.simulator.service

import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLBuilder
import io.ktor.server.application.ApplicationCall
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
data class SimSignedIn(val login: String, val guest: Boolean = false)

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

  /** The signed-in account, or null; a guest only while guests are on. */
  fun currentSignedIn(call: ApplicationCall): SimSignedIn? {
    val raw = call.request.cookies.rawCookies[sessionCookie] ?: return null
    val payload = verify(raw) ?: return null
    val session = runCatching { Json.parseToJsonElement(payload) as JsonObject }.getOrNull()
    val login = session?.get("login")?.jsonPrimitive?.contentOrNull ?: return null
    val expires = session["exp"]?.jsonPrimitive?.longOrNull ?: return null
    if (clock() / 1000 >= expires) return null
    val guest = session["guest"]?.jsonPrimitive?.contentOrNull == "true"
    if (guest && !guests()) return null
    return SimSignedIn(login, guest)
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
    if (member(token, login)) return SimSignedIn(login)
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
    return SimSignedIn(login, guest = true)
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

    /** The session cookie's name over plain HTTP; `__Host-` prefixed over HTTPS. */
    const val SESSION = "sim_session"
    private const val STATE = "sim_oauth_state"

    /** A session's life: a working day. */
    const val SESSION_SECONDS = 12L * 60 * 60
    private const val STATE_SECONDS = 600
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
