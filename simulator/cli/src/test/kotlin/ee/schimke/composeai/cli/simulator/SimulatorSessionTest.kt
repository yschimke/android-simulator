package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

val SimulatorSessionTest by testSuite {
  test("parses cli flags and raw json commands") {
    val tap = SimulatorSession.parseCmdCliArgs(listOf("tap", "--text", "Settings"))
    assertEquals(SimulatorSession.DEFAULT_SESSION, tap.session)
    assertEquals("tap", tap.command["cmd"]?.jsonPrimitive?.content)
    assertEquals("Settings", tap.command["text"]?.jsonPrimitive?.content)

    val numericText = SimulatorSession.parseCmdCliArgs(listOf("tap", "--text", "12345"))
    assertTrue(numericText.command["text"]?.jsonPrimitive?.isString == true)
    assertEquals("12345", numericText.command["text"]?.jsonPrimitive?.content)

    val numericFind =
      SimulatorSession.parseCmdCliArgs(
        listOf("find", "--textContains", "42", "--desc", "99", "--resourceId", "100"),
      )
    assertTrue(numericFind.command["textContains"]?.jsonPrimitive?.isString == true)
    assertEquals("42", numericFind.command["textContains"]?.jsonPrimitive?.content)
    assertTrue(numericFind.command["desc"]?.jsonPrimitive?.isString == true)
    assertEquals("99", numericFind.command["desc"]?.jsonPrimitive?.content)
    assertTrue(numericFind.command["resourceId"]?.jsonPrimitive?.isString == true)
    assertEquals("100", numericFind.command["resourceId"]?.jsonPrimitive?.content)

    val watchCmd =
      SimulatorSession.parseCmdCliArgs(
        listOf(
          "--session",
          "pair",
          "--device",
          "watch",
          "--timeout",
          "5000",
          "swipe",
          "--x1",
          "100",
          "--y1=200",
          "x2=300",
          "--smooth",
        ),
      )
    assertEquals("pair", watchCmd.session)
    assertEquals(5_000L, watchCmd.timeoutMs)
    assertEquals("swipe", watchCmd.command["cmd"]?.jsonPrimitive?.content)
    assertEquals("watch", watchCmd.command["device"]?.jsonPrimitive?.content)
    assertEquals(100, watchCmd.command["x1"]?.jsonPrimitive?.int)
    assertEquals(200, watchCmd.command["y1"]?.jsonPrimitive?.int)
    assertEquals(300, watchCmd.command["x2"]?.jsonPrimitive?.int)
    assertEquals(true, watchCmd.command["smooth"]?.jsonPrimitive?.boolean)

    val raw =
      SimulatorSession.parseCmdCliArgs(
        listOf("--device", "watch", """{"cmd":"dataLayer","action":"send"}"""),
      )
    assertEquals("dataLayer", raw.command["cmd"]?.jsonPrimitive?.content)
    assertEquals("send", raw.command["action"]?.jsonPrimitive?.content)
    assertEquals("watch", raw.command["device"]?.jsonPrimitive?.content)

    val nested =
      SimulatorSession.parseCmdCliArgs(
        listOf("startActivity", "--intent", """{"action":"android.intent.action.VIEW"}"""),
      )
    assertEquals(
      "android.intent.action.VIEW",
      nested.command["intent"]?.jsonObject?.get("action")?.jsonPrimitive?.content,
    )
  }

  test("sessions directory is the owners alone") {
    val parent = Files.createTempDirectory("sim-session-perms").toFile()
    try {
      // Made under a group- and world-writable umask's modes, then narrowed.
      val dir = File(parent, "sessions").apply { mkdirs() }
      Files.setPosixFilePermissions(
        dir.toPath(),
        java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx"),
      )
      SimulatorSession.ownerOnlyDir(dir)
      assertEquals(
        "rwx------",
        java.nio.file.attribute.PosixFilePermissions.toString(
          Files.getPosixFilePermissions(dir.toPath()),
        ),
      )
      // And a directory that does not exist yet is made that way.
      val fresh = SimulatorSession.ownerOnlyDir(File(parent, "new/sessions"))
      assertEquals(
        "rwx------",
        java.nio.file.attribute.PosixFilePermissions.toString(
          Files.getPosixFilePermissions(fresh.toPath()),
        ),
      )
    } finally {
      parent.deleteRecursively()
    }
  }

  test("forwards cli distribution system properties and linux X11 opens") {
    val props =
      mapOf(
        "composeai.cli.appHome" to "/opt/android-simulator",
        "composeai.cli.launcher" to "/usr/bin/android-simulator",
        "composeai.cli.skikoDir" to "",
      )
    assertEquals(
      listOf(
        "-Dcomposeai.cli.appHome=/opt/android-simulator",
        "-Dcomposeai.cli.launcher=/usr/bin/android-simulator",
      ),
      SimulatorSession.forwardedJvmArgs(
        includeX11Opens = false,
        properties = props::get,
        osName = "Linux",
      ),
    )
    assertEquals(
      listOf(
        "-Dcomposeai.cli.appHome=/opt/android-simulator",
        "-Dcomposeai.cli.launcher=/usr/bin/android-simulator",
        "--add-opens=java.desktop/sun.awt.X11=ALL-UNNAMED",
      ),
      SimulatorSession.forwardedJvmArgs(
        includeX11Opens = true,
        properties = props::get,
        osName = "Linux",
      ),
    )
    assertEquals(
      listOf(
        "-Dcomposeai.cli.appHome=/opt/android-simulator",
        "-Dcomposeai.cli.launcher=/usr/bin/android-simulator",
      ),
      SimulatorSession.forwardedJvmArgs(
        includeX11Opens = true,
        properties = props::get,
        osName = "Mac OS X",
      ),
    )
  }

  test("daemon demultiplexes async events and matches replies by id") {
    val dir = Files.createTempDirectory("sim-session-test").toFile()
    val socket = File(dir, "test.sock")
    val script =
      File(dir, "fake_sim.py").apply {
        writeText(
          """
          import json, sys

          def emit(obj):
              sys.stdout.write(json.dumps(obj) + "\n")
              sys.stdout.flush()

          sys.stderr.write("[phone] boot line 1\n")
          sys.stderr.write("[watch] boot line 2\n")
          sys.stderr.flush()

          emit({"event": "launch", "apps": ["phone", "watch"]})
          emit({"device": "phone", "event": "ready", "activity": "MainActivity"})
          emit({"device": "watch", "event": "ready", "activity": "WearActivity"})

          for line in sys.stdin:
              line = line.strip()
              if not line:
                  continue
              req = json.loads(line)
              # Emit unsolicited async events before replying, to verify demultiplexing.
              emit({"device": req.get("device", "phone"), "event": "activity", "name": "SettingsActivity"})
              emit({"device": "watch", "event": "datalayer", "path": "/sync"})
              emit({"id": req["id"], "ok": True, "echo": req["cmd"], "device": req.get("device", "phone")})
          """
            .trimIndent(),
        )
      }

    val daemon =
      SimulatorSession.Daemon("test", socket) {
        ProcessBuilder("python3", "-u", script.absolutePath).start()
      }
    try {
      daemon.start()
      // Wait for socket to be bound and ready.
      val ready =
        SimulatorSession.request(
          socket,
          buildJsonObject {
            put("op", "waitReady")
            put("timeoutMs", 10_000L)
          },
        )
      assertEquals(true, ready["ok"]?.jsonPrimitive?.boolean)
      assertEquals("test", ready["session"]?.jsonPrimitive?.content)
      val apps = ready["apps"]?.jsonArray?.map { it.jsonPrimitive.content }
      assertEquals(listOf("phone", "watch"), apps)

      // Send a command: unsolicited events arrive first, but reply must match id.
      val reply =
        SimulatorSession.request(
          socket,
          buildJsonObject {
            put("op", "cmd")
            put(
              "command",
              buildJsonObject {
                put("cmd", "tap")
                put("text", "Settings")
                put("device", "phone")
              },
            )
            put("timeoutMs", 5_000L)
          },
        )
      assertEquals(true, reply["ok"]?.jsonPrimitive?.boolean)
      assertEquals("tap", reply["echo"]?.jsonPrimitive?.content)
      assertNotNull(reply["id"]?.jsonPrimitive?.contentOrNull)

      // Buffered async events include launch, ready, activity, and datalayer.
      val eventsRes =
        SimulatorSession.request(
          socket,
          buildJsonObject {
            put("op", "events")
            put("event", "datalayer")
          },
        )
      val dlEvents = eventsRes["events"]?.jsonArray.orEmpty()
      assertEquals(1, dlEvents.size)
      assertEquals("/sync", dlEvents.first().jsonObject["path"]?.jsonPrimitive?.content)
      val lastSeq = eventsRes["lastSeq"]!!.jsonPrimitive.long
      assertTrue(lastSeq >= 4L)

      // Querying since lastSeq returns empty list.
      val sinceRes =
        SimulatorSession.request(
          socket,
          buildJsonObject {
            put("op", "events")
            put("since", lastSeq)
          },
        )
      assertEquals(JsonArray(emptyList()), sinceRes["events"])

      // Logs filtering by device.
      assertEquals(listOf("[watch] boot line 2"), logsOnceThere(socket, "watch"))

      // Stop shuts down cleanly and removes socket.
      val stopRes = SimulatorSession.request(socket, buildJsonObject { put("op", "stop") })
      assertEquals(true, stopRes["ok"]?.jsonPrimitive?.boolean)
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
      while (socket.exists() && System.nanoTime() < deadline) {
        Thread.sleep(50)
      }
      assertFalse(socket.exists())
    } finally {
      daemon.close()
      dir.deleteRecursively()
    }
  }

  test("a stopping session says so and is waited out") {
    val dir = Files.createTempDirectory("sim-session-stop").toFile()
    val socket = File(dir, "stop.sock")
    // A simulator slow to go: it ignores stdin closing, so the daemon waits out its grace period.
    val script =
      File(dir, "slow_sim.py").apply {
        writeText(
          """
          import json, sys, time
          sys.stdout.write(json.dumps({"event": "ready"}) + "\n")
          sys.stdout.flush()
          sys.stdin.read()
          time.sleep(60)
          """
            .trimIndent(),
        )
      }
    val daemon =
      SimulatorSession.Daemon("stop", socket) {
        ProcessBuilder("python3", "-u", script.absolutePath).start()
      }
    try {
      daemon.start()
      SimulatorSession.request(
        socket,
        buildJsonObject {
          put("op", "waitReady")
          put("timeoutMs", 10_000L)
        },
      )
      val stopRes = SimulatorSession.request(socket, buildJsonObject { put("op", "stop") })
      assertEquals(true, stopRes["ok"]?.jsonPrimitive?.boolean)

      // Answered, but not gone: a `start` now must not take it for a running session.
      val status = SimulatorSession.request(socket, buildJsonObject { put("op", "status") })
      assertEquals(true, status["stopping"]?.jsonPrimitive?.boolean)
      val cmd =
        SimulatorSession.request(
          socket,
          buildJsonObject {
            put("op", "cmd")
            put("command", buildJsonObject { put("cmd", "ping") })
          },
        )
      assertEquals(false, cmd["ok"]?.jsonPrimitive?.boolean)
      assertTrue(cmd["error"]!!.jsonPrimitive.content.contains("stopping"))

      assertTrue(SimulatorSession.awaitStopped(socket, SimulatorSession.STOP_TIMEOUT_MS))
      assertFalse(socket.exists())
    } finally {
      daemon.close()
      dir.deleteRecursively()
    }
  }

  test("a socket nothing answers on is stopped and left alone") {
    val dir = Files.createTempDirectory("sim-session-stale").toFile()
    try {
      // Left for a `start` to delete: a new daemon may be binding it.
      val stale = File(dir, "stale.sock").apply { writeText("") }
      assertTrue(SimulatorSession.awaitStopped(stale, 1_000L))
      assertTrue(stale.exists())
    } finally {
      dir.deleteRecursively()
    }
  }

  test("another session in the stopped ones place ends the wait") {
    val dir = Files.createTempDirectory("sim-session-replaced").toFile()
    val socket = File(dir, "replaced.sock")
    val script =
      File(dir, "sim.py").apply {
        writeText(
          """
          import json, sys
          sys.stdout.write(json.dumps({"event": "ready"}) + "\n")
          sys.stdout.flush()
          sys.stdin.read()
          """
            .trimIndent(),
        )
      }
    // A running session, as another client's `start` leaves one on the socket a `stop` watches.
    val daemon =
      SimulatorSession.Daemon("replaced", socket) {
        ProcessBuilder("python3", "-u", script.absolutePath).start()
      }
    try {
      daemon.start()
      SimulatorSession.request(
        socket,
        buildJsonObject {
          put("op", "waitReady")
          put("timeoutMs", 10_000L)
        },
      )
      val started = System.nanoTime()
      assertTrue(SimulatorSession.awaitStopped(socket, SimulatorSession.STOP_TIMEOUT_MS))
      assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(2))
      // Its socket is the new session's, and stays.
      assertTrue(socket.exists())
    } finally {
      daemon.close()
      dir.deleteRecursively()
    }
  }

  test("a stop is stopping from its answer before it closes") {
    val dir = Files.createTempDirectory("sim-session-answered").toFile()
    val socket = File(dir, "answered.sock")
    val script =
      File(dir, "sim.py").apply {
        writeText(
          """
          import json, sys
          sys.stdout.write(json.dumps({"event": "ready"}) + "\n")
          sys.stdout.flush()
          sys.stdin.read()
          """
            .trimIndent(),
        )
      }
    val daemon =
      SimulatorSession.Daemon("answered", socket) {
        ProcessBuilder("python3", "-u", script.absolutePath).start()
      }
    // The stop's thread, descheduled after its answer and before close() begins.
    val answered = java.util.concurrent.CountDownLatch(1)
    val release = java.util.concurrent.CountDownLatch(1)
    daemon.afterStopAnswered = {
      answered.countDown()
      release.await(10, TimeUnit.SECONDS)
    }
    try {
      daemon.start()
      SimulatorSession.request(
        socket,
        buildJsonObject {
          put("op", "waitReady")
          put("timeoutMs", 10_000L)
        },
      )
      SimulatorSession.request(socket, buildJsonObject { put("op", "stop") })
      assertTrue(answered.await(5, TimeUnit.SECONDS))
      val status = SimulatorSession.request(socket, buildJsonObject { put("op", "status") })
      assertEquals(true, status["stopping"]?.jsonPrimitive?.boolean)
      release.countDown()
      assertTrue(SimulatorSession.awaitStopped(socket, SimulatorSession.STOP_TIMEOUT_MS))
      assertFalse(socket.exists())
    } finally {
      release.countDown()
      daemon.close()
      dir.deleteRecursively()
    }
  }

  test("daemon matches qualified device log prefixes") {
    val dir = Files.createTempDirectory("sim-session-qualified-logs").toFile()
    val socket = File(dir, "test.sock")
    val script =
      File(dir, "fake_sim.py").apply {
        writeText(
          """
          import json, sys

          def emit(obj):
              sys.stdout.write(json.dumps(obj) + "\n")
              sys.stdout.flush()

          sys.stderr.write("[phone/com.example.debug] phone log\n")
          sys.stderr.write("[phone2] other device log\n")
          sys.stderr.write("[watch] watch log\n")
          sys.stderr.flush()

          emit({"event": "launch", "apps": ["phone/com.example.debug", "watch"]})
          emit({"device": "phone/com.example.debug", "event": "ready", "activity": "MainActivity"})
          emit({"device": "watch", "event": "ready", "activity": "WearActivity"})

          for _ in sys.stdin:
              pass
          """
            .trimIndent(),
        )
      }

    val daemon =
      SimulatorSession.Daemon("test", socket) {
        ProcessBuilder("python3", "-u", script.absolutePath).start()
      }
    try {
      daemon.start()
      val ready =
        SimulatorSession.request(
          socket,
          buildJsonObject {
            put("op", "waitReady")
            put("timeoutMs", 10_000L)
          },
        )
      assertEquals(true, ready["ok"]?.jsonPrimitive?.boolean)

      assertEquals(listOf("[phone/com.example.debug] phone log"), logsOnceThere(socket, "phone"))
    } finally {
      daemon.close()
      dir.deleteRecursively()
    }
  }

  test("coerces scalar and repeated permissions flags to arrays") {
    val single =
      SimulatorSession.parseCmdCliArgs(
        listOf("permissions", "--grant", "android.permission.POST_NOTIFICATIONS"),
      )
    assertEquals(
      listOf("android.permission.POST_NOTIFICATIONS"),
      single.command["grant"]?.jsonArray?.map { it.jsonPrimitive.content },
    )

    val repeated =
      SimulatorSession.parseCmdCliArgs(
        listOf(
          "permissions",
          "--grant",
          "android.permission.CAMERA",
          "--grant=android.permission.RECORD_AUDIO",
          "--deny",
          "android.permission.POST_NOTIFICATIONS",
        ),
      )
    assertEquals(
      listOf("android.permission.CAMERA", "android.permission.RECORD_AUDIO"),
      repeated.command["grant"]?.jsonArray?.map { it.jsonPrimitive.content },
    )
    assertEquals(
      listOf("android.permission.POST_NOTIFICATIONS"),
      repeated.command["deny"]?.jsonArray?.map { it.jsonPrimitive.content },
    )

    val jsonArray =
      SimulatorSession.parseCmdCliArgs(
        listOf("permissions", "--grant", """["android.permission.CAMERA"]"""),
      )
    assertEquals(
      listOf("android.permission.CAMERA"),
      jsonArray.command["grant"]?.jsonArray?.map { it.jsonPrimitive.content },
    )
  }

  test("standalone wear session reports watch device name") {
    val dir = Files.createTempDirectory("sim-session-wear-test").toFile()
    val socket = File(dir, "wear.sock")
    val script =
      File(dir, "fake_wear.py").apply {
        writeText(
          """
          import json, sys
          sys.stdout.write(json.dumps({"event": "ready", "formFactor": "wear", "activity": "WearActivity"}) + "\n")
          sys.stdout.flush()
          for _ in sys.stdin:
              pass
          """
            .trimIndent(),
        )
      }
    val daemon =
      SimulatorSession.Daemon("wear-test", socket) {
        ProcessBuilder("python3", "-u", script.absolutePath).start()
      }
    try {
      daemon.start()
      val ready =
        SimulatorSession.request(
          socket,
          buildJsonObject {
            put("op", "waitReady")
            put("timeoutMs", 10_000L)
          },
        )
      assertEquals(true, ready["ok"]?.jsonPrimitive?.boolean)
      assertEquals(listOf("watch"), ready["apps"]?.jsonArray?.map { it.jsonPrimitive.content })
      assertEquals(
        "wear",
        ready["ready"]
          ?.jsonObject
          ?.get("watch")
          ?.jsonObject
          ?.get("formFactor")
          ?.jsonPrimitive
          ?.content,
      )
      SimulatorSession.request(socket, buildJsonObject { put("op", "stop") })
    } finally {
      daemon.close()
      dir.deleteRecursively()
    }
  }
}

/**
 * The device's stderr lines, once there are any. The daemon reads stderr and stdout on separate
 * threads, so a `ready` event on stdout can arrive before the stderr written ahead of it.
 */
private fun logsOnceThere(socket: File, device: String): List<String>? {
  val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
  while (true) {
    val lines =
      SimulatorSession.request(
          socket,
          buildJsonObject {
            put("op", "logs")
            put("device", device)
          },
        )["lines"]
        ?.jsonArray
        ?.map { it.jsonPrimitive.content }
    if (!lines.isNullOrEmpty() || System.nanoTime() >= deadline) return lines
    Thread.sleep(50)
  }
}
