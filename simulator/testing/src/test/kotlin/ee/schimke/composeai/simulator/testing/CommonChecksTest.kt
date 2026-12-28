package ee.schimke.composeai.simulator.testing

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.launch.AppSimulatorApp
import ee.schimke.composeai.simulator.launch.AppSimulatorDevice
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

val CommonChecksTest by testSuite {
  testFixture { CommonChecksFixture() } asContextForEach
    {
      test("a clickable is named by its own label or the first label inside it") {
        // Compose's unmerged tree: a clickable Row, then its Text; an icon button with a
        // description;
        // a clickable with nothing inside it; a label after it that is outside its bounds.
        val nodes =
          listOf(
            node(text = "Title", bounds = listOf(0, 0, 540, 40)),
            node(clickable = true, bounds = listOf(0, 100, 540, 200)),
            node(text = "Podcasts", bounds = listOf(20, 120, 300, 160)),
            node(text = "Pocket Casts, Libro.fm", bounds = listOf(20, 160, 500, 190)),
            node(desc = "Settings", clickable = true, bounds = listOf(480, 0, 540, 40)),
            node(clickable = true, bounds = listOf(0, 300, 100, 340)),
            node(text = "Outside", bounds = listOf(200, 300, 400, 340)),
          )
        val checks = CommonChecks(Simulator(NoSession, EventLog()), File("unused"))
        assertEquals(listOf("Podcasts", "Settings"), checks.clickableLabels(nodes))
      }

      test("permission results come from each events results") {
        fun result(permission: String, by: String) = buildJsonObject {
          put("permission", permission)
          put("granted", false)
          put("by", by)
          put("reason", "$permission by $by")
        }
        val events =
          listOf(
            buildJsonObject {
              put("event", "permissions")
              put("state", "answered")
              put(
                "results",
                JsonArray(
                  listOf(
                    result("android.permission.ACCESS_FINE_LOCATION", "ignored"),
                    result("android.permission.CAMERA", "policy"),
                  ),
                ),
              )
            },
            buildJsonObject { put("event", "activity") },
          )
        val checks = CommonChecks(Simulator(NoSession, EventLog()), File("unused"))
        val results = checks.permissionResults(events)
        assertEquals(2, results.size)
        assertEquals(
          listOf("android.permission.ACCESS_FINE_LOCATION"),
          results
            .filter { it["by"]!!.jsonPrimitive.content == "ignored" }
            .map { it["permission"]!!.jsonPrimitive.content },
        )
      }

      test("junit xml counts each outcome and escapes messages") {
        val file = File.createTempFile("checks", ".xml").apply { deleteOnExit() }
        writeJUnitXml(
          "check app",
          listOf(
            CheckResult("firstFrame", CheckOutcome.PASSED, "MainActivity", durationMillis = 1500),
            CheckResult(
              "navigation",
              CheckOutcome.FAILED,
              "\"BLE\": Back went to <null>\nsecond line",
            ),
            CheckResult("notifications", CheckOutcome.SKIPPED, "none posted"),
          ),
          file,
        )
        val xml = file.readText()
        assertTrue("tests=\"3\" failures=\"1\" errors=\"0\" skipped=\"1\"" in xml, xml)
        assertTrue(
          "<failure message=\"&quot;BLE&quot;: Back went to &lt;null&gt;\">" in xml,
          xml,
        )
        assertTrue("<skipped message=\"none posted\"/>" in xml, xml)
        assertTrue("name=\"firstFrame\" time=\"1.5\"" in xml, xml)
      }

      test("a cli session answers commands forwards events and passes the control flag") {
        val events = CopyOnWriteArrayList<JsonObject>()
        CliSession(fakeCli + listOf("app.apk"), onEvent = { _, e -> events += e }).use { session ->
          assertTrue(session.awaitReady(10_000))
          assertEquals("fake.app", session.onScreen(AppSimulatorDevice.PHONE).packageName)
          val result =
            session.command(AppSimulatorDevice.PHONE, buildJsonObject { put("cmd", "info") })
              as JsonObject
          assertEquals("info", result["cmd"]!!.jsonPrimitive.content)
          assertEquals("[\"app.apk\",\"--control\",\"stdio\"]", result["argv"].toString())
          val failure =
            assertFailsWith<IllegalStateException> {
              session.command(AppSimulatorDevice.PHONE, buildJsonObject { put("cmd", "fail") })
            }
          assertTrue("it failed" in failure.message!!, failure.message)
          // An app sharing the device is named `<device>/<package>` once an event has named it so.
          val other =
            ee.schimke.composeai.simulator.launch.AppSimulatorApp(
              AppSimulatorDevice.PHONE,
              "other.app",
            )
          fun deviceFor(cmd: String) =
            (session.command(other, buildJsonObject { put("cmd", cmd) }) as JsonObject)["device"]
              .toString()
          assertEquals("null", deviceFor("installed"))
          assertEquals("\"phone/other.app\"", deviceFor("permissions"))
          // A process of its own is named by its process name, whether or not it has spoken yet.
          val remote =
            ee.schimke.composeai.simulator.launch.AppSimulatorApp(
              AppSimulatorDevice.PHONE,
              "fake.app",
              "fake.app:remote",
            )
          assertEquals(
            "\"phone/fake.app:remote\"",
            (session.command(remote, buildJsonObject { put("cmd", "info") }) as JsonObject)[
                "device"]
              .toString(),
          )
          // Its `foreground` event put it on screen.
          assertEquals("other.app", session.onScreen(AppSimulatorDevice.PHONE).packageName)
          val deadline = System.currentTimeMillis() + 5000
          while (
            events.none { it["event"]!!.jsonPrimitive.content == "echo" } &&
              System.currentTimeMillis() < deadline
          ) {
            Thread.sleep(20)
          }
          assertEquals(
            listOf("ready", "echo"),
            events.map { it["event"]!!.jsonPrimitive.content }.take(2),
          )
        }
      }

      test("a cli session has the apps the cli announces and waits for each devices launched app") {
        // No --pair: the watch comes from the CLI's `launch` event (an `--app watch:…`, a fixture).
        val cli =
          listOf(
            "python3",
            "-c",
            """
            import json, sys, time
            def say(m): print(json.dumps(m), flush=True)
            say({"event": "launch", "apps": ["phone/a.b", "phone/c.d", "watch"]})
            say({"event": "ready", "device": "phone/a.b", "package": "a.b"})
            # phone/c.d shares the phone: installed, not launched, it sends no ready.
            time.sleep(1.5)
            say({"event": "ready", "device": "watch", "package": "w.x"})
            for line in sys.stdin:
                c = json.loads(line)
                say({"id": c["id"], "ok": True, "result": {}})
                if c["cmd"] == "quit": break
            """
              .trimIndent(),
          )
        CliSession(cli, onEvent = { _, _ -> }).use { session ->
          assertEquals(false, session.awaitReady(500), "the watch is not ready yet")
          assertTrue(session.awaitReady(10_000))
          assertEquals(listOf(AppSimulatorDevice.PHONE, AppSimulatorDevice.WATCH), session.devices)
          assertEquals(
            listOf("phone" to "a.b", "phone" to "c.d", "watch" to "w.x"),
            session.apps.map { it.device.id to it.packageName },
          )
        }
      }

      test("a cli session charges each app with its own jvm and follows its start and exit") {
        // As `--pair` with an on-demand app: each app's "JVM" is a child process of the CLI's,
        // named
        // by `started` (its pid) and `exited`.
        val cli =
          listOf(
            "python3",
            "-c",
            """
            import json, subprocess, sys
            def say(m): print(json.dumps(m), flush=True)
            jvms = {}
            def start(name):
                jvms[name] = subprocess.Popen(["sleep", "60"])
                say({"event": "started", "device": name, "pid": jvms[name].pid})
            def end(name):
                jvms[name].kill()
                say({"event": "exited", "device": name, "code": jvms.pop(name).wait()})
            # As the CLI's: an app started on demand is not among those `launch` lists.
            say({"event": "launch", "apps": ["phone", "watch"]})
            start("phone")
            start("watch")
            say({"event": "ready", "device": "phone", "package": "p.app"})
            say({"event": "ready", "device": "watch", "package": "w.app"})
            for line in sys.stdin:
                c = json.loads(line)
                if c["cmd"] == "startOnDemand": start("phone/od.app")
                if c["cmd"] == "startRemote": start("phone/p.app:remote")
                if c["cmd"] == "endOnDemand": end("phone/od.app")
                say({"id": c["id"], "ok": True, "result": {}})
                if c["cmd"] == "quit":
                    for name in list(jvms): end(name)
                    break
            """
              .trimIndent(),
          )
        CliSession(cli + listOf("--pair", "w.apk"), onEvent = { _, _ -> }).use { session ->
          assertTrue(session.awaitReady(10_000))
          val phone = AppSimulatorApp(AppSimulatorDevice.PHONE, "p.app")
          val watch = AppSimulatorApp(AppSimulatorDevice.WATCH, "w.app")
          val onDemand = AppSimulatorApp(AppSimulatorDevice.PHONE, "od.app")
          val remote = AppSimulatorApp(AppSimulatorDevice.PHONE, "p.app", "p.app:remote")
          fun send(cmd: String) =
            session.command(AppSimulatorDevice.PHONE, buildJsonObject { put("cmd", cmd) })

          val phonePids = session.pids(phone)
          val watchPids = session.pids(watch)
          assertEquals(1, phonePids.size, "$phonePids")
          assertEquals(1, watchPids.size, "$watchPids")
          assertTrue(phonePids.intersect(watchPids.toSet()).isEmpty(), "$phonePids $watchPids")
          assertTrue(session.pids().containsAll(phonePids + watchPids))
          assertTrue(session.isRunning(phone) && session.isRunning(watch))

          assertEquals(false, session.isRunning(onDemand), "an on-demand app has not started")
          assertEquals(emptyList(), session.pids(onDemand))
          assertEquals(false, session.isRunning(remote), "a process not yet asked for")
          send("startOnDemand")
          assertTrue(session.isRunning(onDemand))
          val onDemandPids = session.pids(onDemand)
          assertEquals(1, onDemandPids.size)
          assertTrue(onDemandPids.intersect((phonePids + watchPids).toSet()).isEmpty())
          send("startRemote")
          assertTrue(session.isRunning(remote))
          assertEquals(phonePids, session.pids(phone), "the app's process is not the app's")
          send("endOnDemand")
          assertEquals(false, session.isRunning(onDemand), "it exited")
          assertEquals(emptyList(), session.pids(onDemand))
          assertTrue(session.isRunning(phone))
        }
      }

      test("a cli session follows the app an update to another package put in place") {
        val cli =
          listOf(
            "python3",
            "-c",
            """
            import json, subprocess, sys
            def say(m): print(json.dumps(m), flush=True)
            jvm = subprocess.Popen(["sleep", "60"])
            say({"event": "launch", "apps": ["phone"]})
            say({"event": "started", "device": "phone", "pid": jvm.pid})
            say({"event": "ready", "device": "phone", "package": "p.app"})
            for line in sys.stdin:
                c = json.loads(line)
                result = {}
                if c["cmd"] == "update":
                    jvm.kill()
                    jvm = subprocess.Popen(["sleep", "60"])
                    say({"event": "started", "device": "phone", "pid": jvm.pid})
                    result = {"reason": "update", "info": {"package": "q.app"}}
                say({"id": c["id"], "ok": True, "result": result})
                if c["cmd"] == "quit":
                    jvm.kill()
                    break
            """
              .trimIndent(),
          )
        CliSession(cli, onEvent = { _, _ -> }).use { session ->
          assertTrue(session.awaitReady(10_000))
          val before = AppSimulatorApp(AppSimulatorDevice.PHONE, "p.app")
          val after = AppSimulatorApp(AppSimulatorDevice.PHONE, "q.app")
          assertTrue(session.isRunning(before))
          assertEquals(false, session.isRunning(after))
          val old = session.pids(before)
          session.command(AppSimulatorDevice.PHONE, buildJsonObject { put("cmd", "update") })
          assertTrue(session.isRunning(after), "the update's app is the device's now")
          assertEquals(false, session.isRunning(before))
          assertEquals(1, session.pids(after).size)
          assertTrue(session.pids(after).intersect(old.toSet()).isEmpty())
          assertEquals("q.app", session.onScreen(AppSimulatorDevice.PHONE).packageName)
        }
      }

      test("a device wide query counts the apps started on demand") {
        val cli =
          listOf(
            "python3",
            "-c",
            """
            import json, subprocess, sys
            def say(m): print(json.dumps(m), flush=True)
            jvms = []
            def start(name):
                jvms.append(subprocess.Popen(["sleep", "60"]))
                say({"event": "started", "device": name, "pid": jvms[-1].pid})
            say({"event": "launch", "apps": ["phone/a.b", "phone/c.d"]})
            start("phone/a.b")
            start("phone/c.d")
            say({"event": "ready", "device": "phone/a.b", "package": "a.b"})
            for line in sys.stdin:
                c = json.loads(line)
                if c["cmd"] == "startOnDemand": start("phone/od.app")
                say({"id": c["id"], "ok": True, "result": {}})
                if c["cmd"] == "quit":
                    for j in jvms: j.kill()
                    break
            """
              .trimIndent(),
          )
        CliSession(cli, onEvent = { _, _ -> }).use { session ->
          assertTrue(session.awaitReady(10_000))
          val device = AppSimulatorApp(AppSimulatorDevice.PHONE, "")
          assertEquals(2, session.pids(device).size)
          session.command(AppSimulatorDevice.PHONE, buildJsonObject { put("cmd", "startOnDemand") })
          val all = session.pids(device)
          assertEquals(3, all.size)
          assertTrue(
            all.containsAll(session.pids(AppSimulatorApp(AppSimulatorDevice.PHONE, "od.app"))),
          )
        }
      }

      test("a cli session without app events answers for the whole session") {
        CliSession(fakeCli, onEvent = { _, _ -> }).use { session ->
          assertTrue(session.awaitReady(10_000))
          val app = AppSimulatorApp(AppSimulatorDevice.PHONE, "fake.app")
          val lateApp = AppSimulatorApp(AppSimulatorDevice.PHONE, "fake.app", "fake.app:remote")
          assertTrue(session.isRunning(app) && session.isRunning(lateApp))
          assertEquals(session.pids(), session.pids(app))
        }
      }

      test("a launch with a device that is neither phone nor watch fails waiting for ready") {
        val cli =
          listOf(
            "python3",
            "-c",
            "import json, sys, time\n" +
              "print(json.dumps({'event': 'launch', 'apps': ['phone', 'watch-2']}), flush=True)\n" +
              "time.sleep(3)",
          )
        CliSession(cli, onEvent = { _, _ -> }).use { session ->
          val failure = assertFailsWith<IllegalStateException> { session.awaitReady(10_000) }
          assertTrue("watch-2" in failure.message!!, failure.message)
        }
      }

      test("findings of an earlier simulator jvm are kept after a restart") {
        fun finding(id: String, subject: String) = buildJsonObject {
          put("id", id)
          put("subject", subject)
          put("severity", "warn")
          put("summary", "$subject: $id")
          put("doc", "https://developer.android.com")
        }
        // The simulator now (after a restart) has found one thing; the one before found another.
        val answer = buildJsonObject {
          put(
            "enabled",
            JsonArray(listOf(JsonPrimitive("a11y.contrast"), JsonPrimitive("a11y.touch-target"))),
          )
          put("findings", JsonArray(listOf(finding("a11y.touch-target", "Button|Go"))))
        }
        val session =
          object : ee.schimke.composeai.simulator.launch.AppSimulatorSession by NoSession {
            override fun command(
              device: AppSimulatorDevice,
              command: JsonObject,
              timeoutMillis: Long,
            ) = answer
          }
        val log = EventLog()
        log.add(
          AppSimulatorDevice.PHONE,
          JsonObject(
            finding("a11y.contrast", "Text|Faint") + ("event" to JsonPrimitive("finding")),
          ),
        )
        // The same finding as an event and in the answer is one finding.
        log.add(
          AppSimulatorDevice.PHONE,
          JsonObject(
            finding("a11y.touch-target", "Button|Go") + ("event" to JsonPrimitive("finding")),
          ),
        )
        val results = CommonChecks(Simulator(session, log), File("unused")).findings()
        assertEquals(
          listOf(
            "findings:a11y.contrast" to CheckOutcome.FAILED,
            "findings:a11y.touch-target" to CheckOutcome.FAILED,
          ),
          results.map { it.name to it.outcome },
        )
        assertEquals(
          1,
          results[1].message.lines().count { "a11y.touch-target" in it && "Go" in it },
        )
      }

      test("a rule that the backend does not check is skipped") {
        val rules = listOf("app.error", "a11y.contrast").map(::JsonPrimitive)
        val answer = buildJsonObject {
          put("enabled", JsonArray(rules))
          put("unchecked", JsonArray(rules.take(1)))
          put("findings", JsonArray(emptyList()))
        }
        val session =
          object : ee.schimke.composeai.simulator.launch.AppSimulatorSession by NoSession {
            override fun command(
              device: AppSimulatorDevice,
              command: JsonObject,
              timeoutMillis: Long,
            ) = answer
          }
        val results = CommonChecks(Simulator(session, EventLog()), File("unused")).findings()
        assertEquals(listOf(CheckOutcome.SKIPPED, CheckOutcome.PASSED), results.map { it.outcome })
      }

      test("a check name that is no check fails") {
        CommonChecks.requireKnown(setOf("firstFrame", "ignoredPermissions"))
        CommonChecks.requireKnown(null)
        val failure =
          assertFailsWith<IllegalArgumentException> {
            CommonChecks.requireKnown(setOf("firstFrame", "firstframe"))
          }
        assertTrue("no check named firstframe" in failure.message!!, failure.message)
      }

      test("a paired launch has a watch in either form of the option") {
        for (pair in listOf(listOf("--pair", "watch.apk"), listOf("--pair=watch.apk"))) {
          CliSession(listOf("python3", "-c", "pass") + pair, onEvent = { _, _ -> }).use {
            assertEquals(listOf(AppSimulatorDevice.PHONE, AppSimulatorDevice.WATCH), it.devices)
          }
        }
      }

      test("a cli that exits fails waiting for ready") {
        CliSession(listOf("python3", "-c", "import sys; sys.exit(3)"), onEvent = { _, _ -> }).use {
          assertEquals(false, it.awaitReady(10_000))
        }
      }

      test("localization check switches locales and reports overflow missing and hard coded") {
        val out = java.nio.file.Files.createTempDirectory("l10n-check").toFile()
        val qualifiersSent = mutableListOf<String>()
        var currentLocale = "en-US"
        val session =
          object : ee.schimke.composeai.simulator.launch.AppSimulatorSession {
            override val devices = listOf(AppSimulatorDevice.PHONE)
            override val apps = emptyList<ee.schimke.composeai.simulator.launch.AppSimulatorApp>()
            override val alive = true

            override fun isRunning(app: ee.schimke.composeai.simulator.launch.AppSimulatorApp) =
              true

            override fun onScreen(device: AppSimulatorDevice) = error("unused")

            override fun awaitReady(timeoutMillis: Long) = true

            override fun command(
              device: AppSimulatorDevice,
              command: JsonObject,
              timeoutMillis: Long,
            ) =
              when (command["cmd"]!!.jsonPrimitive.content) {
                "info" -> buildJsonObject { put("activity", "com.example.MainActivity") }
                "wait" -> buildJsonObject { put("still", true) }
                "screenshot" -> {
                  val f = File(command["path"]!!.jsonPrimitive.content)
                  f.parentFile?.mkdirs()
                  f.writeBytes(byteArrayOf(1))
                  buildJsonObject { put("path", f.path) }
                }
                "qualifiers" -> {
                  val v = command["value"]!!.jsonPrimitive.content
                  qualifiersSent += v
                  currentLocale = v.removePrefix("+").replace("-r", "-")
                  buildJsonObject { put("qualifiers", v) }
                }
                "localization" ->
                  buildJsonObject {
                    put("locale", currentLocale)
                    put("pseudolocale", currentLocale == "en-XA" || currentLocale == "ar-XB")
                    put(
                      "overflows",
                      if (currentLocale == "de-DE")
                        JsonArray(
                          listOf(
                            buildJsonObject {
                              put("text", "Einstellungen")
                              put("flags", JsonArray(listOf(JsonPrimitive("ellipsized"))))
                            },
                          ),
                        )
                      else JsonArray(emptyList()),
                    )
                    put("missingTranslations", JsonArray(emptyList()))
                    put(
                      "hardCodedStrings",
                      if (currentLocale == "en-XA")
                        JsonArray(listOf(buildJsonObject { put("text", "Hardcoded") }))
                      else JsonArray(emptyList()),
                    )
                  }
                else -> buildJsonObject {}
              }

            override fun command(
              app: ee.schimke.composeai.simulator.launch.AppSimulatorApp,
              command: JsonObject,
              timeoutMillis: Long,
            ) = command(AppSimulatorDevice.PHONE, command, timeoutMillis)

            override fun pids() = emptyList<Long>()

            override fun pids(app: ee.schimke.composeai.simulator.launch.AppSimulatorApp) =
              emptyList<Long>()

            override fun pause() = Unit

            override fun resume() = Unit

            override fun stderrTail(device: AppSimulatorDevice) = emptyList<String>()

            override fun stderrTail(app: ee.schimke.composeai.simulator.launch.AppSimulatorApp) =
              emptyList<String>()

            override fun close() = Unit
          }
        try {
          val results =
            CommonChecks(
                Simulator(session, EventLog()),
                out,
                locales = listOf("en-XA", "ar-XB", "de-DE"),
              )
              .run(setOf("localization"))
          assertEquals(1, results.size)
          val r = results.single()
          assertEquals("localization", r.name)
          assertEquals(CheckOutcome.FAILED, r.outcome)
          assertTrue("[de-DE] overflow: \"Einstellungen\"" in r.message, r.message)
          assertTrue("[en-XA] hard-coded string: \"Hardcoded\"" in r.message, r.message)
          assertEquals(3, r.screenshots.size)
          assertEquals(listOf("+en-rXA", "+ar-rXB", "+de-rDE", "+en-rUS"), qualifiersSent)
        } finally {
          out.deleteRecursively()
        }
      }

      test("no tracking before consent fails on pre consent violations") {
        val cli =
          listOf(
            "python3",
            "-c",
            """
            import json, sys
            print(json.dumps({"event": "ready", "package": "fake.app", "activity": "fake.app.Main"}), flush=True)
            for line in sys.stdin:
                c = json.loads(line)
                if c["cmd"] == "quit":
                    print(json.dumps({"id": c["id"], "ok": True, "result": {}}), flush=True)
                    break
                if c["cmd"] == "privacy":
                    print(json.dumps({"id": c["id"], "ok": True, "result": {
                        "enabled": True,
                        "preConsentViolations": [
                            {"summary": "com.google.firebase.analytics sent Advertising ID via firebase to app-measurement.com"}
                        ]
                    }}), flush=True)
                else:
                    print(json.dumps({"id": c["id"], "ok": True, "result": {}}), flush=True)
            """
              .trimIndent(),
          )
        Simulator.startCli(emptyList(), cli = cli).use { sim ->
          val results =
            CommonChecks(sim, File("unused")).run(setOf(CommonChecks.NO_TRACKING_BEFORE_CONSENT))
          assertEquals(1, results.size)
          assertEquals(CommonChecks.NO_TRACKING_BEFORE_CONSENT, results.first().name)
          assertEquals(CheckOutcome.FAILED, results.first().outcome)
          assertTrue("app-measurement.com" in results.first().message)
        }
      }
    }
}

private class CommonChecksFixture {
  fun node(
    text: String? = null,
    desc: String? = null,
    clickable: Boolean = false,
    bounds: List<Int>,
  ) = buildJsonObject {
    if (text != null) put("text", text)
    if (desc != null) put("desc", desc)
    if (clickable) put("flags", JsonArray(listOf(JsonPrimitive("clickable"))))
    put("bounds", JsonArray(bounds.map { JsonPrimitive(it) }))
  }

  /** A CLI that says it is ready, answers each command with its name, and fails `fail`. */
  val fakeCli =
    listOf(
      "python3",
      "-c",
      """
      import json, sys
      print("a log line, not JSON", flush=True)
      print(json.dumps({"event": "ready", "package": "fake.app", "activity": "fake.app.Main"}), flush=True)
      for line in sys.stdin:
          c = json.loads(line)
          if c["cmd"] == "quit":
              print(json.dumps({"id": c["id"], "ok": True, "result": {}}), flush=True)
              break
          if c["cmd"] == "fail":
              print(json.dumps({"id": c["id"], "ok": False, "error": "it failed"}), flush=True)
              continue
          print(json.dumps({"event": "echo", "cmd": c["cmd"]}), flush=True)
          if c["cmd"] == "installed":
              print(json.dumps({"event": "foreground", "device": "phone/other.app", "onScreen": True}), flush=True)
          print(json.dumps({"id": c["id"], "ok": True, "result": {"cmd": c["cmd"], "argv": sys.argv[1:], "device": c.get("device")}}), flush=True)
      """
        .trimIndent(),
    )
}

/** A session nothing is sent to: [CommonChecks.clickableLabels] needs no simulator. */
private object NoSession : ee.schimke.composeai.simulator.launch.AppSimulatorSession {
  override val devices = listOf(AppSimulatorDevice.PHONE)
  override val apps = emptyList<ee.schimke.composeai.simulator.launch.AppSimulatorApp>()
  override val alive = false

  override fun isRunning(app: ee.schimke.composeai.simulator.launch.AppSimulatorApp) = false

  override fun onScreen(device: AppSimulatorDevice) = error("no session")

  override fun awaitReady(timeoutMillis: Long) = false

  override fun command(device: AppSimulatorDevice, command: JsonObject, timeoutMillis: Long) =
    error("no session")

  override fun command(
    app: ee.schimke.composeai.simulator.launch.AppSimulatorApp,
    command: JsonObject,
    timeoutMillis: Long,
  ) = error("no session")

  override fun pids() = emptyList<Long>()

  override fun pids(app: ee.schimke.composeai.simulator.launch.AppSimulatorApp) = emptyList<Long>()

  override fun pause() = Unit

  override fun resume() = Unit

  override fun stderrTail(device: AppSimulatorDevice) = emptyList<String>()

  override fun stderrTail(app: ee.schimke.composeai.simulator.launch.AppSimulatorApp) =
    emptyList<String>()

  override fun close() = Unit
}
