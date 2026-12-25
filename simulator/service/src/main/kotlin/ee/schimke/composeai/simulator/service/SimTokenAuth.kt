package ee.schimke.composeai.simulator.service

import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveStream
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingContext
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Sign-in with one shared token (`SIM_SIGN_IN_TOKEN`), for a self-hosted service with no GitHub App
 * (`docs/SELF_HOSTING.md`): whoever holds the token is a member, on a viewer's tier, as an account
 * [SimGithubAuth] admits is. It is not the operator's token, and gives nothing `/admin` takes.
 *
 * - **The link:** [START_PATH]`#<token>` signs in at once. The token is in the fragment, so it
 *   reaches no server log, proxy or `Referer`; the page posts it to [START_PATH], or asks for it.
 * - **The session:** a name made up for the browser and an expiry, signed with a key derived from
 *   the token, in [SimGithubAuth.SESSION]'s `HttpOnly`, `SameSite=Lax` cookie, which the service's
 *   same-origin check ([refusesBrowserRequest]) already covers. A new token ends every session.
 *   Each browser has a name of its own, so the limits kept per person are kept per browser.
 * - **The command line:** the token itself, as `Authorization: Bearer` (`ANDROID_SIMULATOR_TOKEN`).
 */
class SimTokenAuth(
  private val token: String,
  /** The service is reached over HTTPS: its cookie is `Secure` and `__Host-`. */
  private val secure: Boolean,
  private val clock: () -> Long = System::currentTimeMillis,
) {
  private val cookieName = if (secure) "__Host-${SimGithubAuth.SESSION}" else SimGithubAuth.SESSION
  private val key = hmac(token.toByteArray(Charsets.UTF_8), "sim-token-session")

  /** The signed-in browser or command line, or null. */
  fun currentSignedIn(call: ApplicationCall): SimSignedIn? {
    call.request.cookies.rawCookies[cookieName]?.let {
      // A browser's name is its own, made up when it signed in.
      return login(it)?.let { name -> SimSignedIn(name, id = "token:$name") }
    }
    val bearer =
      call.request.headers[HttpHeaders.Authorization]
        ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
        ?.substring("Bearer ".length)
        ?.trim()
    // One name for everyone who holds the token: no [SimSignedIn.id].
    return if (tokensMatch(token, bearer)) SimSignedIn("token_cli") else null
  }

  suspend fun RoutingContext.handleStart() {
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    // The page runs a script that is handed the token: nobody may frame it.
    call.response.headers.append("X-Frame-Options", "DENY")
    val back = SimGithubAuth.localPath(call.request.queryParameters["return"])
    call.respondText(
      simulatorPlainPage("Sign in", simulatorTokenSignInBody(back)),
      ContentType.Text.Html,
    )
  }

  /** `POST` [START_PATH] `{"token":…}`: the session cookie, or `401`. */
  suspend fun RoutingContext.handleSignIn() {
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    val body =
      withContext(Dispatchers.IO) { call.receiveStream().use { readCapped(it, 4096) } }
        ?.let {
          runCatching { Json.parseToJsonElement(it.decodeToString()) as JsonObject }.getOrNull()
        }
    val presented = runCatching { body?.get("token")?.jsonPrimitive?.contentOrNull }.getOrNull()
    if (!tokensMatch(token, presented?.trim())) {
      return call.respondText(
        """{"code":"sim_token_invalid","reason":"that is not this server's sign-in token"}""",
        ContentType.Application.Json,
        HttpStatusCode.Unauthorized,
      )
    }
    // An underscore: no GitHub login has one, so this is never taken for an account there.
    val login =
      "token_" + ByteArray(4).also(RANDOM::nextBytes).joinToString("") { "%02x".format(it) }
    val expires = clock() / 1000 + SimGithubAuth.SESSION_SECONDS
    val payload = "$login.$expires"
    call.response.cookies.append(
      cookie("$payload.${mac(payload)}", SimGithubAuth.SESSION_SECONDS.toInt()),
    )
    call.respond(HttpStatusCode.NoContent)
  }

  suspend fun RoutingContext.handleWhoami() {
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    val login = currentSignedIn(call)?.login
    call.respondText(
      buildJsonObject {
        put("login", login)
        if (login != null) put("guest", false)
      }
        .toString(),
      ContentType.Application.Json,
      if (login == null) HttpStatusCode.Unauthorized else HttpStatusCode.OK,
    )
  }

  suspend fun RoutingContext.handleLogout() {
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    call.response.cookies.append(cookie("", 0))
    call.respond(HttpStatusCode.NoContent)
  }

  /** The name in a cookie this service signed (`login.expiry.mac`), while it lasts; else null. */
  private fun login(signed: String): String? {
    val payload = signed.substringBeforeLast('.', "")
    if (payload.isEmpty() || !tokensMatch(mac(payload), signed.substringAfterLast('.'))) return null
    val expires = payload.substringAfterLast('.').toLongOrNull() ?: return null
    return payload.substringBeforeLast('.').takeIf { clock() / 1000 < expires }
  }

  private fun mac(payload: String): String = B64.encodeToString(hmac(key, payload))

  private fun cookie(value: String, maxAge: Int) =
    Cookie(
      name = cookieName,
      value = value,
      path = "/",
      maxAge = maxAge,
      secure = secure,
      httpOnly = true,
      encoding = CookieEncoding.RAW,
      extensions = mapOf("SameSite" to "Lax"),
    )

  companion object {
    const val START_PATH = "/auth/token"

    private val B64 = Base64.getUrlEncoder().withoutPadding()
    private val RANDOM = SecureRandom()

    private fun hmac(key: ByteArray, text: String): ByteArray =
      Mac.getInstance("HmacSHA256")
        .apply { init(SecretKeySpec(key, "HmacSHA256")) }
        .doFinal(text.toByteArray(Charsets.UTF_8))
  }
}

/** The sign-in page: the token from the link's fragment, or typed, posted; then on to [back]. */
internal fun simulatorTokenSignInBody(back: String): String =
  """
<main class="sim page">
  <header class="bar"><strong>Android simulator</strong></header>
  <form id="sim-token-form">
    <p><label for="sim-token">Sign-in token</label></p>
    <p><input id="sim-token" type="password" autocomplete="current-password" required size="40">
    <button class="primary" type="submit">Sign in</button></p>
  </form>
  <p class="message" id="sim-token-message" role="alert" hidden></p>
</main>
<script>
(() => {
  const message = document.getElementById('sim-token-message');
  const say = (text) => { message.textContent = text; message.hidden = !text; };
  const signIn = async (token) => {
    say('');
    const r = await fetch('${SimTokenAuth.START_PATH}', {
      method: 'POST', credentials: 'same-origin',
      headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ token }),
    }).catch(() => null);
    if (r && r.ok) location.replace(${jsString(back)});
    else if (r && r.status === 401) say('That is not this server\'s sign-in token.');
    else say('Could not reach the server.');
  };
  document.getElementById('sim-token-form').addEventListener('submit', (e) => {
    e.preventDefault();
    signIn(document.getElementById('sim-token').value);
  });
  const linked = location.hash.slice(1);
  if (linked) {
    // Out of the address bar and the history before anything else.
    history.replaceState(null, '', location.pathname + location.search);
    signIn(linked);
  }
})();
</script>"""
