package ee.schimke.composeai.simulator.service

import com.sun.net.httpserver.HttpServer
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** sim.coo.ee's own GitHub sign-in, against a GitHub played by a local server. */
val SimGithubAuthTest by testSuite {
  testFixture { SimGithubAuthFixture() } closeWith
    {
      tearDown()
    } asContextForEach
    {
      test("an admitted account signs in, comes back where it was, and is who it says") {
        testApplication {
          install(auth(users = setOf("OctoCat")))
          val (callback, session) = signIn()
          assertEquals(HttpStatusCode.Found, callback.status)
          assertEquals("/apps/demo", callback.headers[HttpHeaders.Location])
          val setCookie =
            callback.headers.getAll(HttpHeaders.SetCookie)!!.first { "sim_session" in it }
          for (attr in listOf("Secure", "HttpOnly", "SameSite=Lax", "Path=/")) {
            assertTrue(attr in setCookie, setCookie)
          }
          assertFalse("Domain" in setCookie, "a __Host- cookie names no domain: $setCookie")
          val me = whoami(session)
          assertEquals(HttpStatusCode.OK, me.status)
          assertTrue("\"octocat\"" in me.bodyAsText())
        }
      }

      test(
        "an account is known by its number, on the command line too, since a login can change hands",
      ) {
        testApplication {
          install(auth())
          suspend fun id(name: String, value: String) =
            client.get("/id") { header(name, value) }.bodyAsText()
          val session = signIn().second!!
          assertEquals("github:583231", id(HttpHeaders.Cookie, "__Host-sim_session=$session"))
          val token = tokenOf(redeem(cliCode(session), verifier))
          assertEquals("github:583231", id(HttpHeaders.Authorization, "Bearer $token"))
          // The login taken by someone else is another account.
          number = """"id":7,"""
          val other = signIn().second!!
          assertEquals("github:7", id(HttpHeaders.Cookie, "__Host-sim_session=$other"))
          number = ""
          val unknown = signIn().second!!
          assertEquals("none", id(HttpHeaders.Cookie, "__Host-sim_session=$unknown"))
        }
      }

      test("an account outside the allowlist, or a code GitHub refuses, gets no session") {
        testApplication {
          install(auth(users = setOf("someone-else")))
          val (refused, none) = signIn()
          assertEquals(HttpStatusCode.Forbidden, refused.status)
          assertEquals(null, none)
          val (badCode, none2) = signIn(code = "bad")
          assertEquals(HttpStatusCode.Forbidden, badCode.status)
          assertEquals(null, none2)
        }
      }

      test("a callback whose state is not the one this browser started with is refused") {
        testApplication {
          install(auth())
          val (callback, session) = signIn(tamperState = true)
          assertEquals(HttpStatusCode.BadRequest, callback.status)
          assertEquals(null, session)
        }
      }

      test("an organization's active members are admitted, pending ones are not") {
        testApplication {
          install(auth(users = emptySet(), orgs = setOf("acme")))
          memberships["acme"] = "pending"
          assertEquals(null, signIn().second)
          memberships["acme"] = "active"
          assertTrue(signIn().second != null)
        }
      }

      test("by repository, write on a public one or any grant on a private one") {
        testApplication {
          install(auth(users = emptySet(), repository = "acme/app"))
          fun view(private: Boolean, vararg granted: String) =
            """{"private":$private,"permissions":{""" +
              listOf("admin", "maintain", "push", "triage", "pull").joinToString(",") {
                "\"$it\":${it in granted}"
              } +
              "}}"
          repo = null
          assertEquals(null, signIn().second, "a repository it cannot see")
          repo = view(private = false, "pull")
          assertEquals(null, signIn().second, "every account reads a public repository")
          repo = """{"private":false}"""
          assertEquals(null, signIn().second, "no permissions block is no")
          repo = view(private = false, "push", "pull")
          assertTrue(signIn().second != null)
          repo = view(private = true, "pull")
          assertTrue(signIn().second != null)
        }
      }

      test("by allowlist and repository, an account needs both") {
        testApplication {
          install(auth(users = setOf("someone-else"), repository = "acme/app"))
          repo = """{"private":false,"permissions":{"push":true}}"""
          assertEquals(null, signIn().second)
        }
      }

      test("sign-in with nothing to admit by is refused, since it would admit everyone") {
        val failure = runCatching {
          SimGithubAuthConfig("id", "shh", "c".repeat(40), "https://sim.example")
        }
          .exceptionOrNull()
        assertTrue(failure is IllegalArgumentException, "$failure")
      }

      test("a session outlives a restart, and lasts a week") {
        var session: String? = null
        testApplication {
          install(auth())
          val (callback, signed) = signIn()
          session = signed
          val setCookie =
            callback.headers.getAll(HttpHeaders.SetCookie)!!.first { "sim_session" in it }
          assertTrue("Max-Age=${7 * 24 * 60 * 60}" in setCookie, setCookie)
        }
        // A new process: nothing in memory, the same cookie secret from its file.
        testApplication {
          install(auth())
          assertEquals(HttpStatusCode.OK, whoami(session).status)
          now.addAndGet(6L * 24 * 60 * 60 * 1000)
          assertEquals(HttpStatusCode.OK, whoami(session).status)
          now.addAndGet(2L * 24 * 60 * 60 * 1000)
          assertEquals(HttpStatusCode.Unauthorized, whoami(session).status)
        }
      }

      test("a forged, altered or expired session is nobody") {
        testApplication {
          install(auth())
          val session = signIn().second!!
          assertEquals(HttpStatusCode.OK, whoami(session).status)
          val (body, tag) = session.split('.')
          // A payload claiming another login, under the old signature.
          val forged =
            java.util.Base64.getUrlEncoder()
              .withoutPadding()
              .encodeToString("""{"login":"admin","exp":99999999999}""".toByteArray())
          for (bad in listOf("$forged.$tag", "$body.${tag.reversed()}", "garbage", "")) {
            assertEquals(HttpStatusCode.Unauthorized, whoami(bad).status, bad)
          }
          now.addAndGet((SimGithubAuth.SESSION_SECONDS + 1) * 1000)
          assertEquals(HttpStatusCode.Unauthorized, whoami(session).status)
        }
      }

      test("only a path on this host is a place to come back to") {
        assertEquals("/apps/demo?x=1", SimGithubAuth.localPath("/apps/demo?x=1"))
        for (bad in
          listOf("//evil.example/", "/\\evil.example", "https://evil.example", "/a b", null)) {
          assertEquals("/", SimGithubAuth.localPath(bad), "$bad")
        }
      }

      test("logging out clears the session") {
        testApplication {
          install(auth())
          val out = client.post(SimGithubAuth.LOGOUT_PATH)
          assertEquals(HttpStatusCode.NoContent, out.status)
          val cleared = out.headers.getAll(HttpHeaders.SetCookie)!!.first { "sim_session" in it }
          assertTrue("Max-Age=0" in cleared, cleared)
        }
      }

      test(
        "with guests on, any account old enough signs in as a guest, and only while they are on",
      ) {
        testApplication {
          install(auth(users = setOf("a-member")))
          assertEquals(null, signIn().second, "guests off: members only")
          guestsOn = true
          val (callback, session) = signIn()
          assertEquals(HttpStatusCode.Found, callback.status)
          val me = whoami(session)
          assertEquals(HttpStatusCode.OK, me.status)
          assertTrue("\"guest\":true" in me.bodyAsText(), me.bodyAsText())
          // Switched off: the guest's cookie signs nobody in, at once.
          guestsOn = false
          assertEquals(HttpStatusCode.Unauthorized, whoami(session).status)
          guestsOn = true
          assertEquals(HttpStatusCode.OK, whoami(session).status)
        }
      }

      test("a member signs in as a member even with guests on") {
        testApplication {
          guestsOn = true
          install(auth(users = setOf("octocat")))
          val session = signIn().second
          val body = whoami(session).bodyAsText()
          assertTrue("\"guest\":false" in body, body)
          guestsOn = false
          assertEquals(
            HttpStatusCode.OK,
            whoami(session).status,
            "a member is unaffected by the switch",
          )
        }
      }

      test("a guest account newer than the minimum age is turned away") {
        testApplication {
          guestsOn = true
          install(auth(users = setOf("a-member"), guestMinAccountAgeDays = 30))
          created = java.time.Instant.ofEpochMilli(now.get() - 2L * 24 * 3600 * 1000).toString()
          assertEquals(null, signIn().second)
          created = java.time.Instant.ofEpochMilli(now.get() - 31L * 24 * 3600 * 1000).toString()
          assertTrue(signIn().second != null)
        }
      }

      test("the command line signs in through the browser, for a token only its verifier redeems") {
        testApplication {
          install(auth())
          // Signed out: to sign-in, coming back to the same request.
          val noRedirects = createClient { followRedirects = false }
          val out =
            noRedirects.get("${SimGithubAuth.CLI_START_PATH}?port=54321&challenge=$challenge")
          assertEquals(HttpStatusCode.Found, out.status)
          val location = out.headers[HttpHeaders.Location]!!
          assertTrue(location.startsWith("${SimGithubAuth.START_PATH}?return="), location)
          assertEquals(
            "${SimGithubAuth.CLI_START_PATH}?port=54321&challenge=$challenge",
            java.net.URLDecoder.decode(location.substringAfter("return="), Charsets.UTF_8),
          )
          // Only a loopback port and a well-formed challenge.
          for (bad in
            listOf("port=80&challenge=$challenge", "port=54321&challenge=short", "port=x")) {
            assertEquals(
              HttpStatusCode.BadRequest,
              noRedirects.get("${SimGithubAuth.CLI_START_PATH}?$bad").status,
              bad,
            )
          }

          val session = signIn().second!!
          val code = cliCode(session)
          // The code alone is nothing: another verifier, or none, redeems it for nobody.
          assertEquals(HttpStatusCode.BadRequest, redeem(code, "w".repeat(43)).status)
          assertEquals(HttpStatusCode.BadRequest, redeem(code, "").status)
          assertEquals(HttpStatusCode.BadRequest, redeem("garbage", verifier).status)
          val redeemed = redeem(code, verifier)
          assertEquals(HttpStatusCode.OK, redeemed.status, redeemed.bodyAsText())
          assertTrue("\"login\":\"octocat\"" in redeemed.bodyAsText())
          val token = tokenOf(redeemed)

          val me = whoamiBearer(token)
          assertEquals(HttpStatusCode.OK, me.status)
          assertTrue("\"octocat\"" in me.bodyAsText())
          // A token is no cookie, a cookie no token, and a code neither.
          assertEquals(HttpStatusCode.Unauthorized, whoami(token).status)
          assertEquals(HttpStatusCode.Unauthorized, whoamiBearer(session).status)
          assertEquals(HttpStatusCode.Unauthorized, whoamiBearer(code).status)
          assertEquals(HttpStatusCode.Unauthorized, whoami(code).status)
          // A token cannot be redeemed as a code.
          assertEquals(HttpStatusCode.BadRequest, redeem(token, verifier).status)

          // A week, then nobody; the cookie it was minted under ended long before.
          now.addAndGet((SimGithubAuth.CLI_TOKEN_SECONDS - 60) * 1000)
          assertEquals(HttpStatusCode.OK, whoamiBearer(token).status)
          now.addAndGet(120_000)
          assertEquals(HttpStatusCode.Unauthorized, whoamiBearer(token).status)
        }
      }

      test("only this browser's sign-in of minutes ago is recent, and no command line's") {
        testApplication {
          install(auth())
          suspend fun recent(cookie: String? = null, bearer: String? = null) =
            client
              .get("/recent") {
                cookie?.let { header(HttpHeaders.Cookie, "__Host-sim_session=$it") }
                bearer?.let { header(HttpHeaders.Authorization, "Bearer $it") }
              }
              .bodyAsText()
          val session = signIn().second!!
          val token = tokenOf(redeem(cliCode(session), verifier))
          assertEquals("octocat", recent(cookie = session))
          assertEquals("nobody", recent())
          assertEquals("nobody", recent(bearer = token))
          assertEquals("nobody", recent(cookie = token))
          assertEquals("nobody", recent(bearer = session))
          assertEquals("nobody", recent(cookie = session.dropLast(2) + "AA"))
          now.addAndGet(14 * 60_000)
          assertEquals("octocat", recent(cookie = session))
          now.addAndGet(2 * 60_000)
          assertEquals("nobody", recent(cookie = session), "signed in, but not lately")
          assertEquals(HttpStatusCode.OK, whoami(session).status)
        }
      }

      test("a command-line code lasts minutes") {
        testApplication {
          install(auth())
          val code = cliCode(signIn().second!!)
          now.addAndGet(5 * 60 * 1000)
          assertEquals(HttpStatusCode.BadRequest, redeem(code, verifier).status)
        }
      }

      test("a guest's command-line token signs nobody in once guests are off") {
        testApplication {
          guestsOn = true
          install(auth(users = setOf("a-member")))
          val token = tokenOf(redeem(cliCode(signIn().second!!), verifier))
          val me = whoamiBearer(token)
          assertEquals(HttpStatusCode.OK, me.status)
          assertTrue("\"guest\":true" in me.bodyAsText(), me.bodyAsText())
          guestsOn = false
          assertEquals(HttpStatusCode.Unauthorized, whoamiBearer(token).status)
        }
      }
    }
}

private class SimGithubAuthFixture {
  var login = "octocat"

  val memberships = mutableMapOf<String, String>()

  /** `GET /repos/{repository}`'s body for the signed-in account, or null for a 404. */
  var repo: String? = null

  val now = AtomicLong(1_000_000_000_000)

  /** The account's `created_at`. */
  var created = "1995-01-01T00:00:00Z"

  /** The account's `id`, as JSON. */
  var number = """"id":583231,"""

  var guestsOn = false

  val github: HttpServer =
    HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
      createContext("/login/oauth/access_token") { ex ->
        val form = ex.requestBody.readBytes().decodeToString()
        val ok = "code=good" in form && "client_secret=shh" in form
        val body = if (ok) """{"access_token":"t0k"}""" else """{"error":"bad_verification_code"}"""
        ex.sendResponseHeaders(200, body.length.toLong())
        ex.responseBody.use { it.write(body.toByteArray()) }
      }
      createContext("/user") { ex ->
        val authorized = ex.requestHeaders.getFirst("Authorization") == "Bearer t0k"
        val path = ex.requestURI.path
        val (status, body) =
          when {
            !authorized -> 401 to "{}"
            path == "/user" -> 200 to """{"login":"$login",$number"created_at":"$created"}"""
            path.startsWith("/user/memberships/orgs/") ->
              memberships[path.substringAfterLast('/')]?.let { 200 to """{"state":"$it"}""" }
                ?: (404 to "{}")
            else -> 404 to "{}"
          }
        ex.sendResponseHeaders(status, body.length.toLong())
        ex.responseBody.use { it.write(body.toByteArray()) }
      }
      createContext("/repos/") { ex ->
        val authorized = ex.requestHeaders.getFirst("Authorization") == "Bearer t0k"
        val body = repo?.takeIf { authorized && ex.requestURI.path == "/repos/acme/app" }
        val bytes = (body ?: "{}").toByteArray()
        ex.sendResponseHeaders(if (body != null) 200 else 404, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
      }
      start()
    }

  fun tearDown() = github.stop(0)

  fun auth(
    users: Set<String> = setOf("octocat"),
    orgs: Set<String> = emptySet(),
    repository: String? = null,
    guestMinAccountAgeDays: Int = 30,
  ): SimGithubAuth {
    val base = "http://127.0.0.1:${github.address.port}"
    return SimGithubAuth(
      SimGithubAuthConfig(
        clientId = "id",
        clientSecret = "shh",
        cookieSecret = "c".repeat(40),
        publicUrl = "https://sim.example",
        allowedUsers = users,
        allowedOrgs = orgs,
        repository = repository,
      ),
      githubWeb = base,
      githubApi = base,
      clock = now::get,
      guests = { guestsOn },
      guestMinAccountAgeDays = guestMinAccountAgeDays,
    )
  }

  fun ApplicationTestBuilder.install(auth: SimGithubAuth) {
    application {
      routing {
        get(SimGithubAuth.START_PATH) { with(auth) { handleStart() } }
        get(SimGithubAuth.CALLBACK_PATH) { with(auth) { handleCallback() } }
        get(SimGithubAuth.WHOAMI_PATH) { with(auth) { handleWhoami() } }
        post(SimGithubAuth.LOGOUT_PATH) { with(auth) { handleLogout() } }
        get(SimGithubAuth.CLI_START_PATH) { with(auth) { handleCliStart() } }
        post(SimGithubAuth.CLI_TOKEN_PATH) { with(auth) { handleCliToken() } }
        get("/id") { call.respondText(auth.currentSignedIn(call)?.id ?: "none") }
        get("/recent") { call.respondText(auth.recentlySignedIn(call)?.login ?: "nobody") }
      }
    }
  }

  /** `name=value` of each cookie [response] sets. */
  fun cookies(response: HttpResponse): Map<String, String> =
    response.headers.getAll(HttpHeaders.SetCookie).orEmpty().associate {
      it.substringBefore('=') to it.substringAfter('=').substringBefore(';')
    }

  /** Signs in through the whole flow; the session cookie, or null when refused. */
  suspend fun ApplicationTestBuilder.signIn(
    code: String = "good",
    tamperState: Boolean = false,
    back: String = "/apps/demo",
  ): Pair<HttpResponse, String?> {
    val noRedirects = createClient { followRedirects = false }
    val start = noRedirects.get("${SimGithubAuth.START_PATH}?return=$back")
    assertEquals(HttpStatusCode.Found, start.status)
    val location = URI(start.headers[HttpHeaders.Location]!!)
    assertTrue(location.path.endsWith("/login/oauth/authorize"), "$location")
    assertTrue(
      "redirect_uri=https%3A%2F%2Fsim.example%2Fauth%2Fgithub%2Fcallback" in location.rawQuery,
    )
    val state = location.rawQuery.split('&').first { it.startsWith("state=") }.substringAfter('=')
    val stateCookie = cookies(start).getValue("__Host-sim_oauth_state")
    val callback =
      noRedirects.get(
        "${SimGithubAuth.CALLBACK_PATH}?code=$code&state=${if (tamperState) "x$state" else state}",
      ) {
        header(HttpHeaders.Cookie, "__Host-sim_oauth_state=$stateCookie")
      }
    return callback to cookies(callback)["__Host-sim_session"]?.takeIf { it.isNotEmpty() }
  }

  suspend fun ApplicationTestBuilder.whoami(session: String?): HttpResponse =
    client.get(SimGithubAuth.WHOAMI_PATH) {
      session?.let { header(HttpHeaders.Cookie, "__Host-sim_session=$it") }
    }

  // --- The command line's sign-in ----------------------------------------------------------------
  val verifier = "v".repeat(20) + "-._~" + "0123456789abcdefghij"

  val challenge = SimGithubAuth.challengeOf(verifier)

  /** The code the consent page's Allow link takes to the CLI's loopback port. */
  suspend fun ApplicationTestBuilder.cliCode(session: String, port: Int = 54321): String {
    val page =
      client.get("${SimGithubAuth.CLI_START_PATH}?port=$port&challenge=$challenge") {
        header(HttpHeaders.Cookie, "__Host-sim_session=$session")
      }
    assertEquals(HttpStatusCode.OK, page.status)
    val body = page.bodyAsText()
    assertTrue("octocat" in body, body)
    val link = Regex("""href="(http://127\.0\.0\.1:$port/callback\?code=[^"]+)"""").find(body)
    return link!!.groupValues[1].substringAfter("code=")
  }

  suspend fun ApplicationTestBuilder.redeem(code: String, verifier: String): HttpResponse =
    client.post(SimGithubAuth.CLI_TOKEN_PATH) {
      header(HttpHeaders.ContentType, "application/json")
      setBody("""{"code":"$code","verifier":"$verifier"}""")
    }

  suspend fun ApplicationTestBuilder.whoamiBearer(token: String): HttpResponse =
    client.get(SimGithubAuth.WHOAMI_PATH) { header(HttpHeaders.Authorization, "Bearer $token") }

  suspend fun tokenOf(response: HttpResponse): String {
    val body = response.bodyAsText()
    return Regex(""""token":"([^"]+)"""").find(body)!!.groupValues[1]
  }
}
