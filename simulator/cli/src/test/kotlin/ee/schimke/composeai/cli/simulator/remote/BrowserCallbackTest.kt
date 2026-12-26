package ee.schimke.composeai.cli.simulator.remote

import de.infix.testBalloon.framework.core.testSuite
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

val BrowserCallbackTest by testSuite {
  test("the browser brings a code back, and says how it went") {
    BrowserCallback(done = "Done.", failed = "Failed.").use { callback ->
      assertEquals(400, get(callback.port, "/callback?error=no").statusCode())
      assertNull(callback.await(minutes = 0))
      val answer = get(callback.port, "/callback?code=a%2Db")
      assertEquals(200, answer.statusCode())
      assertEquals(true, "Done." in answer.body())
      assertEquals("a-b", callback.await())
    }
  }

  test("each has its own challenge, the hash of a verifier of its own") {
    BrowserCallback("", "").use { a ->
      BrowserCallback("", "").use { b ->
        assertNotEquals(a.challenge, b.challenge)
        assertEquals(43, a.verifier.length)
        assertEquals(43, a.challenge.length)
      }
    }
  }

  test("the check code is the one the approval page shows") {
    // ServeSimulatorRoutesTest has the same pair.
    assertEquals("66D3-4FBA", BrowserCallback.checkCode("a".repeat(43)))
  }
}

private fun get(port: Int, path: String): HttpResponse<String> =
  HttpClient.newHttpClient()
    .send(
      HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).build(),
      HttpResponse.BodyHandlers.ofString(),
    )
