package ee.schimke.composeai.cli.simulator.remote

import com.sun.net.httpserver.HttpServer
import de.infix.testBalloon.framework.core.testSuite
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintStream
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * `remote adb` against a simulator service played by a local server: the session it asks for, the
 * device it gives adb, and both gone at the end. The transport itself is the service's tests'.
 */
val RemoteAdbTest by testSuite {
  testFixture { RemoteAdbFixture() } closeWith
    {
      tearDown()
    } asContextForEach
    {
      test("it gives adb a device once the session is live, and takes it away at the end") {
        val status = remote { "connected to ${it.last()}\n" }.run("demo", "phone", null, 0, true)
        assertEquals(1, status, "the session ended by itself")
        assertEquals(
          """{"mode":"phone","adb":true,"adbApproval":{"code":"c0de","verifier":"v3rifier"}}""",
          bodies.single(),
        )
        val serial = out.toString().trim()
        assertTrue(Regex("127\\.0\\.0\\.1:\\d+").matches(serial), serial)
        assertEquals(listOf(listOf("connect", serial), listOf("disconnect", serial)), adbCalls)
        assertEquals(1, deleted.get())
        assertTrue("the session ended" in err.toString(), err.toString())
      }

      test("no session is asked for until one is allowed") {
        val remote =
          RemoteAdb(
            RemoteServer("http://127.0.0.1:${service.address.port}", RemoteAuth.Anonymous),
            PrintStream(out),
            PrintStream(err),
            approve = { throw IOException("not allowed") },
            adb = { error("not asked") },
          )
        assertFailsWith<IOException> { remote.run("demo", null, null, 0, true) }
        assertTrue(bodies.isEmpty())
      }

      test("the adb server it may start is given no credentials") {
        val env =
          mutableMapOf(
            "ANDROID_SIMULATOR_ADMIN_TOKEN" to "x",
            "ANDROID_SIMULATOR_TOKEN" to "y",
            "ANDROID_HOME" to "/sdk",
          )
        RemoteAdb.withoutCredentials(env)
        assertEquals(mapOf("ANDROID_HOME" to "/sdk"), env.toMap())
      }

      test("without adb, or asked not to, it says how to connect") {
        remote { null }.run("demo", null, null, 0, true)
        assertTrue("adb connect ${out.toString().trim()}" in err.toString(), err.toString())
        assertEquals(1, adbCalls.size, "nothing to disconnect")

        adbCalls.clear()
        stages += listOf("live", "live")
        remote { error("not asked") }.run("demo", null, null, 0, false)
        assertTrue(adbCalls.isEmpty())
      }

      test("a service that knows no adb is not left with a session nobody wanted") {
        started = ""
        val e = assertFailsWith<IOException> { remote { null }.run("demo", null, null, 0, true) }
        assertTrue("without remote adb" in e.message!!, e.message)
        assertEquals(1, deleted.get())
      }
    }
}

private class RemoteAdbFixture {
  /** The session's stages, one a status read, then gone. */
  val stages = CopyOnWriteArrayList(listOf("starting", "live", "live"))

  var started = """"adbPath":"/x","""

  val bodies = CopyOnWriteArrayList<String>()

  val deleted = AtomicInteger()

  val adbCalls = CopyOnWriteArrayList<List<String>>()

  val out = ByteArrayOutputStream()

  val err = ByteArrayOutputStream()

  val service: HttpServer =
    HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
      createContext("/") { ex ->
        val body = ex.requestBody.readBytes().decodeToString()
        val (status, answer) =
          when (ex.requestMethod) {
            "POST" -> {
              bodies += body
              201 to
                """{$started"sessionId":"abc","secret":"s3cret","appId":"demo","mode":"phone",
                "devices":["phone"],"tier":"viewer"}"""
            }
            "DELETE" -> {
              deleted.incrementAndGet()
              204 to ""
            }
            else ->
              stages.removeFirstOrNull()?.let { 200 to """{"stage":"$it"}""" }
                ?: (404 to """{"code":"simulator_session_unknown"}""")
          }
        ex.sendResponseHeaders(status, if (answer.isEmpty()) -1 else answer.length.toLong())
        ex.responseBody.use { if (answer.isNotEmpty()) it.write(answer.toByteArray()) }
      }
      start()
    }

  fun tearDown() = service.stop(0)

  fun remote(adb: (List<String>) -> String?) =
    RemoteAdb(
      RemoteServer("http://127.0.0.1:${service.address.port}", RemoteAuth.Anonymous),
      PrintStream(out),
      PrintStream(err),
      approve = { RemoteServer.AdbApproval("c0de", "v3rifier") },
      adb = {
        adbCalls += it
        adb(it)
      },
      pollMillis = 5,
      watchMillis = 5,
    )
}
