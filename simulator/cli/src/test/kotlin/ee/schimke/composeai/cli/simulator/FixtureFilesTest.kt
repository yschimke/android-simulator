package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** A `--state` file's launcher keys: `launch` flags and `services`, around its device sections. */
val FixtureFilesTest by testSuite {
  testFixture { FixtureFilesFixture() } asContextForEach
    {
      test("a file covers devices and the launch from one document") {
        val pool =
          file(
            "pool.yaml",
            """
            name: at the pool
            launch:
              launcher: true
              browser: host
              formFactor: phone
            battery: { level: 40, plugged: none }
            network: { mode: offline }
            location: { lat: 59.437, lng: 24.7536 }
            bluetooth:
              - { op: advertise, address: "C0:FF:EE:00:00:01", name: "MeshCore-SIM1", serviceUuids: ["6e400001-b5a3-f393-e0a9-e50e24dcca9e"] }
              - { op: connect, address: "A4:C1:38:00:5A:02", name: "OpenSwim Pro", battery: 70 }
            usb:
              - { op: attach, vendorId: "05E3", productId: "0761", product: "SWIM PRO", storage: { label: "SWIM PRO" } }
            auth: { email: swimmer@example.com }
            """
              .trimIndent(),
          )
        val resolved = StateFiles.resolve(listOf(pool))
        val state = Json.parseToJsonElement(resolved.state!!).jsonObject
        assertEquals(
          listOf("battery", "network", "location", "bluetooth", "usb", "auth"),
          state.keys.filter { it !in setOf("schema", "name") },
        )
        assertNull(state["launch"])
        assertEquals(
          listOf("advertise", "connect"),
          state["bluetooth"]!!.jsonArray.map { it.jsonObject["op"]!!.jsonPrimitive.content },
        )
        assertEquals(
          mapOf(
            "--launcher" to emptyList(),
            "--browser" to listOf("host"),
            "--form-factor" to listOf("phone"),
          ),
          resolved.launch,
        )
      }

      test("the command line wins over a file and a later file over an earlier one") {
        val base =
          file("base.yaml", "launch:\n  browser: host\n  launcher: true\n  network: cellular\n")
        val top =
          file(
            "top.json",
            """{"include":"base.yaml","launch":{"network":"wifi","launcher":false}}""",
          )
        val resolved = StateFiles.resolve(listOf(top))
        assertEquals(
          mapOf("--browser" to listOf("host"), "--network" to listOf("wifi")),
          resolved.launch,
        )
        assertEquals(
          listOf("app.apk", "--browser", "device", "--network", "wifi"),
          StateFiles.withLaunchFlags(listOf("app.apk", "--browser", "device"), resolved.launch),
        )
        assertEquals(
          listOf("--browser=script", "--network", "wifi"),
          StateFiles.withLaunchFlags(listOf("--browser=script"), resolved.launch),
        )
      }

      test("a snapshot is a launch flag and a scenario shorthand") {
        val fixture = file("snap.yaml", "launch:\n  fromSnapshot: onboarded\n")
        assertEquals(
          mapOf("--from-snapshot" to listOf("onboarded")),
          StateFiles.resolve(listOf(fixture)).launch,
        )
        val scenario =
          ee.schimke.composeai.simulator.scenario.ScenarioRunner.parseScenarioFile(
            file("s.yaml", "snapshot: fixtures/cart\nsteps:\n  - wait: 10\n"),
          )
        assertEquals(
          File(dir, "fixtures/cart").path,
          scenario.launch!!["from-snapshot"]!!.toString().trim('"'),
        )
      }

      test("a launch key must be a documented flag and not one that picks files") {
        val typo = file("typo.yaml", "launch:\n  lanucher: true\n")
        val e = assertFailsWith<IllegalArgumentException> { StateFiles.resolve(listOf(typo)) }
        assertTrue("--lanucher" in e.message.orEmpty(), e.message)
        val state = file("state.yaml", "launch:\n  state: other.yaml\n")
        val f = assertFailsWith<IllegalArgumentException> { StateFiles.resolve(listOf(state)) }
        assertTrue("include" in f.message.orEmpty(), f.message)
        val nested = file("nested.yaml", "devices:\n  watch:\n    launch:\n      launcher: true\n")
        assertFailsWith<IllegalArgumentException> { StateFiles.resolve(listOf(nested)) }
      }

      test("services parse relative to their file and a later one of the same name replaces it") {
        File(dir, "ha").mkdirs()
        file(
          "ha/base.yaml",
          """
          services:
            - name: homeassistant
              command: [docker, run, --rm, -p, "8123:8123", ghcr.io/home-assistant/home-assistant:stable]
              ready: { url: "http://127.0.0.1:8123/manifest.json", timeoutSeconds: 300 }
              setup:
                - [python3, onboard.py]
                - "echo onboarded"
              stop: [docker, stop, ha-sim]
            - name: api
              ready: { port: 9000 }
          """
            .trimIndent(),
        )
        val top =
          file(
            "top.yaml",
            """
            include: ha/base.yaml
            services:
              - name: api
                command: python3 -m http.server 9001
                dir: www
                env: { MODE: test }
                ready: { port: 9001 }
                reuse: false
            """
              .trimIndent(),
          )
        val services = StateFiles.resolve(listOf(top)).services
        assertEquals(listOf("homeassistant", "api"), services.map { it.name })
        val ha = services[0]
        assertEquals(File(dir, "ha").canonicalFile, ha.dir.canonicalFile)
        assertEquals(
          listOf(listOf("python3", "onboard.py"), listOf("sh", "-c", "echo onboarded")),
          ha.setup,
        )
        assertEquals(300_000, ha.ready!!.timeoutMs)
        assertEquals(listOf("docker", "stop", "ha-sim"), ha.stop)
        val api = services[1]
        assertEquals(listOf("sh", "-c", "python3 -m http.server 9001"), api.command)
        assertEquals(File(dir, "www").canonicalFile, api.dir.canonicalFile)
        assertEquals(mapOf("MODE" to "test"), api.env)
        assertEquals(9001, api.ready!!.port)
        assertFalse(api.reuse)
      }

      test("a peer runs from its files directory or a dir relative to it") {
        File(dir, "sim/fixtures").mkdirs()
        val fixture =
          file(
            "sim/fixtures/radio.yaml",
            """
            peer:
              - { name: radio, dir: .., command: [python3, radio.py], addresses: ["C0:FF:EE:12:34:56"] }
              - { name: sensor, command: sensor.sh, events: [ready] }
            """
              .trimIndent(),
          )
        val peers =
          Json.parseToJsonElement(StateFiles.merge(listOf(fixture))!!)
            .jsonObject["peer"]!!
            .jsonArray
        assertEquals(
          listOf(File(dir, "sim").canonicalPath, File(dir, "sim/fixtures").canonicalPath),
          peers.map { File(it.jsonObject["dir"]!!.jsonPrimitive.content).canonicalPath },
        )
        assertEquals("python3", peers[0].jsonObject["command"]!!.jsonArray[0].jsonPrimitive.content)
      }

      test("network routes and replay paths resolve relative to state file") {
        val sub = File(dir, "net").apply { mkdirs() }
        val body = File(sub, "profile.json").apply { writeText("{\"partial\":true}") }
        val har =
          File(sub, "traffic.har").apply {
            writeText("{\"log\":{\"version\":\"1.2\",\"entries\":[]}}")
          }
        val state =
          file(
            "net/faults.yaml",
            """
        schema: android-simulator-state/v1
        launch:
          networkReplay: ${har.path}
          networkReplayMiss: pass
        network:
          replay: traffic.har
          routes:
            - match: { url: "*/v1/profile" }
              respond: { status: 200, bodyFile: profile.json }
        """,
          )
        val resolved = StateFiles.resolve(listOf(state))
        assertEquals(
          mapOf("--network-replay" to listOf(har.path), "--network-replay-miss" to listOf("pass")),
          resolved.launch,
        )
        val root = Json.parseToJsonElement(resolved.state!!).jsonObject
        val net = root["network"]!!.jsonArray[0].jsonObject
        assertEquals(har.canonicalPath, File(net["replay"]!!.jsonPrimitive.content).canonicalPath)
        val route = net["routes"]!!.jsonArray[0].jsonObject
        val bodyFile = route["respond"]!!.jsonObject["bodyFile"]!!.jsonPrimitive.content
        assertEquals(body.canonicalPath, File(bodyFile).canonicalPath)
      }

      test("a service needs something to start or wait for") {
        val bad = file("bad.yaml", "services:\n  - name: nothing\n")
        val e = assertFailsWith<IllegalArgumentException> { StateFiles.resolve(listOf(bad)) }
        assertTrue("nothing" in e.message.orEmpty(), e.message)
        val unknown =
          file("unknown.yaml", "services:\n  - { name: x, ready: { port: 1 }, image: y }\n")
        val f = assertFailsWith<IllegalArgumentException> { StateFiles.resolve(listOf(unknown)) }
        assertTrue("image" in f.message.orEmpty(), f.message)
      }

      test("a service starts until ready is set up and stops on close") {
        val port = freePort()
        val www = File(dir, "www").apply { mkdirs() }
        File(www, "health").writeText("ok")
        val spec =
          FixtureServices.Spec(
            name = "web",
            command = listOf("python3", "-m", "http.server", "$port", "--bind", "127.0.0.1"),
            dir = www,
            env = mapOf("FIXTURE" to "yes"),
            ready =
              FixtureServices.Ready(url = "http://127.0.0.1:$port/health", timeoutMs = 30_000),
            setup = listOf(listOf("sh", "-c", "echo \$FIXTURE > setup-ran")),
            stop = null,
            reuse = true,
          )
        val running = FixtureServices.start(listOf(spec), File(dir, "logs"))
        assertTrue(FixtureServices.isReady(spec.ready!!))
        assertTrue(running.startedHere("web"))
        assertEquals("yes", File(www, "setup-ran").readText().trim())
        running.close()
        assertFalse(FixtureServices.isReady(spec.ready!!))
      }

      test("a service that already answers is reused and not set up again") {
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
          val spec =
            FixtureServices.Spec(
              name = "running",
              command = listOf("sh", "-c", "exit 3"),
              dir = dir,
              env = emptyMap(),
              ready = FixtureServices.Ready(port = server.localPort, timeoutMs = 5_000),
              setup = listOf(listOf("sh", "-c", "touch reused-setup")),
              stop = null,
              reuse = true,
            )
          FixtureServices.start(listOf(spec), File(dir, "logs")).use { running ->
            assertFalse(running.startedHere("running"))
          }
          assertFalse(File(dir, "reused-setup").exists())
        }
      }

      test("a service whose setup fails is stopped with its stop command") {
        val port = freePort()
        val spec =
          FixtureServices.Spec(
            name = "half-set-up",
            command = listOf("python3", "-m", "http.server", "$port", "--bind", "127.0.0.1"),
            dir = dir,
            env = emptyMap(),
            ready = FixtureServices.Ready(port = port, timeoutMs = 30_000),
            setup = listOf(listOf("sh", "-c", "echo seeding failed; exit 1")),
            stop = listOf("sh", "-c", "touch stop-ran"),
            reuse = true,
          )
        val e =
          assertFailsWith<IllegalStateException> {
            FixtureServices.start(listOf(spec), File(dir, "logs"))
          }
        assertTrue("seeding failed" in e.message.orEmpty(), e.message)
        assertFalse(FixtureServices.isReady(spec.ready!!))
        assertTrue(File(dir, "stop-ran").exists())
      }

      test("a child that ignores sigterm outliving its shell is killed") {
        val pidFile = File(dir, "child.pid")
        val stubborn =
          "import os, signal, time; signal.signal(signal.SIGTERM, signal.SIG_IGN); " +
            "open('${pidFile.path}', 'w').write(str(os.getpid())); time.sleep(600)"
        val shell = ProcessBuilder("sh", "-c", "python3 -c \"$stubborn\" & wait").start()
        val deadline = System.currentTimeMillis() + 10_000
        while (pidFile.length() == 0L && System.currentTimeMillis() < deadline) Thread.sleep(50)
        val child = ProcessHandle.of(pidFile.readText().trim().toLong()).get()
        FixtureServices.terminate(shell.toHandle(), graceMs = 1_000)
        assertFalse(shell.isAlive)
        child.onExit().get(5, java.util.concurrent.TimeUnit.SECONDS)
        assertFalse(child.isAlive)
      }

      test("a setup step still running is ended when the launch stops") {
        val running = FixtureServices.Running()
        val step = ProcessBuilder("sleep", "600").start()
        val registered = java.util.concurrent.CountDownLatch(1)
        val waiting = Thread {
          running.whileRunning(step) {
            registered.countDown()
            step.waitFor()
          }
        }
          .apply { start() }
        assertTrue(registered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        running.close()
        waiting.join(10_000)
        assertFalse(step.isAlive)
      }

      test("a second stop waits for the first to finish stopping the services") {
        val running = FixtureServices.Running()
        val server = ProcessBuilder("sleep", "600").start()
        val stopped = File(dir, "slow-stop-done")
        val spec =
          FixtureServices.Spec(
            name = "slow-stop",
            command = listOf("sleep", "600"),
            dir = dir,
            env = emptyMap(),
            ready = null,
            setup = emptyList(),
            stop = listOf("sh", "-c", "sleep 1; touch ${stopped.path}"),
            reuse = true,
          )
        running.add(FixtureServices.Started(spec, server, null))
        // The shutdown hook and a failing start() closing at once: the one that finds nothing left
        // must still return only once the services are stopped.
        val first = Thread { running.close() }.apply { start() }
        Thread.sleep(200)
        running.close()
        assertTrue(stopped.exists())
        assertFalse(server.isAlive)
        first.join(10_000)
      }

      test("a service that exits before it is ready fails with its log") {
        val spec =
          FixtureServices.Spec(
            name = "broken",
            command = listOf("sh", "-c", "echo missing config; exit 2"),
            dir = dir,
            env = emptyMap(),
            ready = FixtureServices.Ready(port = freePort(), timeoutMs = 10_000),
            setup = emptyList(),
            stop = null,
            reuse = true,
          )
        val e =
          assertFailsWith<IllegalStateException> {
            FixtureServices.start(listOf(spec), File(dir, "logs"))
          }
        assertTrue("broken exited (status 2)" in e.message.orEmpty(), e.message)
        assertTrue("missing config" in e.message.orEmpty(), e.message)
      }
    }
}

private class FixtureFilesFixture {
  val dir = kotlin.io.path.createTempDirectory("fixture").toFile().apply { deleteOnExit() }

  fun file(name: String, text: String): File = File(dir, name).apply { writeText(text) }

  fun freePort() = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
}
