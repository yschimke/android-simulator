package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * What the service refuses from a browser before any route sees it, and whose address it counts.
 */
val SimulatorRequestsTest by testSuite {
  testFixture { SimulatorRequestsFixture() } closeWith
    {
      dir.toFile().deleteRecursively()
    } asContextForEach
    {
      test("a signed-in start from a sibling host's page is refused before any route") {
        testApplication {
          val service = service()
          application { service.install(this) }
          val foreign =
            client.post(start) {
              header("Cookie", "__Host-sim_session=session")
              header("Origin", "https://ha.coo.ee")
              header("Sec-Fetch-Site", "same-site")
              contentType(ContentType.Application.Json)
              setBody("""{"mode":"phone"}""")
            }
          assertEquals(HttpStatusCode.Forbidden, foreign.status)
          // The same request from this service's own page reaches the route (no such app here).
          val own =
            client.post(start) {
              header("Cookie", "sim_session=session")
              header("Sec-Fetch-Site", "same-origin")
              contentType(ContentType.Application.Json)
              setBody("""{"mode":"phone"}""")
            }
          assertNotEquals(HttpStatusCode.Forbidden, own.status)
          service.close()
        }
      }

      test("a forwarded host counts as this host only behind a trusted proxy") {
        testApplication {
          // Without a proxy that sets it, X-Forwarded-Host is whatever the client sent, so a client
          // could name its own origin there and pass for this host.
          val direct = service(trustForwarded = false)
          application { direct.install(this) }
          val spoofed =
            client.post(start) {
              header("Cookie", "__Host-sim_session=session")
              header("Origin", "https://evil.example")
              header("X-Forwarded-Host", "evil.example")
              contentType(ContentType.Application.Json)
              setBody("""{"mode":"phone"}""")
            }
          assertEquals(HttpStatusCode.Forbidden, spoofed.status)
          direct.close()
        }
      }

      test("behind a trusted proxy its forwarded host is this host") {
        testApplication {
          val proxied = service(trustForwarded = true)
          application { proxied.install(this) }
          val own =
            client.post(start) {
              header("Cookie", "__Host-sim_session=session")
              header("Origin", "https://sim.coo.ee")
              header("X-Forwarded-Host", "sim.coo.ee")
              contentType(ContentType.Application.Json)
              setBody("""{"mode":"phone"}""")
            }
          assertNotEquals(HttpStatusCode.Forbidden, own.status)
          proxied.close()
        }
      }

      test("a cookie-borne body that is not JSON is refused, even from this page") {
        testApplication {
          val service = service()
          application { service.install(this) }
          val plain =
            client.post(start) {
              header("Cookie", "sim_session=session")
              header("Sec-Fetch-Site", "same-origin")
              contentType(ContentType.Text.Plain)
              setBody("""{"mode":"phone"}""")
            }
          assertEquals(HttpStatusCode.Forbidden, plain.status)
          service.close()
        }
      }

      test("preview_coo_ee's sign-in cookie means nothing here") {
        testApplication {
          val service = service()
          application { service.install(this) }
          // Not this service's session, so not an ambient credential it judges or honours.
          val other =
            client.post(start) {
              header("Cookie", "__Host-cp_gh_auth=session")
              header("Origin", "https://preview.coo.ee")
              contentType(ContentType.Application.Json)
              setBody("""{"mode":"phone"}""")
            }
          assertNotEquals(HttpStatusCode.Forbidden, other.status)
          service.close()
        }
      }

      test("without a session cookie nothing is judged, as an embed's token start") {
        testApplication {
          val service = service()
          application { service.install(this) }
          val embed =
            client.post(start) {
              header("Origin", "https://docs.example.com")
              contentType(ContentType.Application.Json)
              setBody("""{"mode":"phone","embed":true}""")
            }
          assertNotEquals(HttpStatusCode.Forbidden, embed.status)
          service.close()
        }
      }

      test("behind a trusted proxy the visitor is the address the proxy appended") {
        testApplication {
          application {
            routing {
              get("/who") { call.respondText(clientAddress(call, trustForwarded = true)) }
              get("/peer") { call.respondText(clientAddress(call, trustForwarded = false)) }
            }
          }
          val who = client.get("/who") { header("X-Forwarded-For", "6.6.6.6, 203.0.113.7") }
          assertEquals("203.0.113.7", who.bodyAsText(), "a client's own entry is not believed")
          val peer = client.get("/peer") { header("X-Forwarded-For", "203.0.113.7") }
          assertNotEquals("203.0.113.7", peer.bodyAsText(), "untrusted, the header is ignored")
        }
      }
    }
}

private class SimulatorRequestsFixture {
  val dir: Path = createTempDirectory()

  fun service(trustForwarded: Boolean = true): SimulatorService =
    SimulatorService.start(
      SimulatorServiceConfig.fromEnv(
        mapOf(
          "SIM_ADMIN_TOKEN" to "t".repeat(SimulatorServiceConfig.MIN_ADMIN_TOKEN_CHARS),
          // No bwrap needed to test the HTTP layer; nothing is launched.
          "SIM_SANDBOX" to "none",
          "SIM_ALLOW_UNSANDBOXED" to "1",
          "SIM_TRUST_FORWARDED" to if (trustForwarded) "1" else "0",
        ),
        defaultStateDir = { dir.toFile() },
      ),
      onLog = {},
    )

  val start = "$SIMULATOR_API/apps/demo/sessions"
}
