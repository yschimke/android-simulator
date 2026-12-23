package ee.schimke.composeai.simulator.service

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveStream
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Where `android-simulator remote adb` sends the browser, and where its page posts the answer. */
internal const val SIMULATOR_ADB_APPROVAL_PATH = "/auth/adb"

/**
 * The approvals of adb sessions, each given in the browser for one session of one app
 * ([SimulatorAppConfig.adbUsers]). An approval is a code, bound to the challenge of the command
 * line that asked (as `remote login`'s is, [SimGithubAuth]), which starts that one session within
 * [ttlMillis] and is then gone. Nothing longer-lived is given out, so there is nothing to steal
 * from the machine afterwards but the session's own secret.
 *
 * Kept in memory: a restart forgets them, and ends every session anyway.
 */
class SimulatorAdbApprovals(
  private val clock: () -> Long = System::currentTimeMillis,
  private val ttlMillis: Long = 2 * 60_000L,
  private val maxHeld: Int = 100,
) {
  private class Approval(
    val login: String,
    val appId: String,
    val challenge: String,
    val expiresAtMillis: Long,
  )

  private val held = LinkedHashMap<String, Approval>()

  /** Approves one session of [appId] for [login], to whoever can answer [challenge]: its code. */
  @Synchronized
  fun approve(login: String, appId: String, challenge: String): String {
    val now = clock()
    held.values.removeIf { it.expiresAtMillis <= now }
    while (held.size >= maxHeld) held.remove(held.keys.first())
    val code = B64.encodeToString(ByteArray(32).also(RANDOM::nextBytes))
    held[code] = Approval(login, appId, challenge, now + ttlMillis)
    return code
  }

  /**
   * Who approved the session of [appId] that [code] and its [verifier] start, or null. The code is
   * spent whatever the answer: one tried with the wrong verifier has been seen by someone else.
   */
  @Synchronized
  fun take(code: String, verifier: String, appId: String): String? {
    val approval = held.remove(code) ?: return null
    if (clock() >= approval.expiresAtMillis || approval.appId != appId) return null
    if (!VERIFIER.matches(verifier)) return null
    if (!tokensMatch(approval.challenge, SimGithubAuth.challengeOf(verifier))) return null
    return approval.login
  }

  companion object {
    private val B64 = Base64.getUrlEncoder().withoutPadding()
    private val RANDOM = SecureRandom()
    private val VERIFIER = Regex("[A-Za-z0-9._~-]{43,128}")
    internal val CHALLENGE = Regex("[A-Za-z0-9_-]{43}")

    /**
     * What the page and the command line both show for [challenge], so a person can tell the
     * request they made from another program's.
     */
    fun checkCode(challenge: String): String =
      MessageDigest.getInstance("SHA-256")
        .digest(challenge.toByteArray(Charsets.US_ASCII))
        .take(4)
        .joinToString("") { "%02X".format(it) }
        .chunked(4)
        .joinToString("-")
  }
}

/**
 * Who may be asked to approve an adb session: the account the browser signed in as within the last
 * few minutes, and where it signs in (again). Never a command line's token.
 */
class SimulatorAdbSignIn(val account: (ApplicationCall) -> SimSignedIn?, val startPath: String)

@Serializable
internal data class SimulatorAdbApproveV1(val app: String, val port: Int, val challenge: String)

/**
 * `GET` [SIMULATOR_ADB_APPROVAL_PATH]`?app=&port=&challenge=` asks the person at the browser to
 * allow one adb session of an app; its `POST`, which only that page's script sends, makes the
 * approval and answers with the command line's loopback address to take its code to. The service's
 * same-origin check ([refusesBrowserRequest]) keeps other pages from posting, and nobody may frame
 * the page.
 */
internal fun Route.installSimulatorAdbApproval(
  registry: SimulatorAppRegistry,
  approvals: SimulatorAdbApprovals,
  signIn: SimulatorAdbSignIn,
) {
  /** The app, when [account] may start an adb session of it. */
  suspend fun allowed(appId: String, account: SimSignedIn): SimulatorAppV1? =
    withContext(Dispatchers.IO) { registry.get(appId) }
      ?.takeIf { !account.guest && it.config.allowsAdb(account.login) }

  fun valid(port: Int?, challenge: String?) =
    port in 1024..65535 && challenge != null && SimulatorAdbApprovals.CHALLENGE.matches(challenge)

  get(SIMULATOR_ADB_APPROVAL_PATH) {
    val nonce = Base64.getEncoder().encodeToString(ByteArray(16).also(SecureRandom()::nextBytes))
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    call.response.headers.append("X-Frame-Options", "DENY")
    call.response.headers.append("Referrer-Policy", "no-referrer")
    call.response.headers.append(
      "Content-Security-Policy",
      "default-src 'none'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; " +
        "font-src 'self'; connect-src 'self'; script-src 'nonce-$nonce'; base-uri 'none'; " +
        "form-action 'none'; frame-ancestors 'none'",
    )
    val query = call.request.queryParameters
    val appId = query["app"].orEmpty()
    val port = query["port"]?.toIntOrNull()
    val challenge = query["challenge"]
    if (appId.isEmpty() || !valid(port, challenge)) {
      return@get call.respondText(
        "an adb approval names its app, loopback port and challenge; start it again with " +
          "`android-simulator remote adb <app>`",
        ContentType.Text.Plain,
        HttpStatusCode.BadRequest,
      )
    }
    val account = signIn.account(call)
    if (account == null) {
      fun part(value: String) = URLEncoder.encode(value, Charsets.UTF_8)
      val back =
        "$SIMULATOR_ADB_APPROVAL_PATH?app=${part(appId)}&port=$port&challenge=${part(challenge!!)}"
      return@get call.respondRedirect("${signIn.startPath}?return=${part(back)}")
    }
    val app = allowed(appId, account)
    call.respondText(
      simulatorPlainPage(
        "Allow adb",
        if (app == null) simulatorAdbRefusedBody(appId, account.login)
        else simulatorAdbApprovalBody(app, account.login, port!!, challenge!!, nonce),
      ),
      ContentType.Text.Html,
      if (app == null) HttpStatusCode.Forbidden else HttpStatusCode.OK,
    )
  }

  post(SIMULATOR_ADB_APPROVAL_PATH) {
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    suspend fun problem(status: HttpStatusCode, code: String, reason: String) =
      call.respondText(
        buildJsonObject {
          put("code", code)
          put("reason", reason)
        }
          .toString(),
        ContentType.Application.Json,
        status,
      )
    val request =
      withContext(Dispatchers.IO) { call.receiveStream().use { readCapped(it, 4096) } }
        ?.let { body ->
          runCatching {
            SIM_JSON.decodeFromString(SimulatorAdbApproveV1.serializer(), body.decodeToString())
          }
            .getOrNull()
        }
        ?.takeIf { valid(it.port, it.challenge) }
        ?: return@post problem(
          HttpStatusCode.BadRequest,
          "simulator_request_invalid",
          "not an adb approval",
        )
    val account =
      signIn.account(call)
        ?: return@post problem(
          HttpStatusCode.Unauthorized,
          "simulator_sign_in_required",
          "the sign-in is too old to approve adb; reload the page",
        )
    if (allowed(request.app, account) == null) {
      return@post problem(
        HttpStatusCode.Forbidden,
        "simulator_adb_refused",
        "${account.login} may not use adb with ${request.app}",
      )
    }
    val code = approvals.approve(account.login, request.app, request.challenge)
    call.respondText(
      buildJsonObject { put("callback", "http://127.0.0.1:${request.port}/callback?code=$code") }
        .toString(),
      ContentType.Application.Json,
    )
  }
}

/** The same whether there is no such app, it has no adb, or it is not this account's to use. */
private fun simulatorAdbRefusedBody(appId: String, login: String): String =
  """
<main class="sim page">
  <header class="bar"><strong>Android simulator</strong></header>
  <h1>No adb for ${html(appId)}</h1>
  <p><strong>${html(login)}</strong> may not use adb with this app here. The operator names the
  accounts that may in the app's config, <code>adbUsers</code>.</p>
</main>"""

private fun simulatorAdbApprovalBody(
  app: SimulatorAppV1,
  login: String,
  port: Int,
  challenge: String,
  nonce: String,
): String {
  val name = html(app.config.label ?: app.appId)
  val minutes = minOf(app.config.maxSessionMinutes, SimulatorAppConfig.MAX_ADB_SESSION_MINUTES)
  val request =
    SIM_JSON.encodeToString(
      SimulatorAdbApproveV1.serializer(),
      SimulatorAdbApproveV1(app.appId, port, challenge),
    )
  return """
<main class="sim page">
  <header class="bar"><strong>Android simulator</strong></header>
  <h1>Allow adb to $name?</h1>
  <p>A program on this computer asked for one $name session with adb, as
  <strong>${html(login)}</strong>, for up to $minutes minutes. With adb, it can install and run any
  app in that session, and read what is in it.</p>
  <p>Allow it only if you just ran <code>android-simulator remote adb ${html(app.appId)}</code>, and
  your terminal shows this code:</p>
  <p><strong id="sim-adb-code" style="font: 700 1.6em ui-monospace, monospace"
    >${SimulatorAdbApprovals.checkCode(challenge)}</strong></p>
  <p><button class="primary" type="button" id="sim-adb-allow">Allow this session</button>
  <a href="/">Cancel</a></p>
  <p class="message" id="sim-adb-message" role="alert" hidden></p>
</main>
<script nonce="$nonce">
(() => {
  const button = document.getElementById('sim-adb-allow');
  const message = document.getElementById('sim-adb-message');
  button.addEventListener('click', async () => {
    button.disabled = true;
    message.hidden = true;
    const r = await fetch('$SIMULATOR_ADB_APPROVAL_PATH', {
      method: 'POST', credentials: 'same-origin',
      headers: { 'Content-Type': 'application/json' }, body: ${jsString(request)},
    }).catch(() => null);
    const answer = r ? await r.json().catch(() => ({})) : {};
    if (r && r.ok) { location.replace(answer.callback); return; }
    message.textContent = answer.reason || 'Could not reach the server.';
    message.hidden = false;
    button.disabled = false;
  });
})();
</script>"""
}
