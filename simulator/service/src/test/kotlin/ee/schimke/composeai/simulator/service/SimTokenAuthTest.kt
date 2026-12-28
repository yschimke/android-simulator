package ee.schimke.composeai.simulator.service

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
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Sign-in with one shared token, for a self-hosted service without a GitHub App. */
val SimTokenAuthTest by testSuite {
  testFixture { SimTokenAuthFixture() } asContextForEach
    {
      test("the token signs a browser in, each as someone of its own") {
        signIn {
          val first = present(token)
          assertEquals(HttpStatusCode.NoContent, first.status)
          val attributes = first.headers[HttpHeaders.SetCookie].orEmpty()
          assertTrue("HttpOnly" in attributes && "SameSite=Lax" in attributes, attributes)
          assertFalse(token in attributes)
          val one = whoami(first.cookie()).bodyAsText()
          val two = whoami(present(token).cookie()).bodyAsText()
          assertTrue(""""login":"token_""" in one, one)
          assertNotEquals(one, two)
        }
      }

      test("a browser is an account of its own for what outlives it, a shared token is not") {
        signIn {
          suspend fun id(name: String, value: String) =
            client.get("/id") { header(name, value) }.bodyAsText()
          val cookie = present(token).cookie()
          val one = id(HttpHeaders.Cookie, cookie)
          assertTrue(one.startsWith("token:token_"), one)
          assertEquals(one, id(HttpHeaders.Cookie, cookie))
          assertNotEquals(one, id(HttpHeaders.Cookie, present(token).cookie()))
          assertEquals("none", id(HttpHeaders.Authorization, "Bearer $token"))
        }
      }

      test("another token, a tampered cookie and an expired one do not") {
        signIn {
          for (wrong in listOf("", "nope", token.dropLast(1), "$token.")) {
            val refused = present(wrong)
            assertEquals(HttpStatusCode.Unauthorized, refused.status)
            assertEquals(null, refused.headers[HttpHeaders.SetCookie])
          }
          val cookie = present(token).cookie()
          assertEquals(HttpStatusCode.OK, whoami(cookie).status)
          val renamed = cookie.replace("token_", "admin_")
          assertEquals(HttpStatusCode.Unauthorized, whoami(renamed).status)
          assertEquals(HttpStatusCode.Unauthorized, whoami("sim_session=").status)
          now.addAndGet(SimGithubAuth.SESSION_SECONDS * 1000)
          assertEquals(HttpStatusCode.Unauthorized, whoami(cookie).status)
        }
      }

      test("a new token ends the old one's sessions") {
        var cookie = ""
        signIn { cookie = present(token).cookie() }
        signIn(token = "another-sign-in-token-of-32-chars") {
          assertEquals(HttpStatusCode.Unauthorized, whoami(cookie).status)
        }
      }

      test("the command line sends the token itself") {
        signIn {
          suspend fun bearer(value: String) =
            client.get(SimGithubAuth.WHOAMI_PATH) {
              header(HttpHeaders.Authorization, "Bearer $value")
            }
          assertEquals(HttpStatusCode.OK, bearer(token).status)
          assertEquals(HttpStatusCode.Unauthorized, bearer("nope").status)
        }
      }

      test("over https the cookie is Secure and __Host-") {
        signIn(secure = true) {
          val set = present(token).headers[HttpHeaders.SetCookie].orEmpty()
          assertTrue(set.startsWith("__Host-sim_session=") && "Secure" in set, set)
        }
      }

      test("the page goes back only to this host, and cannot be framed") {
        signIn {
          val page = client.get(SimTokenAuth.START_PATH + "?return=%2Fsimulator%2Fclock")
          assertEquals("DENY", page.headers["X-Frame-Options"])
          assertTrue("location.replace(\"/simulator/clock\")" in page.bodyAsText())
          val away = client.get(SimTokenAuth.START_PATH + "?return=%2F%2Fevil.example").bodyAsText()
          assertTrue("location.replace(\"/\")" in away)
        }
      }
    }
}

private class SimTokenAuthFixture {
  val token = "a-sign-in-token-of-32-characters!"

  val now = AtomicLong(1_000_000_000_000)

  fun signIn(
    secure: Boolean = false,
    token: String = this.token,
    test: suspend ApplicationTestBuilder.() -> Unit,
  ) = testApplication {
    val auth = SimTokenAuth(token, secure, now::get)
    routing {
      get(SimTokenAuth.START_PATH) { with(auth) { handleStart() } }
      post(SimTokenAuth.START_PATH) { with(auth) { handleSignIn() } }
      get(SimGithubAuth.WHOAMI_PATH) { with(auth) { handleWhoami() } }
      get("/id") { call.respondText(auth.currentSignedIn(call)?.id ?: "none") }
      post(SimGithubAuth.LOGOUT_PATH) { with(auth) { handleLogout() } }
    }
    test()
  }

  suspend fun ApplicationTestBuilder.present(token: String): HttpResponse =
    client.post(SimTokenAuth.START_PATH) { setBody("""{"token":"$token"}""") }

  fun HttpResponse.cookie(): String = headers[HttpHeaders.SetCookie].orEmpty().substringBefore(';')

  suspend fun ApplicationTestBuilder.whoami(cookie: String): HttpResponse =
    client.get(SimGithubAuth.WHOAMI_PATH) { header(HttpHeaders.Cookie, cookie) }
}
