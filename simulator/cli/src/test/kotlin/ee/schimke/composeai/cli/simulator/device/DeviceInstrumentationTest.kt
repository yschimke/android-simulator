package ee.schimke.composeai.cli.simulator.device

import ee.schimke.composeai.cli.simulator.ApkFormFactor
import ee.schimke.composeai.cli.simulator.Axml
import ee.schimke.composeai.cli.simulator.ManifestSignals
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** APKs installed beside the app for their instrumentation, and `am instrument` running them. */
class DeviceInstrumentationTest {

  // What an APK is

  @Test
  fun `an instrumentation's class and target package are read from the manifest`() {
    val signals = ManifestSignals.read(manifest("com.example.helper", instrumentation(".Snapshot")))
    assertEquals(
      listOf(
        ManifestSignals.Instrumentation("com.example.helper.Snapshot", "com.example.helper"),
      ),
      signals.instrumentations,
    )
  }

  @Test
  fun `an APK with instrumentation and no screen of its own goes beside the app`() {
    assertEquals(ApkRole.APP, role(launcher(".Main")))
    assertEquals(ApkRole.INSTRUMENTATION, role(instrumentation(".Run")))
    // A test APK carries androidx.test.core's launcher activities; it is still no app.
    assertEquals(
      ApkRole.INSTRUMENTATION,
      role(instrumentation(".Run"), launcher("androidx.test.core.app.Bootstrap")),
    )
    // An app that also ships an instrumentation stays the app.
    assertEquals(ApkRole.APP, role(instrumentation(".Run"), launcher(".Main")))
  }

  @Test
  fun `an APK of input methods alone is told from an app with a service`() {
    assertEquals(ApkRole.INPUT_METHOD, role(service(".Keys", "android.view.InputMethod")))
    assertEquals(ApkRole.COMPANION, role(service(".Sync", "com.example.SYNC")))
    assertEquals(
      ApkRole.APP,
      role(service(".Keys", "android.view.InputMethod"), launcher(".Settings")),
    )
  }

  @Test
  fun `an APK with nothing to show goes beside the app, one with a surface is an app`() {
    assertEquals(ApkRole.COMPANION, role(activity(".Hidden")))
    assertEquals(
      ApkRole.APP,
      role(service(".Tile", "androidx.wear.tiles.action.BIND_TILE_PROVIDER")),
    )
    assertEquals(
      ApkRole.APP,
      role(service(".Paper", "android.service.wallpaper.WallpaperService")),
    )
  }

  // am instrument's arguments

  @Test
  fun `am instrument's arguments parse`() {
    val options =
      InstrumentOptions.parse(
        listOf("-w", "-r", "--user", "0", "-e", "mode", "a b", "--no-restart", "com.x/.Run"),
      )
    assertEquals("com.x/.Run", options.component)
    assertTrue(options.wait)
    assertTrue(options.raw)
    assertEquals(mapOf("mode" to "a b"), options.arguments)
    assertFalse(InstrumentOptions.parse(listOf("com.x/.Run")).wait)
  }

  @Test
  fun `am instrument says what is wrong with its arguments`() {
    assertFailsWith<IllegalArgumentException> { InstrumentOptions.parse(listOf("-w")) }
    assertFailsWith<IllegalArgumentException> { InstrumentOptions.parse(listOf("-e", "key")) }
    assertFailsWith<IllegalArgumentException> {
      InstrumentOptions.parse(listOf("--what", "com.x/.Run"))
    }
  }

  // What am prints

  @Test
  fun `statuses and the result print as am prints them`() {
    val status = InstrumentationEvent(false, 1, mapOf("b" to "2", "a" to "1"))
    assertEquals(
      "INSTRUMENTATION_STATUS: a=1\nINSTRUMENTATION_STATUS: b=2\nINSTRUMENTATION_STATUS_CODE: 1\n",
      printed(status, raw = false),
    )
    val result = InstrumentationEvent(true, -1, mapOf("ok" to "true"))
    assertEquals(
      "INSTRUMENTATION_RESULT: ok=true\nINSTRUMENTATION_CODE: -1\n",
      printed(result, raw = false),
    )
  }

  @Test
  fun `a runner's stream is printed alone unless raw is asked for`() {
    val result = InstrumentationEvent(true, -1, mapOf("stream" to "OK (2 tests)"))
    assertEquals("OK (2 tests)\n", printed(result, raw = false))
    assertEquals(
      "INSTRUMENTATION_RESULT: stream=OK (2 tests)\nINSTRUMENTATION_CODE: -1\n",
      printed(result, raw = true),
    )
  }

  @Test
  fun `a run's events go to whoever started it, and other lines pass`() {
    val hub = InstrumentationHub()
    val run = hub.nextId()
    val events = mutableListOf<InstrumentationEvent>()
    val line =
      """{"event":"instrumentation","run":"$run","kind":"finished","code":-1,"results":{"k":"v"}}"""
    hub
      .subscribe(run) { events += it }
      .use {
        assertTrue(hub.offer(line))
        assertFalse(hub.offer("""{"event":"instrumentation","run":"other","kind":"status"}"""))
        assertFalse(hub.offer("""{"event":"log","message":"\"instrumentation\""}"""))
      }
    assertFalse(hub.offer(line), "nobody waits any more")
    val event = events.single()
    assertTrue(event.finished)
    assertEquals(-1, event.code)
    assertEquals(mapOf("k" to "v"), event.results)
  }

  @Test
  fun `-m prints instrumentation_data's Session messages`() {
    assertTrue(InstrumentOptions.parse(listOf("-m", "com.x/.Run")).proto)
    val status = InstrumentationEvent(false, 1, mapOf("a" to "b", "n" to "3"), setOf("n"))
    // test_status(1) { result_code(3)=1, results(4) { entry(1) { key, value_string },
    // entry(1) { key, value_int(3)=3 } } }
    assertContentEquals(
      bytes(0x0a, 19, 0x18, 2, 0x22, 15) +
        bytes(0x0a, 6, 0x0a, 1, 'a'.code, 0x12, 1, 'b'.code) +
        bytes(0x0a, 5, 0x0a, 1, 'n'.code, 0x18, 6),
      InstrumentationProto.session(status),
    )
  }

  private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

  // On a device

  @Test
  fun `installing a helper keeps the app, and uninstalling it does too`() = withDevice { d ->
    val pid = d.device.simulator().pid
    d.device.install(d.apk(HELPER, instrumentation(".Run")))
    assertEquals(APP, d.device.installed?.packageName)
    assertEquals(pid, d.device.simulator().pid, "the simulator was restarted")
    assertEquals(
      "package:$APP\npackage:$HELPER\n",
      d.shell("pm list packages -3").out,
    )
    assertEquals(
      "instrumentation:$HELPER/$HELPER.Run (target=$HELPER)\n",
      d.shell("pm list instrumentation").out,
    )
    assertEquals("package:/data/app/$HELPER/base.apk\n", d.shell("pm path $HELPER").out)
    assertTrue("versionCode=7" in d.shell("dumpsys package $HELPER").out)

    assertTrue(d.device.uninstall(HELPER))
    assertEquals("package:$APP\n", d.shell("pm list packages -3").out)
    assertEquals(pid, d.device.simulator().pid, "the simulator was restarted")
  }

  @Test
  fun `am instrument runs the helper in the simulator and prints what it reports`() =
    withDevice { d ->
      d.device.install(d.apk(HELPER, instrumentation(".Run")))
      val run = d.shell("am instrument -w -e mode tree $HELPER/.Run")
      assertEquals(
        "INSTRUMENTATION_STATUS: chunk=1\nINSTRUMENTATION_STATUS_CODE: 2\n" +
          "INSTRUMENTATION_RESULT: mode=tree\nINSTRUMENTATION_CODE: -1\n",
        run.out,
      )
      assertEquals(0, run.exit)
      val start = d.commands("instrument").first { it["op"]?.jsonPrimitive?.content == "start" }
      assertEquals("$HELPER/$HELPER.Run", start["component"]?.jsonPrimitive?.content)
      assertTrue(File(start.getValue("apk").jsonPrimitive.content).isFile)

      assertEquals(0, d.shell("am force-stop $HELPER").exit)
      assertTrue(d.commands("forceStop").isEmpty(), "the app was stopped")
    }

  @Test
  fun `am instrument refuses what is not there and what instruments another package`() =
    withDevice { d ->
      val missing = d.shell("am instrument -w com.example.none/.Run")
      assertEquals(1, missing.exit)
      assertTrue("Unable to find instrumentation info" in missing.out)
      assertTrue("INSTRUMENTATION_FAILED: com.example.none/.Run" in missing.err)

      d.device.install(d.apk("$APP.test", instrumentation(".Run", target = APP)))
      val tests = d.shell("am instrument -w $APP.test/.Run")
      assertEquals(1, tests.exit)
      assertTrue("--instrument <test.apk>" in tests.out, tests.out)
      assertTrue(d.commands("instrument").none { it["op"]?.jsonPrimitive?.content == "start" })
    }

  @Test
  fun `am instrument runs one helper against another, both beside the app`() = withDevice { d ->
    d.device.install(d.apk(HELPER, service(".Server", "com.example.SERVE")))
    d.device.install(d.apk("$HELPER.test", instrumentation(".Run", target = HELPER)))
    assertEquals(APP, d.device.installed?.packageName)

    assertEquals(0, d.shell("am instrument -w $HELPER.test/.Run").exit)
    val start = d.commands("instrument").first { it["op"]?.jsonPrimitive?.content == "start" }
    val target = start.getValue("target").jsonObject
    assertEquals(HELPER, target["package"]?.jsonPrimitive?.content)
    assertTrue(File(target.getValue("classes").jsonPrimitive.content).isFile)

    // Permissions tools grant their helper are not the simulator's business.
    assertEquals(0, d.shell("pm grant $HELPER android.permission.CAMERA").exit)
    assertEquals(0, d.shell("appops set $HELPER android:mock_location allow").exit)
    assertTrue(d.commands("shell").isEmpty())
  }

  @Test
  fun `starting a package kept beside the app makes it the app`() = withDevice { d ->
    d.device.install(d.apk(HELPER, activity(".Hidden")))
    assertEquals(APP, d.device.installed?.packageName)
    d.shell("am start -n $HELPER/.Hidden")
    assertEquals(HELPER, d.device.installed?.packageName)
  }

  @Test
  fun `so does naming it without an option, and not naming it in an extra`() = withDevice { d ->
    d.device.install(d.apk(HELPER, activity(".Hidden")))
    d.shell("am start -a a.VIEW --es next $HELPER/.Hidden --exclude-stopped-packages $APP/.Main")
    assertEquals(APP, d.device.installed?.packageName)
    d.shell("am start -W --user 0 $HELPER/.Hidden")
    assertEquals(HELPER, d.device.installed?.packageName)
  }

  // The commands tools send

  @Test
  fun `uiautomator dump writes the XML where tools read it`() = withDevice { d ->
    val dump = d.shell("uiautomator dump")
    assertEquals("UI hierchary dumped to: /sdcard/window_dump.xml\n", dump.out)
    assertEquals("<hierarchy/>\n", d.shell("cat /sdcard/window_dump.xml; echo").out)
    assertEquals(0, d.shell("uiautomator dump --compressed /data/local/tmp/a.xml").exit)
    assertEquals(0, d.shell("test -f /data/local/tmp/a.xml").exit)
    assertTrue(d.shell("uiautomator dump /dev/tty").out.startsWith("<hierarchy/>"))
    assertEquals(1, d.shell("uiautomator dump /system/a.xml").exit)
  }

  @Test
  fun `the launcher activity is listed for an intent that asks for it`() = withDevice { d ->
    val launcher = "-a android.intent.action.MAIN -c android.intent.category.LAUNCHER"
    val listed = d.shell("cmd package query-activities $launcher").out
    assertTrue("      packageName=$APP\n" in listed, listed)
    assertEquals("$APP/.Main\n", d.shell("pm query-activities --components $launcher").out)
    assertEquals(
      "No activities found\n",
      d.shell("pm query-activities -a android.intent.action.VIEW").out,
    )
  }

  @Test
  fun `ps lists what runs with the pid of pidof`() = withDevice { d ->
    val pid = d.device.simulator().pid
    d.device.install(d.apk(HELPER, instrumentation(".Run")))
    val lines = d.shell("ps -A").out.lines()
    assertTrue(lines.first().startsWith("USER PID "), lines.first())
    assertTrue(lines.any { it.endsWith(" S $APP") && " $pid " in it }, lines.toString())
    assertTrue(lines.none { HELPER in it }, "nothing of the helper's runs")
    assertTrue("$pid $APP\n" in d.shell("ps -A -o PID,NAME").out)
  }

  @Test
  fun `mv moves a file on the device`() = withDevice { d ->
    d.shell("echo hi > /data/local/tmp/a")
    assertEquals(0, d.shell("mv -f /data/local/tmp/a /data/local/tmp/b").exit)
    assertEquals("hi\n", d.shell("cat /data/local/tmp/b").out)
    assertEquals(1, d.shell("mv /data/local/tmp/a /data/local/tmp/b").exit)
  }

  @Test
  fun `killall finds screenrecord among the names it is given`() = withDevice { d ->
    // None runs, which is an answer; the simulator itself would know no such command.
    assertEquals(1, d.shell("killall -INT screenrecord screenrecord-bin").exit)
    assertTrue(d.commands("shell").isEmpty())
  }

  @Test
  fun `a background job runs beside what follows it`() = withDevice { d ->
    val run = d.shell("sleep 0.3 && echo late & echo now")
    assertEquals(0, run.exit)
    assertEquals("now\nlate\n", run.out, "the whole list before & is in the background")
    assertEquals("a\nb\n", d.shell("echo a; false && echo no & sleep 0.2; echo b").out)
  }

  @Test
  fun `a group's commands run as one`() = withDevice { d ->
    assertEquals("a\nb\n", d.shell("true && { echo a; echo b; false; true; }").out)
    assertEquals("c\n", d.shell("false && { echo a; echo b; }; echo c").out)
    assertEquals("; }\n", d.shell("{ echo a; { echo '; }'; } | head -1; } | grep ';'").out)
    assertEquals("{} {\n", d.shell("echo {} {").out)
    assertEquals(1, d.shell("{ echo a").exit)
  }

  @Test
  fun `an input method alone is refused, and the app stays`() = withDevice { d ->
    assertFailsWith<IllegalArgumentException> {
      d.device.install(d.apk("com.example.ime", service(".Keys", "android.view.InputMethod")))
    }
    assertEquals(APP, d.device.installed?.packageName)
  }

  @Test
  fun `pidof answers while the package runs something`() = withDevice { d ->
    d.device.install(d.apk(HELPER, instrumentation(".Run")))
    assertEquals("${d.device.simulator().pid}\n", d.shell("pidof $APP").out)
    assertEquals(1, d.shell("pidof $HELPER").exit)
    assertEquals(1, d.shell("pidof com.example.none").exit)
  }

  @Test
  fun `an installed APK can be read back but not written`() = withDevice { d ->
    val storage = DeviceStorage(d.device.config.dir)
    val base = "/data/app/$APP/base.apk"
    val apk = assertNotNull(storage.readable(base))
    assertContentEquals(d.app.readBytes(), apk.readBytes())
    assertNull(storage.resolve(base))
    assertNull(storage.readable("/data/app/$APP/../../../secret"))
    assertNull(storage.readable("/data/app/com.example.none/base.apk"))
    assertNotNull(storage.readable("/sdcard/a.txt"), "what can be written can be read")
  }

  // dumpsys, as tools read it

  @Test
  fun `dumpsys leads with the lines tools look for`() {
    val info =
      JsonObject(
        mapOf(
          "package" to JsonPrimitive(APP),
          "activity" to JsonPrimitive("$APP.Main"),
          "keyboardShown" to JsonPrimitive(true),
        ),
      )
    fun dumpsys(service: String, result: String) =
      AdbText.render(
        listOf("dumpsys", service),
        JsonObject(emptyMap()),
        Json.parseToJsonElement(result).jsonObject,
      )
    val window = dumpsys("window", info.toString())
    assertTrue(
      window.any { Regex("""  mCurrentFocus=Window\{\w+ u0 $APP/$APP\.Main}""").matches(it) },
      window.toString(),
    )
    assertEquals(info, Json.parseToJsonElement(window.last()), "the JSON still follows")
    assertTrue("  mWakefulness=Awake" in dumpsys("power", info.toString()))
    assertTrue("  mWakefulness=Dozing" in dumpsys("power", """{"screen":"ambient"}"""))
    assertTrue("  mInputShown=true" in dumpsys("input_method", info.toString()))
    val turned = dumpsys("display", """{"display":{"rotation":90}}""")
    assertTrue(turned.any { "orientation=1}" in it }, turned.toString())
    val activities =
      """{"activities":[{"activity":"$APP.Under","state":"stopped"},
        {"activity":"$APP.Main","state":"resumed","intent":{"component":"$APP/.Main"}}]}"""
    val resumed = dumpsys("activity", activities).first { "topResumedActivity" in it }
    assertTrue("$APP/$APP.Main" in resumed, resumed)
  }

  private class Run(val exit: Int, val out: String, val err: String)

  private class Rig(val dir: File, val device: VirtualDevice, val app: File, val log: File) {
    fun apk(pkg: String, vararg elements: Axml.Element): File = writeApk(dir, pkg, *elements)

    fun shell(line: String): Run {
      val out = ByteArrayOutputStream()
      val err = ByteArrayOutputStream()
      val exit = device.shell.run(line, ByteArrayInputStream(ByteArray(0)), ShellOutput(out, err))
      return Run(exit, out.toString(), err.toString())
    }

    /** What the simulator was asked, of the command [name]. */
    fun commands(name: String): List<JsonObject> =
      log
        .readLines()
        .filter { it.isNotBlank() }
        .map { Json.parseToJsonElement(it).jsonObject }
        .filter { it["cmd"]?.jsonPrimitive?.content == name }
  }

  /** A device with [APP] installed, over a process that answers as the simulator does. */
  private fun withDevice(block: (Rig) -> Unit) {
    val dir = Files.createTempDirectory("instrument-test").toFile()
    val log = File(dir, "commands.jsonl").apply { createNewFile() }
    val script = File(dir, "fake_sim.py")
    script.writeText(
      """
      import json, sys

      def send(message):
          print(json.dumps(message), flush=True)

      send({"event": "ready"})
      for raw in sys.stdin:
          if not raw.strip():
              continue
          msg = json.loads(raw)
          with open(sys.argv[1], "a", encoding="utf-8") as fh:
              fh.write(json.dumps(msg) + "\n")
          cmd, op, result = msg.get("cmd"), msg.get("op"), {}
          if cmd == "activities":
              result = {"activities": [{"activity": "$APP.Main", "state": "resumed"}]}
          elif cmd == "services":
              result = {"services": []}
          elif cmd == "hierarchy":
              result = {"xml": "<hierarchy/>"}
          elif cmd == "components":
              result = {"launcher": ".Main"}
          elif cmd == "instrument" and op == "list":
              result = {"runs": []}
          if msg.get("cmd") == "quit":
              break
          send({"id": msg.get("id"), "ok": True, "result": result})
          if cmd == "instrument" and op == "start":
              event = {"event": "instrumentation", "run": msg["run"]}
              send({**event, "kind": "status", "code": 2, "results": {"chunk": "1"}})
              send({**event, "kind": "finished", "code": -1, "results": msg["arguments"]})
      """
        .trimIndent(),
    )
    val app = writeApk(dir, APP, launcher(".Main"))
    val device =
      VirtualDevice(
        config =
          VirtualDevice.Config(
            consolePort = 5554,
            avdName = "Test_Phone",
            sdk = 35,
            formFactor = ApkFormFactor.PHONE,
            widthPx = 1080,
            heightPx = 2400,
            densityDpi = 420,
            dir = File(dir, "device"),
            systemApk = File(dir, "system.apk").apply { writeBytes(ByteArray(0)) },
          ),
        simulatorCommand = { listOf("python3", "-u", script.path, log.path) },
        onLine = {},
        log = {},
      )
    try {
      device.start()
      device.install(app)
      block(Rig(dir, device, app, log))
    } finally {
      device.stop()
      dir.deleteRecursively()
    }
  }

  private fun role(vararg elements: Axml.Element): ApkRole =
    ApkRole.of(ManifestSignals.read(manifest("com.example.x", *elements)))

  private fun printed(event: InstrumentationEvent, raw: Boolean): String {
    val out = ByteArrayOutputStream()
    DeviceInstrumentation.print(event, raw, ShellOutput(out, ByteArrayOutputStream()))
    return out.toString()
  }

  private companion object {
    const val APP = "com.example.app"
    const val HELPER = "com.example.helper"

    // android.R.attr ids.
    const val NAME = 0x01010003
    const val TARGET_PACKAGE = 0x01010021
    const val VERSION_CODE = 0x0101021b

    fun name(value: String) = Axml.Attr.string("name", NAME, value)

    fun instrumentation(className: String, target: String? = null) =
      Axml.Element(
        "instrumentation",
        listOfNotNull(
          name(className),
          target?.let { Axml.Attr.string("targetPackage", TARGET_PACKAGE, it) },
        ),
      )

    fun launcher(className: String) =
      component(
        "activity",
        className,
        Axml.Element("action", listOf(name("android.intent.action.MAIN"))),
        Axml.Element("category", listOf(name("android.intent.category.LAUNCHER"))),
      )

    /** An activity nothing launches: no filter of its own to name. */
    fun activity(className: String) = Axml.Element("activity", listOf(name(className)))

    fun service(className: String, action: String) =
      component("service", className, Axml.Element("action", listOf(name(action))))

    private fun component(kind: String, className: String, vararg filter: Axml.Element) =
      Axml.Element(
        kind,
        listOf(name(className)),
        listOf(Axml.Element("intent-filter", children = filter.toList())),
      )

    fun manifest(pkg: String, vararg elements: Axml.Element): ByteArray {
      val (instrumentations, components) = elements.partition { it.name == "instrumentation" }
      return Axml.write(
        Axml.Element(
          "manifest",
          listOf(
            Axml.Attr.int("versionCode", VERSION_CODE, 7),
            Axml.Attr.plainString("package", pkg),
          ),
          instrumentations + Axml.Element("application", children = components),
        ),
      )
    }

    fun writeApk(dir: File, pkg: String, vararg elements: Axml.Element): File {
      val apk = File(dir, "$pkg.apk")
      ZipOutputStream(apk.outputStream()).use { zip ->
        zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
        zip.write(manifest(pkg, *elements))
        zip.closeEntry()
      }
      return apk
    }
  }
}
