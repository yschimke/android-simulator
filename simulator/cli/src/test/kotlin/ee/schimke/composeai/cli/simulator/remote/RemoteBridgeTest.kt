package ee.schimke.composeai.cli.simulator.remote

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import de.infix.testBalloon.framework.core.testSuite
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.io.PipedReader
import java.io.PipedWriter
import java.io.PrintStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import kotlin.concurrent.thread
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * `remote run`'s bridge and `remote pull`'s download, against a simulator service played by a local
 * server with no WebSocket (as behind a proxy that drops upgrades): the session's stages, `ready`,
 * commands answered with the caller's ids, a local screenshot, and the session ended at the end.
 */
val RemoteBridgeTest by testSuite {
  testFixture { RemoteBridgeFixture() } closeWith
    {
      tearDown()
    } asContextForEach
    {
      test("a session with no socket is bridged over REST, its replies carrying the caller's ids") {
        val stdout = Lines()
        val stderr = ByteArrayOutputStream()
        val input = PipedWriter()
        val reader = PipedReader(input)
        val bridge =
          RemoteBridge(
            RemoteServer(base, RemoteAuth.Bearer("t0k", "octocat")),
            out = PrintStream(stdout, true),
            err = PrintStream(stderr, true),
            pollMillis = 20,
          )
        val exit = AtomicInteger(-1)
        val runner = thread { exit.set(bridge.run("demo", "paired", null, reader.buffered())) }
        fun send(line: String) {
          input.write(line + "\n")
          input.flush()
        }

        // Sent before the session is live: held, then sent once it is.
        send("""{"id":"early","cmd":"hierarchy","device":"watch"}""")
        val remote = stdout.next()
        assertEquals("remote", remote["event"]!!.jsonPrimitive.content)
        assertEquals("abc", remote["sessionId"]!!.jsonPrimitive.content)
        assertFalse("s3cret" in remote.toString(), "the secret is never printed")
        val launch = stdout.until { it["event"]?.jsonPrimitive?.content == "launch" }
        assertEquals("""["phone","watch"]""", launch["apps"].toString())
        val readyPhone = stdout.next()
        assertEquals("ready", readyPhone["event"]!!.jsonPrimitive.content)
        assertEquals("com.example.phone", readyPhone["package"]!!.jsonPrimitive.content)
        assertEquals("540", readyPhone["width"]!!.jsonPrimitive.content)
        assertEquals("watch", stdout.next()["device"]!!.jsonPrimitive.content)
        val early = stdout.until { "id" in it }
        assertEquals("early", early["id"]!!.jsonPrimitive.content)
        assertEquals("watch", early["device"]!!.jsonPrimitive.content)

        send("""{"id":7,"cmd":"tap","text":"Sign in"}""")
        val tap = stdout.until { "id" in it }
        assertEquals("7", tap["id"]!!.jsonPrimitive.content)
        assertEquals("true", tap["ok"]!!.jsonPrimitive.content)
        val sent = commands.last()
        assertEquals(
          """{"cmd":"tap","text":"Sign in"}""",
          sent.toString(),
          "no id or type on the wire",
        )

        send("""{"id":8,"cmd":"shell","command":"id"}""")
        val refused = stdout.until { "id" in it }
        assertEquals("false", refused["ok"]!!.jsonPrimitive.content)
        assertTrue("not a command" in refused["error"].toString())

        // A screenshot to a local path is fetched and written here; the service never sees the
        // path.
        val shot = File(dir, "out/shot.png")
        send("""{"id":9,"cmd":"screenshot","device":"phone","path":"${shot.path}"}""")
        val shotReply = stdout.until { "id" in it }
        assertEquals("true", shotReply["ok"]!!.jsonPrimitive.content, shotReply.toString())
        assertEquals("4", shotReply["result"]!!.jsonObject["width"]!!.jsonPrimitive.content)
        assertContentEquals(png, shot.readBytes())
        // And with no path it is in the reply, as a local simulator's.
        send("""{"id":11,"cmd":"screenshot"}""")
        val inline =
          stdout.until { "id" in it }["result"]!!.jsonObject["png"]!!.jsonPrimitive.content
        assertContentEquals(png, java.util.Base64.getDecoder().decode(inline))
        assertTrue(commands.none { it["cmd"]?.jsonPrimitive?.content == "screenshot" })

        send("""{"id":10,"cmd":"quit"}""")
        runner.join(10_000)
        assertEquals(0, exit.get())
        assertEquals(1, deleted.get(), "the session is ended")
        assertTrue("Using REST" in stderr.toString(), stderr.toString())
      }

      test("end of input ends the session, unless asked to keep it") {
        for (keep in listOf(false, true)) {
          deleted.set(0)
          statusCalls.set(0)
          val input = PipedWriter()
          val reader = PipedReader(input)
          val stdout = Lines()
          val bridge =
            RemoteBridge(
              RemoteServer(base, RemoteAuth.Anonymous),
              out = PrintStream(stdout, true),
              err = PrintStream(ByteArrayOutputStream(), true),
              keep = keep,
              transport = RemoteBridge.Transport.REST,
              pollMillis = 20,
            )
          val runner = thread { bridge.run("demo", null, null, reader.buffered()) }
          stdout.until { it["event"]?.jsonPrimitive?.content == "ready" }
          input.close()
          runner.join(10_000)
          assertEquals(if (keep) 0 else 1, deleted.get(), "keep=$keep")
        }
      }

      test("an app or mode the server does not offer is refused before anything starts") {
        val err = ByteArrayOutputStream()
        val bridge =
          RemoteBridge(
            RemoteServer(base, RemoteAuth.Anonymous),
            out = PrintStream(ByteArrayOutputStream(), true),
            err = PrintStream(err, true),
          )
        assertEquals(1, bridge.run("other", null, null, "".reader().buffered()))
        assertTrue("apps you can start: demo" in err.toString(), err.toString())
        assertEquals(1, bridge.run("demo", "car", null, "".reader().buffered()))
        assertEquals(0, statusCalls.get())
      }

      test("a download is kept only when it is the APK the server named") {
        val server = RemoteServer(base, RemoteAuth.Anonymous)
        apkSha = null
        assertFailsWith<java.io.IOException> { server.downloadApk("demo", "phone", null, dir) }
        apkSha = "0".repeat(64)
        val wrong =
          assertFailsWith<java.io.IOException> { server.downloadApk("demo", "phone", null, dir) }
        assertTrue("SHA-256" in wrong.message!!)
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".apk") }, "nothing kept")

        val file = File(dir, "probe").apply { writeBytes(apk) }
        apkSha = RemoteServer.sha256(file)
        val got = server.downloadApk("demo", "phone", "v1.2", dir)
        assertContentEquals(apk, got.file.readBytes())
        assertEquals("com.example.phone", got.packageName)
        assertEquals("v1.2", got.version)
        assertEquals("demo-phone-v1.2-${apkSha!!.take(12)}.apk", got.file.name)
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".part") })
      }

      test("a server is an https origin, or http on this machine") {
        assertEquals("https://sim.coo.ee", RemoteServer.normalizeUrl("sim.coo.ee"))
        assertEquals("https://sim.coo.ee", RemoteServer.normalizeUrl("https://SIM.coo.ee/"))
        assertEquals("https://sim.example:8443", RemoteServer.normalizeUrl("sim.example:8443"))
        assertEquals("http://127.0.0.1:8080", RemoteServer.normalizeUrl("http://127.0.0.1:8080"))
        assertEquals("http://localhost:1", RemoteServer.normalizeUrl("http://localhost:1"))
        for (bad in
          listOf(
            "http://sim.coo.ee",
            "https://sim.coo.ee/api",
            "https://u:p@sim.coo.ee",
            "ftp://x",
            "",
          )) {
          assertFailsWith<IllegalArgumentException>(bad) { RemoteServer.normalizeUrl(bad) }
        }
      }

      test("a saved sign-in is per server, the owner's alone, and the environment comes first") {
        val credentials = RemoteCredentials(File(dir, "config/android-simulator/remote.json"))
        val future = System.currentTimeMillis() + 60_000
        credentials.save(
          "https://sim.example",
          RemoteCredentials.Entry("tok", "octocat", future),
          makeDefault = true,
        )
        credentials.save(
          "https://old.example",
          RemoteCredentials.Entry("old", "octocat", 1),
          makeDefault = false,
        )
        assertEquals("https://sim.example", credentials.defaultServer())
        runCatching {
          val mode = Files.getPosixFilePermissions(credentials.file.toPath())
          assertEquals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"), mode)
        }
        fun command(env: Map<String, String> = emptyMap()) =
          RemoteCommand(emptyList(), env = env, credentials = credentials, launchLocal = {})

        assertEquals("https://sim.example", command().serverUrl(emptyList()))
        assertEquals(
          "https://other.example",
          command(mapOf("ANDROID_SIMULATOR_SERVER" to "other.example")).serverUrl(emptyList()),
        )
        assertEquals(
          "https://flag.example",
          command().serverUrl(listOf("--server", "flag.example")),
        )

        assertEquals(
          RemoteAuth.Bearer("tok", "octocat"),
          command().auth("https://sim.example", emptyList()),
        )
        assertEquals(
          RemoteAuth.Anonymous,
          command().auth("https://old.example", emptyList()),
          "expired",
        )
        assertEquals(RemoteAuth.Anonymous, command().auth("https://none.example", emptyList()))
        assertEquals(
          RemoteAuth.Bearer("env", null),
          command(mapOf("ANDROID_SIMULATOR_TOKEN" to "env"))
            .auth("https://sim.example", emptyList()),
        )
        val adminFile = File(dir, "admin").apply { writeText("adm1n\n") }
        assertEquals(
          RemoteAuth.Operator("adm1n"),
          command(mapOf("ANDROID_SIMULATOR_TOKEN" to "env"))
            .auth("https://sim.example", listOf("--admin-token-file", adminFile.path)),
        )
        assertEquals(
          RemoteAuth.Operator("op"),
          command(mapOf("ANDROID_SIMULATOR_ADMIN_TOKEN" to "op"))
            .auth("https://sim.example", emptyList()),
        )
        assertFalse("adm1n" in RemoteAuth.Operator("adm1n").toString(), "a token is never logged")

        assertTrue(credentials.remove("https://sim.example"))
        assertFalse(credentials.remove("https://sim.example"))
        assertNull(credentials.entry("https://sim.example"))
        assertEquals("https://sim.example", credentials.defaultServer())
      }

      test("a shared session's link is its server, session and token, and nothing else is one") {
        assertEquals(
          Triple("https://sim.coo.ee", "abc-1", "tok_2"),
          RemoteServer.agentLink(" https://sim.coo.ee/agent#abc-1.tok_2\n"),
        )
        for (bad in
          listOf(
            "https://sim.coo.ee/agent",
            "https://sim.coo.ee/agent#abc",
            "https://sim.coo.ee/session/abc",
            "https://a@evil.example/x/agent#abc.tok",
            "http://sim.coo.ee/agent#abc.tok",
          )) {
          assertFailsWith<IllegalArgumentException>(bad) { RemoteServer.agentLink(bad) }
        }
      }

      test("attaching by link drives the shared session and leaves it running") {
        val stdout = Lines()
        val input = PipedWriter()
        val reader = PipedReader(input).buffered()
        val runner = thread {
          RemoteCommand(emptyList()) { error("nothing runs here") }
            .attach(listOf("-", "--name", "Claude"), reader, PrintStream(stdout, true))
        }
        input.write("$base/agent#abc.s3cret\n")
        input.write("""{"id":7,"cmd":"tap","x":1,"y":2}""" + "\n")
        input.flush()
        val reply = stdout.until { "id" in it }
        assertEquals("7", reply["id"]!!.jsonPrimitive.content)
        assertEquals("true", reply["ok"]!!.jsonPrimitive.content, reply.toString())
        assertEquals("tap", commands.single()["cmd"]?.jsonPrimitive?.content)
        assertEquals(listOf<String?>("Claude"), agentNames.distinct())
        input.close()
        runner.join(10_000)
        assertFalse(runner.isAlive)
        assertEquals(0, deleted.get(), "the person's session is left running")
      }

      test("commands piped into a shared session are answered before it is left") {
        val out = ByteArrayOutputStream()
        val input =
          listOf(
            "$base/agent#abc.s3cret",
            """{"id":1,"cmd":"tap","x":1,"y":2}""",
            """{"id":2,"cmd":"screenshot"}""",
            """{"id":3,"cmd":"screenshot","vision":"deuteranopia"}""",
          )
        RemoteCommand(emptyList()) { error("nothing runs here") }
          .attach(listOf("-"), input.joinToString("\n").reader().buffered(), PrintStream(out, true))
        val replies =
          out
            .toString(Charsets.UTF_8)
            .lines()
            .filter { it.isNotBlank() }
            .map { RemoteServer.parse(it).jsonObject }
            .filter { "id" in it }
            .associate { it["id"]!!.jsonPrimitive.content to it["ok"]!!.jsonPrimitive.content }
        // The server's screenshot has no such filter, so an ordinary one is not given for it.
        assertEquals(mapOf("1" to "true", "2" to "true", "3" to "false"), replies.toSortedMap())
        assertEquals(0, deleted.get())
      }
    }
}

private class RemoteBridgeFixture {
  val dir: File = Files.createTempDirectory("remote").toFile()

  val commands = CopyOnWriteArrayList<JsonObject>()

  val agentNames = CopyOnWriteArrayList<String?>()

  val deleted = AtomicInteger()

  val statusCalls = AtomicInteger()

  var apkSha: String? = null

  val apk = byteArrayOf(80, 75, 3, 4, 1, 2, 3)

  val png =
    ByteArrayOutputStream()
      .also { ImageIO.write(BufferedImage(4, 3, BufferedImage.TYPE_INT_RGB), "png", it) }
      .toByteArray()

  val service: HttpServer =
    HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
      createContext("/") { ex -> handle(ex) }
      start()
    }

  fun tearDown() = service.stop(0)

  val base
    get() = "http://127.0.0.1:${service.address.port}"

  fun handle(ex: HttpExchange) {
    val path = ex.requestURI.path
    val method = ex.requestMethod
    val secretOk = ex.requestHeaders.getFirst(RemoteServer.SECRET_HEADER) == "s3cret"
    fun send(status: Int, body: ByteArray, type: String = "application/json") {
      ex.responseHeaders.add("Content-Type", type)
      ex.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
      if (body.isNotEmpty()) ex.responseBody.use { it.write(body) } else ex.close()
    }
    fun json(status: Int, text: String) = send(status, text.toByteArray())
    val api = RemoteServer.API
    when {
      method == "GET" && path == "$api/apps" ->
        json(
          200,
          """[{"appId":"demo","modes":["phone","watch","paired"],"downloadable":true,
             "packages":{"phone":"com.example.phone","watch":"com.example.watch"}}]""",
        )
      method == "POST" && path == "$api/apps/demo/sessions" -> {
        val body = ex.requestBody.readBytes().decodeToString()
        val mode = RemoteServer.parse(body).jsonObject["mode"]?.jsonPrimitive?.content ?: "phone"
        val devices = if (mode == "paired") """["phone","watch"]""" else """["$mode"]"""
        json(
          201,
          """{"sessionId":"abc","secret":"s3cret","appId":"demo","mode":"$mode",
             "devices":$devices,"tier":"viewer"}""",
        )
      }
      path == "$api/sessions/abc" && !secretOk ->
        json(404, """{"code":"simulator_session_unknown"}""")
      method == "GET" && path == "$api/sessions/abc" -> {
        val stage = if (statusCalls.incrementAndGet() < 2) "booting" else "live"
        json(
          200,
          """{"stage":"$stage","label":"x","devices":["phone","watch"],"displays":{"phone":{"widthPx":540,"heightPx":960,
             "round":false},"watch":{"widthPx":454,"heightPx":454,"round":true}}}""",
        )
      }
      method == "DELETE" && path == "$api/sessions/abc" -> {
        deleted.incrementAndGet()
        send(204, ByteArray(0))
      }
      method == "POST" && path == "$api/sessions/abc/commands" && secretOk -> {
        val command = RemoteServer.parse(ex.requestBody.readBytes().decodeToString()).jsonObject
        commands += command
        agentNames += ex.requestHeaders.getFirst(RemoteServer.AGENT_NAME_HEADER)
        if (command["cmd"]?.jsonPrimitive?.content == "shell") {
          json(422, """{"type":"result","ok":false,"error":"\"shell\" is not a command"}""")
        } else {
          json(200, """{"type":"result","ok":true,"result":{"done":${command}}}""")
        }
      }
      method == "GET" && path == "$api/sessions/abc/screenshot" && secretOk ->
        send(200, png, "image/png")
      method == "GET" && path.startsWith("$api/apps/demo/apks/") -> {
        apkSha?.let { ex.responseHeaders.add(RemoteServer.APK_SHA256_HEADER, it) }
        ex.responseHeaders.add(RemoteServer.APK_PACKAGE_HEADER, "com.example.phone")
        ex.responseHeaders.add(RemoteServer.APK_VERSION_HEADER, "v1.2")
        send(200, apk, "application/vnd.android.package-archive")
      }
      else -> json(404, """{"code":"not_found","reason":"no $method $path"}""")
    }
  }
}

/** What the bridge prints, a line at a time. */
private class Lines : OutputStream() {
  val lines = LinkedBlockingQueue<String>()
  private val buffer = ByteArrayOutputStream()

  @Synchronized
  override fun write(b: Int) {
    if (b == '\n'.code) {
      lines += buffer.toString(Charsets.UTF_8)
      buffer.reset()
    } else buffer.write(b)
  }

  fun next(): JsonObject {
    val line = lines.poll(10, TimeUnit.SECONDS) ?: error("no line from the bridge")
    return RemoteServer.parse(line).jsonObject
  }

  /** The next line [match] accepts, skipping others. */
  fun until(match: (JsonObject) -> Boolean): JsonObject {
    while (true) next().let { if (match(it)) return it }
  }
}
