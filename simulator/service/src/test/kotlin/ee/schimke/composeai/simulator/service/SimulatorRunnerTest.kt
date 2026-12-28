package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * `sim-web` and `sim-run` over a real Unix socket: the runner holds the simulators, the web side
 * holds only the socket, and a session never outlives the connection that started it.
 */
val SimulatorRunnerTest by testSuite {
  testFixture { SimulatorRunnerFixture() } closeWith
    {
      cleanUp()
      dir.toFile().deleteRecursively()
    } asContextForEach
    {
      test("a session runs in the runner, with its events, commands and controls") {
        runner()
        val web = RemoteSimulatorRuntime(socket, onLog = {}).closing()
        assertEquals(SimulatorRuntime.Availability.Ready, web.availability())
        assertEquals(listOf("/srv/sim-run"), web.hostRoots(), "the runner's roots, for redaction")
        val events = LinkedBlockingQueue<Pair<SimulatorDevice, JsonObject>>()
        val apk = apk()
        val process = web.start(launch(apk)) { device, event -> events += device to event }
        val (device, ready) = assertNotNull(events.poll(10, TimeUnit.SECONDS))
        assertEquals(SimulatorDevice.PHONE, device)
        assertEquals("ready", ready["event"]!!.jsonPrimitive.content)
        // The runner ran it, from its own copy of the APK, verified by content.
        val started = fake.launches.single()
        assertEquals(
          setOf("confetti-app.dev", "sessionize.com"),
          started.allowHosts,
          "over the wire",
        )
        assertTrue(started.hostApproval, "over the wire")
        assertTrue(!started.builtInFirebaseAuth, "over the wire")
        assertEquals(launch(apk).launchState, started.launchState, "over the wire")
        assertEquals(
          apk.readBytes().toList(),
          started.apks.getValue(SimulatorDevice.PHONE).readBytes().toList(),
        )
        assertTrue(
          started.apks
            .getValue(SimulatorDevice.PHONE)
            .path
            .startsWith(dir.resolve("store").toString()),
        )
        val answer = process.command(SimulatorDevice.PHONE, buildJsonObject { put("cmd", "info") })
        assertEquals("com.example.phone", answer!!.jsonObject["package"]!!.jsonPrimitive.content)
        process.pause()
        assertTrue(fake.processes.single().paused)
        process.resume()
        assertFalse(fake.processes.single().paused)
        assertEquals(listOf("boom at /srv/simulator/state/log"), process.stderrTail())
        assertTrue(process.alive)
        process.close()
        assertTrue(fake.processes.single().closed)
        assertFalse(process.alive)
      }

      test("a command the simulator refuses is refused on the web side too") {
        runner()
        val web = RemoteSimulatorRuntime(socket, onLog = {}).closing()
        val process = web.start(launch(apk())) { _, _ -> }
        fake.processes.single().closed = true
        assertFailsWith<SimulatorCommandException> {
          process.command(SimulatorDevice.PHONE, buildJsonObject { put("cmd", "info") })
        }
      }

      test("an exit in the runner ends the session on the web side") {
        runner()
        val web = RemoteSimulatorRuntime(socket, onLog = {}).closing()
        val process = web.start(launch(apk())) { _, _ -> }
        fake.processes.single().closed = true
        val deadline = System.currentTimeMillis() + 10_000
        while (process.alive && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertFalse(process.alive)
      }

      test("how a simulator died, and an app's memory, cross the runner") {
        runner()
        val web = RemoteSimulatorRuntime(socket, onLog = {}).closing()
        val process = web.start(launch(apk()).copy(memoryMb = 2_048)) { _, _ -> }
        assertEquals(2_048, fake.launches.single().memoryMb)
        val died =
          ee.schimke.composeai.simulator.launch.ProcessDeath(
            exitCode = 137,
            signal = "SIGKILL",
            outOfMemory = true,
            reason = "the simulator ran out of memory.",
          )
        fake.processes.single().death = died
        fake.processes.single().closed = true
        val deadline = System.currentTimeMillis() + 10_000
        while (process.alive && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertFalse(process.alive)
        assertEquals(died, process.death())
      }

      test("sessions end when the web side's connection does") {
        runner()
        val web = RemoteSimulatorRuntime(socket, onLog = {})
        val process = web.start(launch(apk())) { _, _ -> }
        web.close()
        assertFalse(process.alive)
        val deadline = System.currentTimeMillis() + 10_000
        while (!fake.processes.single().closed && System.currentTimeMillis() < deadline) {
          Thread.sleep(50)
        }
        assertTrue(fake.processes.single().closed, "nothing outlives the sim-web that started it")
      }

      test("an APK is kept only when its bytes are the SHA-256 they were sent as") {
        runner()
        // A file named for one SHA-256 that holds other bytes: the runner refuses it.
        val liar =
          dir.resolve("0".repeat(64) + ".apk").toFile().apply {
            writeBytes(SimulatorFixtures.phoneApk())
          }
        val web = RemoteSimulatorRuntime(socket, onLog = {}).closing()
        val refused =
          assertFailsWith<SimulatorCommandException> { web.start(launch(liar)) { _, _ -> } }
        assertTrue("SHA-256" in refused.message!!, refused.message)
        assertTrue(fake.launches.isEmpty())
        assertFalse(dir.resolve("store/" + "0".repeat(64) + ".apk").toFile().exists())
      }

      test("the runner refuses what is not a request it knows") {
        runner()
        SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
          channel.connect(UnixDomainSocketAddress.of(socket.toPath()))
          val out = java.io.DataOutputStream(RunnerWire.output(channel))
          val input = java.io.DataInputStream(RunnerWire.input(channel))
          for ((id, body) in
            listOf(
              1L to
                """{"id":1,"op":"start","session":"../x","mode":"phone","apks":{},"network":"offline"}""",
              2L to """{"id":2,"op":"hasApk","sha":"../../etc/passwd"}""",
              3L to """{"id":3,"op":"command","session":"nope","device":"phone","command":{}}""",
              4L to """{"id":4,"op":"shell"}""",
            )) {
            val bytes = body.toByteArray()
            out.writeInt(bytes.size)
            out.write(bytes)
            out.flush()
            val reply = assertNotNull(RunnerWire.read(input))
            assertEquals(id, reply["id"]!!.jsonPrimitive.content.toLong())
            assertEquals("false", reply["ok"]!!.jsonPrimitive.content, body)
          }
          // A frame longer than the cap ends the connection, before anything is allocated for it.
          out.writeInt(RunnerWire.MAX_FRAME + 1)
          out.flush()
          assertEquals(null, runCatching { RunnerWire.read(input) }.getOrNull())
        }
        assertTrue(fake.launches.isEmpty())
      }

      test(
        "the runner refuses to start holding a secret, and the web side needs none of the jail",
      ) {
        val env =
          mapOf(
            "SIM_RUNNER_SOCKET" to socket.path,
            "SIM_SANDBOX" to "none",
            "SIM_ALLOW_UNSANDBOXED" to "1",
          )
        val runnerConfig =
          SimulatorServiceConfig.fromEnv(env, defaultStateDir = { dir.toFile() }, runner = true)
        assertEquals(socket, runnerConfig.runnerSocket)
        for (secret in SimulatorServiceConfig.RUNNER_FORBIDDEN) {
          val refused =
            assertFailsWith<IllegalArgumentException> {
              SimulatorServiceConfig.fromEnv(
                env + (secret to "x".repeat(40)),
                defaultStateDir = { dir.toFile() },
                runner = true,
              )
            }
          assertTrue(secret in refused.message!!, refused.message)
        }
        // The web side, with a runner, starts without a jail or a distribution of its own.
        val web =
          SimulatorService.start(
              SimulatorServiceConfig.fromEnv(
                mapOf(
                  "SIM_ADMIN_TOKEN" to "t".repeat(SimulatorServiceConfig.MIN_ADMIN_TOKEN_CHARS),
                  "SIM_RUNNER_SOCKET" to socket.path,
                ),
                defaultStateDir = { dir.toFile() },
              ),
              onLog = {},
            )
            .closing()
        assertTrue(web.simulator.sessions.runtime is RemoteSimulatorRuntime)
      }

      test("a start that finishes after its connection closed is ended, not left running") {
        val slow = SlowStarts()
        SimulatorRunner(slow, apkStore = dir.resolve("store").toFile(), onLog = {})
          .serve(socket)
          .closing()
        val web = RemoteSimulatorRuntime(socket, onLog = {})
        val starting = Thread {
          runCatching { web.start(launch(apk())) { _, _ -> } }
        }
          .apply { start() }
        assertTrue(slow.entered.await(10, TimeUnit.SECONDS))
        web.close()
        slow.release.countDown()
        starting.join(10_000)
        val deadline = System.currentTimeMillis() + 10_000
        while (fake.processes.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        while (!fake.processes.single().closed && System.currentTimeMillis() < deadline) Thread
          .sleep(
            20,
          )
        assertTrue(fake.processes.single().closed, "a late start ends with its connection")
      }

      test("a start that times out on the web side is cancelled in the runner") {
        val slow = SlowStarts()
        SimulatorRunner(slow, apkStore = dir.resolve("store").toFile(), onLog = {})
          .serve(socket)
          .closing()
        val web = RemoteSimulatorRuntime(socket, onLog = {}, startTimeoutMillis = 300).closing()
        assertFailsWith<SimulatorCommandException> { web.start(launch(apk())) { _, _ -> } }
        slow.release.countDown()
        val deadline = System.currentTimeMillis() + 10_000
        while (fake.processes.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        while (!fake.processes.single().closed && System.currentTimeMillis() < deadline) Thread
          .sleep(
            20,
          )
        assertTrue(fake.processes.single().closed, "what the timed-out start started is ended")
      }

      test("two sessions starting the same new APK at once both start") {
        runner()
        val web = RemoteSimulatorRuntime(socket, onLog = {}).closing()
        // Larger than a chunk, so both would be mid-upload together.
        val big =
          dir.resolve("big.apk").toFile().apply {
            writeBytes(SimulatorFixtures.phoneApk() + ByteArray(3 * RunnerWire.APK_CHUNK))
          }
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val threads =
          listOf("a", "b").map { id ->
            Thread {
              runCatching { web.start(launch(big, id)) { _, _ -> } }.onFailure { errors += it }
            }
          }
        threads.forEach { it.start() }
        threads.forEach { it.join(30_000) }
        assertEquals(emptyList(), errors.map { it.message })
        assertEquals(2, fake.launches.size)
      }

      test("device setups cross the wire, and the runner checks them again") {
        val setups =
          mapOf(
            SimulatorDevice.PHONE to SimulatorDeviceSetup(profile = "tablet"),
            SimulatorDevice.WATCH to SimulatorDeviceSetup(profile = "watch-small", sdk = 34),
            SimulatorDevice.TV to SimulatorDeviceSetup(profile = "tv"),
          )
        assertEquals(setups, SimulatorRunner.setupsOf(SimulatorRunner.setupsJson(setups)))
        fun refused(json: String) =
          assertFailsWith<IllegalArgumentException> {
            SimulatorRunner.setupsOf(
              kotlinx.serialization.json.Json.parseToJsonElement(json).jsonObject,
            )
          }
        refused("""{"phone":{"profile":"watch-small"}}""")
        refused("""{"watch":{"sdk":21}}""")
        refused("""{"unknown":{}}""")
      }

      test("an adb connection is bytes both ways on a connection of its own") {
        runner()
        val web = RemoteSimulatorRuntime(socket, onLog = {}).closing()
        web.availability()
        assertNull(web.adbUnavailableReason())
        val process = web.start(launch(apk()).copy(adb = true)) { _, _ -> }
        assertTrue(fake.launches.single().adb, "over the wire")

        val host = process.connectAdb().closing()
        val device = assertNotNull(fake.processes.single().adb.poll(5, TimeUnit.SECONDS)).closing()
        device.say("CNXN")
        assertEquals("CNXN", host.hear(4))
        host.say("OPEN")
        assertEquals("OPEN", device.hear(4))
        // The session's own requests still go by, on theirs.
        assertNotNull(
          process.command(SimulatorDevice.PHONE, buildJsonObject { put("cmd", "info") }),
        )

        device.close()
        assertEquals("", host.hear(1), "the device's end closes this one")
        assertTrue(process.alive)
      }

      test("a session that is no adb device, or a full runner, refuses the connection") {
        runner()
        val web = RemoteSimulatorRuntime(socket, onLog = {}).closing()
        val plain = web.start(launch(apk())) { _, _ -> }
        val refused = assertFailsWith<SimulatorCommandException> { plain.connectAdb() }
        assertTrue("not an adb device" in refused.message!!, refused.message)

        val device = web.start(launch(apk(), "s2").copy(adb = true)) { _, _ -> }
        // The refused connection may still be counted for a moment.
        val open = mutableListOf<SocketChannel>()
        assertFailsWith<SimulatorCommandException> {
          repeat(SimulatorRunner.MAX_CONNECTIONS + 1) { open += device.connectAdb().closing() }
        }
        assertTrue(open.size >= SimulatorSessions.MAX_ADB_CONNECTIONS, "${open.size}")
      }

      test("a runner's other backends are offered, and one is asked for over the wire") {
        fake.others = listOf(fake.apksim, fake.apksim.copy(id = "other", unavailable = "not here"))
        runner()
        val web = RemoteSimulatorRuntime(socket, onLog = {}).closing()
        assertEquals(emptyList(), web.backends())
        web.availability()
        assertEquals(fake.others, web.backends())
        val events = LinkedBlockingQueue<JsonObject>()
        web.start(launch(apk()).copy(backend = "apksim")) { _, event -> events += event }
        assertEquals("apksim", fake.launches.single().backend)
        val ready = assertNotNull(events.poll(5, TimeUnit.SECONDS))
        assertTrue("tap" in assertNotNull(SimulatorCapabilities.of(ready)).commands)
        assertFailsWith<SimulatorCommandException> {
          web.start(launch(apk(), "s2").copy(backend = "none")) { _, _ -> }
        }
      }

      test("a runner without adb says so") {
        fake.adbReason = "no jail"
        runner()
        val web = RemoteSimulatorRuntime(socket, onLog = {}).closing()
        assertNotNull(web.adbUnavailableReason(), "not known before it is asked, so not offered")
        web.availability()
        assertEquals("no jail", web.adbUnavailableReason())
      }
    }
}

private class SimulatorRunnerFixture {
  val dir: Path = createTempDirectory()

  val closeables = mutableListOf<AutoCloseable>()

  fun cleanUp() {
    closeables.reversed().forEach { runCatching { it.close() } }
  }

  fun <T : AutoCloseable> T.closing(): T = also { closeables += it }

  val fake = FakeSimulatorRuntime(roots = listOf("/srv/sim-run"))

  /** A short path: a Unix socket's is at most about 108 bytes, and @TempDir's can be long. */
  val socket: File by lazy {
    Files.createTempDirectory(Path.of("/tmp"), "sr")
      .toFile()
      .also { it.deleteOnExit() }
      .resolve("run.sock")
  }

  fun runner() =
    SimulatorRunner(fake, apkStore = dir.resolve("store").toFile(), onLog = {})
      .serve(socket)
      .closing()

  fun apk(name: String = "app.apk"): File =
    dir.resolve(name).toFile().apply { writeBytes(SimulatorFixtures.phoneApk()) }

  fun launch(apk: File, id: String = "s1") =
    SimulatorLaunch(
      sessionId = id,
      mode = SimulatorMode.PHONE,
      apks = mapOf(SimulatorDevice.PHONE to apk),
      network = "wifi",
      launcher = false,
      allowHosts = setOf("sessionize.com", "confetti-app.dev"),
      hostApproval = true,
      builtInFirebaseAuth = false,
      launchState =
        buildJsonObject { put("genai", buildJsonObject { put("status", "available") }) },
    )

  /** [fake], whose starts wait for [release]: a cold conversion, as long as a test needs. */
  inner class SlowStarts : SimulatorRuntime by fake {
    val release = java.util.concurrent.CountDownLatch(1)
    val entered = java.util.concurrent.CountDownLatch(1)

    override fun start(
      launch: SimulatorLaunch,
      onEvent: (SimulatorDevice, JsonObject) -> Unit,
    ): SimulatorProcess {
      entered.countDown()
      release.await(30, TimeUnit.SECONDS)
      return fake.start(launch, onEvent)
    }
  }

  fun SocketChannel.say(text: String) {
    val bytes = java.nio.ByteBuffer.wrap(text.toByteArray())
    while (bytes.hasRemaining()) write(bytes)
  }

  fun SocketChannel.hear(count: Int): String =
    RunnerWire.input(this).readNBytes(count).decodeToString()
}
