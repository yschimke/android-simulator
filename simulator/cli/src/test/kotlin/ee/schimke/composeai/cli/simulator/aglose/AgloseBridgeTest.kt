package ee.schimke.composeai.cli.simulator.aglose

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.cli.simulator.desktop.FrameReader
import ee.schimke.composeai.simulator.launch.AppDataArchive
import ee.schimke.composeai.simulator.launch.AppSimulatorAglose
import ee.schimke.composeai.simulator.scenario.ScenarioPhoneSteps
import java.awt.Color
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.rules.TemporaryFolder

/** [AgloseBridge] over a stand-in whose answers are apksim's own, recorded from a run. */
val AgloseBridgeTest by testSuite {
  testFixture { AgloseBridgeFixture() } closeWith
    {
      tmp.delete()
    } asContextForEach
    {
      test("with relaunch an app that finishes starts again with its data") {
        relaunching().start(fresh = true)
        apps.single().first.exit.complete(AgloseApp.Exit(0, "its last activity finished"))
        eventually("it starts again") { apps.size == 2 }
        assertEquals(false, apps.last().second)
        assertEquals(emptyList(), exits)
        // A crash is not a finish.
        apps.last().first.exit.complete(AgloseApp.Exit(10, "the app crashed"))
        eventually("it ends") { exits == listOf(10) }
        assertEquals(2, apps.size)
      }

      test("with relaunch an app that finishes as it starts ends") {
        relaunching(relaunchAfterMs = 60_000).start(fresh = true)
        apps.single().first.exit.complete(AgloseApp.Exit(0, "its last activity finished"))
        assertEquals(listOf(0), exits)
        assertEquals(1, apps.size)
      }

      test("with relaunch Back that leaves the app opens it again") {
        val bridge = relaunching()
        bridge.start(fresh = true)
        val app = apps.single().first
        app.onCommand = {
          if (it == "back") app.activity = null
          null
        }
        bridge.reply(Json.parseToJsonElement("""{"cmd":"back"}""").jsonObject)
        eventually("it opens again") { app.shells.any { it.first() == "monkey" } }
        assertEquals(1, apps.size)
      }

      test("a home screen keeps what Back leaves behind it, and lists what is on it") {
        val bridge = relaunching(launcher = true)
        bridge.start(fresh = true)
        val app = apps.single().first
        fun send(request: String) = bridge.reply(Json.parseToJsonElement(request).jsonObject)
        fun result(request: String) = send(request)["result"].toString()
        app.onCommand = {
          if (it == "back") app.activity = null
          null
        }
        send("""{"cmd":"back"}""")
        Thread.sleep(AgloseBridge.REOPEN_AFTER_MS + 200)
        assertTrue(app.shells.none { it.first() == "monkey" })
        app.answers["launcher status"] = "home"
        app.answers["launcher info"] =
          """{"screen":"home","apps":[{"component":"app/.Main","label":"App","bounds":[10,20,30,60]}],""" +
            """"shortcuts":[{"id":"new","label":"New","activity":"app/.Main","enabled":true,"pinned":false},""" +
            """{"id":"far","label":"Far","activity":"app/.Main","enabled":true,"pinned":true}]}"""
        app.answers["widget info"] = """{"providers":[],"widgets":[{"widgetId":1}]}"""
        assertEquals(
          """{"surface":"home","items":[{"kind":"app","label":"App","activity":"app.Main"},""" +
            """{"kind":"shortcut","label":"Far","activity":"app.Main","shortcutId":"far"},""" +
            """{"kind":"widget","widgetId":1}]}""",
          result("""{"cmd":"home"}"""),
        )
        assertContains(
          result("""{"cmd":"shortcuts"}"""),
          """"shortcutId":"new","shortLabel":"New"""",
        )
        result("""{"cmd":"shortcuts","action":"open","activity":"app/.Main"}""")
        assertTrue("swipe 20 40 20 40 900" in app.sent)
        assertContains(result("""{"cmd":"shortcut","shortcutId":"new"}"""), "New")
        assertTrue("launcher shortcut new" in app.sent)
        app.answers["launcher status"] = "apps"
        assertEquals("""{"surface":"drawer"}""", result("""{"cmd":"drawer"}"""))
        assertTrue("launcher apps" in app.sent)
        result("""{"cmd":"drawer","action":"close"}""")
        assertTrue("launcher home" in app.sent)
      }

      test("the host plugin's lines are events, and nothing else that the app prints is") {
        val bridge = hosting()
        assertTrue(bridge.heard("""[host] {"event":"pick","id":3,"kind":"open"}"""))
        assertEquals("3", lines().single()["id"].toString())
        assertEquals(false, bridge.heard("""[host] {"event":"exited"}"""))
        assertEquals(false, bridge.heard("[host] not JSON"))
        assertEquals(false, bridge.heard("a line of the app's"))
        assertEquals(1, lines().size)
        assertEquals(false, this.bridge.heard("""[host] {"event":"pick","id":3}"""))
      }

      test("a picker is answered by its number, with files, a cancel or a place to save") {
        val bridge = hosting()
        bridge.start(fresh = true)
        val app = apps.single().first
        fun base64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())
        fun pick(request: String) =
          bridge.reply(Json.parseToJsonElement(request).jsonObject).let {
            assertNotNull(it["result"], "$it").jsonObject
          }
        app.answers["plugin host pick 3 ${base64("/in/a file.txt")}"] = "picked"
        app.answers["plugin host pick 4 cancel"] = "cancelled"
        app.answers["plugin host pick 5"] = "picked ${base64("primary:Download/new file.txt")}"
        app.answers["stats"] = "heap=1 data=${tmp.root.path} clockAheadMs=0"
        assertEquals(
          "\"picked\"",
          pick("""{"cmd":"pick","answer":3,"files":["/in/a file.txt"]}""")["answer"].toString(),
        )
        assertEquals(
          "\"cancelled\"",
          pick("""{"cmd":"pick","answer":4,"cancel":true}""")["answer"].toString(),
        )
        val place = pick("""{"cmd":"pick","answer":5}""")
        assertEquals("/sdcard/Download/new file.txt", place["path"]?.jsonPrimitive?.content)
        assertTrue(place["hostPath"]!!.jsonPrimitive.content.endsWith("/Download/new file.txt"))
      }

      test("the computer's clipboard keeps its lines and spaces, and so does typed text") {
        val bridge = hosting()
        bridge.start(fresh = true)
        val app = apps.single().first
        fun base64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())
        bridge.reply(
          Json.parseToJsonElement("""{"cmd":"clipboard","text":"one\n  two"}""").jsonObject,
        )
        assertContains(app.sent, "plugin host clip ${base64("one\n  two")}")
        bridge.reply(Json.parseToJsonElement("""{"cmd":"text","text":" "}""").jsonObject)
        assertContains(app.sent, "type64 ${base64(" ")}")
        bridge.reply(Json.parseToJsonElement("""{"cmd":"text","text":"a b"}""").jsonObject)
        assertContains(app.sent, "type a b")
      }

      test("snapshotData saves in a new folder and in no other") {
        bridge.start(fresh = true)
        val to = File(tmp.root, "a save")
        apps.single().first.answers["data save ${to.path.replace(" ", "%20")}"] = """{"files":4}"""
        val saved = fields("""{"cmd":"snapshotData","to":"${to.path}"}""")
        assertEquals("4", saved["files"].toString())
        assertEquals(to.path, saved["hostPath"]?.jsonPrimitive?.content)
        to.mkdirs()
        File(to, "kept").writeText("")
        assertContains(error("""{"cmd":"snapshotData","to":"${to.path}"}"""), "new or empty")
        assertTrue(File(to, "kept").isFile)
      }

      test("uimode sets the theme") {
        bridge.start(fresh = true)
        reply("""{"cmd":"uimode","night":"yes"}""")
        assertContains(apps.single().first.sent, "appearance dark")
        assertContains(error("""{"cmd":"uimode","night":"maybe"}"""), "not maybe")
      }

      test("ready says the display in dp and pixels") {
        bridge.start(fresh = true)
        val ready = lines().single()
        assertEquals("ready", ready["event"]?.jsonPrimitive?.content)
        val display = ready.getValue("display").jsonObject
        assertEquals("320", display["densityDpi"]?.jsonPrimitive?.content)
        assertEquals("411", display["widthDp"]?.jsonPrimitive?.content)
        assertTrue(apps.single().second)
      }

      test("a selector taps the center of its node, and nodes off the display are left out") {
        bridge.start(fresh = false)
        reply("""{"cmd":"tap","text":"Item 1"}""")
        assertEquals("tap 216 852", apps.single().first.sent.last())
        val nodes = reply("""{"cmd":"hierarchy"}""").toString()
        assertTrue(
          "Item 1" in nodes && "Item 7" in nodes && "app:id/q" in nodes && "Below" !in nodes,
          nodes,
        )
        val missing = reply("""{"id":7,"cmd":"tap","text":"Below"}""")
        assertEquals("7", missing["id"]?.jsonPrimitive?.content)
        assertEquals("false", missing["ok"]?.jsonPrimitive?.content)
      }

      test("text is typed a line at a time, replacing what was there when asked") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.sent.clear()
        reply("""{"cmd":"text","text":"a b\nc","replace":true}""")
        assertEquals(listOf("key A 1 ctrl", "key DEL", "type a b", "key ENTER", "type c"), app.sent)
      }

      test("an answer that says it failed is an error, as is a field this backend does not take") {
        bridge.start(fresh = false)
        fun error(request: String) = reply(request)["error"]?.jsonPrimitive?.content.orEmpty()
        assertTrue("unknown key" in error("""{"cmd":"key","key":"NOPE"}"""))
        assertTrue("holdMs" in error("""{"cmd":"swipe","x1":1,"y1":1,"x2":1,"y2":1,"holdMs":5}"""))
        assertTrue("no `pcap` command" in error("""{"cmd":"pcap"}"""))
        val slept = reply("""{"cmd":"wait","ms":20}""").getValue("result").jsonObject
        assertTrue(slept.getValue("waitedMs").jsonPrimitive.content.toInt() >= 20)
        assertTrue("until: still" in error("""{"cmd":"wait","until":"idle"}"""))
        apps.single().first.failures["settle 3000 400"] = "settle: error: not settled after 3000 ms"
        val wait = reply("""{"cmd":"wait","until":"still"}""").getValue("result").jsonObject
        assertEquals("false", wait["still"]?.jsonPrimitive?.content)
      }

      test("the front activity finishes, and the reply waits until it is off the stack") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["plugin inspect app-control finish"] = """{"finished":"app.Detail"}"""
        var asked = 0
        app.onCommand = {
          if (it != "stack") null
          else if (asked++ < 3) "app.Detail=resumed; app.Main=stopped" else "app.Main=resumed"
        }
        assertEquals(
          """{"finished":"app.Detail","top":"app.Main"}""",
          result("""{"cmd":"finish"}"""),
        )
      }

      test("an activity's state is read behind the home screen, and the app comes back") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["info"] = "pkg=app behind=none x"
        app.answers["plugin inspect app-control state"] = """{"activity":"app.Main","bytes":4}"""
        app.sent.clear()
        result("""{"cmd":"savedState"}""")
        assertEquals(listOf("info", "home", "plugin inspect app-control state", "resume"), app.sent)
        app.failures["plugin inspect app-control state"] = "app-control: error: it cannot be saved"
        app.sent.clear()
        assertContains(error("""{"cmd":"savedState"}"""), "cannot be saved")
        assertEquals("resume", app.sent.last())
      }

      test("a force stop ends the process, and it comes back without an activity") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["stack"] = "app.Main=resumed"
        app.answers["services"] = "app.Sync"
        assertEquals(
          """{"activities":["app.Main"],"services":["app.Sync"]}""",
          result("""{"cmd":"forceStop"}"""),
        )
        assertTrue(app.closed)
        assertEquals(2, apps.size)
        assertTrue(!apps.last().second, "its data is kept")
        assertTrue("--no-activity" in started.last(), "${started.last()}")
      }

      test("a saved screen comes back in a new process, or in the one just started") {
        bridge.start(fresh = false)
        val app = apps.single().first
        val given = mutableListOf<String>()
        fun hears(app: AgloseBridgeFakeApp) {
          app.onCommand = {
            if (it.startsWith("plugin inspect app-control restore /"))
              given += File(it.substringAfter("restore ")).readText()
            null
          }
        }
        hears(app)
        app.answers["stack"] = "app.Detail=resumed"
        app.sent.clear()
        val request =
          """{"cmd":"startActivity","intent":{"component":"app/app.Detail"},"forceStop":true,"savedState":"c3Rh"}"""
        assertEquals("""{"restored":"app.Detail"}""", result(request))
        assertEquals(listOf("c3Rh"), given)
        assertEquals(1, apps.size, "nothing to stop first")
        assertEquals(
          listOf("process-death", "plugin inspect app-control restore none"),
          app.sent.takeLast(2),
        )
        // Behind another activity, it takes a process that has nothing else open.
        app.answers["stack"] = "app.Main=resumed; app.Detail=stopped"
        result(request)
        assertEquals(2, apps.size)
        assertTrue("process-death" in apps.last().first.sent)
      }

      test("exported data is an archive without the app's caches") {
        bridge.start(fresh = false)
        apps.single().first.onCommand = {
          if (!it.startsWith("data save ")) null
          else {
            val to = File(it.substringAfter("data save "))
            for (name in listOf("files/a", "cache/b", "code_cache/c")) {
              File(to, "data/$name").apply { parentFile.mkdirs() }.writeText(name)
            }
            File(to, AppDataArchive.APKSIM_ABOUT).writeText("{}")
            """{"files":3}"""
          }
        }
        val exported = fields("""{"cmd":"exportData"}""")
        val zip = Base64.getDecoder().decode(exported.getValue("zip").jsonPrimitive.content)
        assertEquals("${zip.size}", exported["bytes"].toString())
        val out = File(tmp.root, "exported")
        AppDataArchive.unzip(zip, out)
        val files = out.walk().filter { it.isFile }.map { it.relativeTo(out).path }.toSet()
        assertTrue("data/files/a" in files, "$files")
        assertTrue(files.none { "cache" in it }, "$files")
        assertEquals(AppDataArchive.Layout.APKSIM, AppDataArchive.layoutOf(zip))
      }

      test("a service is stopped by its component or action") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["plugin inspect app-control stop-service app/.Sync"] = """{"running":true}"""
        app.answers["plugin inspect app-control stop-service a%20b"] = """{"running":false}"""
        assertEquals(
          """{"running":true}""",
          result("""{"cmd":"stopService","intent":{"component":"app/.Sync"}}"""),
        )
        assertEquals("""{"running":false}""", result("""{"cmd":"stopService","action":"a b"}"""))
        assertContains(error("""{"cmd":"stopService"}"""), "needs a component")
        assertContains(error("""{"cmd":"stopService","action":"a","data":"x:y"}"""), "data")
        assertContains(
          error("""{"cmd":"stopService","intent":{"action":"a","type":"t/x"}}"""),
          "not type",
        )
      }

      test("the screen goes off and on with the app's lock screen") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["ambient"] = "ambient off"
        app.answers["info"] = "pkg=app behind=none x"
        app.answers["plugin inspect app-control screen"] = """{"interactive":false}"""
        app.sent.clear()
        assertEquals(
          """{"state":"off","interactive":false,"dark":true}""",
          result("""{"cmd":"screen","state":"off"}"""),
        )
        assertTrue(
          app.sent.indexOf("lock") < app.sent.indexOf("plugin inspect app-control screen off"),
        )
        app.answers["info"] = "pkg=app behind=lock x"
        result("""{"cmd":"wake"}""")
        assertTrue(
          app.sent.indexOf("plugin inspect app-control screen on") < app.sent.indexOf("unlock"),
        )
        assertContains(error("""{"cmd":"screen","burnIn":true}"""), "going ambient")
        assertContains(error("""{"cmd":"screen","state":"dim"}"""), "not dim")
      }

      test("a posture that the fold does not have now is refused") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["fold"] = "open, hinge 180 (fold 852x883 dp, 2076x2152 px, fold x=1038)"
        val book = fields("""{"cmd":"posture","value":"book"}""")
        assertEquals("vertical", book.getValue("orientation").jsonPrimitive.content)
        assertTrue("fold half" in app.sent)
        app.sent.clear()
        assertContains(error("""{"cmd":"posture","value":"tabletop"}"""), "`rotate` first")
        assertEquals(listOf("fold"), app.sent)
        assertContains(error("""{"cmd":"posture","value":"none"}"""), "has a fold")
        app.answers["fold"] = "phone does not fold (device pixel-10-pro-fold)"
        result("""{"cmd":"posture","value":"none"}""")
      }

      test("a page in the browser is answered with an address or closed") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["plugin inspect leaving pages"] =
          """{"pending":[{"id":3,"url":"https://a.example/","customTab":true}]}"""
        app.answers["plugin inspect leaving close 3"] =
          """{"id":3,"url":"https://a.example/","open":0}"""
        assertContains(result("""{"cmd":"browser"}"""), """"mode":"script"""")
        app.sent.clear()
        assertContains(result("""{"cmd":"browser","url":"app://back"}"""), """"to":"app://back"""")
        assertEquals(
          listOf(
            "plugin inspect leaving pages",
            "open app://back",
            "plugin inspect leaving close 3",
          ),
          app.sent,
        )
        app.sent.clear()
        result("""{"cmd":"browser","cancel":true,"answer":3}""")
        assertEquals(
          listOf(
            "plugin inspect leaving pages",
            "plugin inspect leaving close 3",
            "home",
            "resume",
          ),
          app.sent,
        )
        app.failures["open app://no"] = "open: no activity in app handles app://no"
        app.sent.clear()
        assertContains(error("""{"cmd":"browser","url":"app://no"}"""), "no activity")
        assertTrue("plugin inspect leaving close 3" !in app.sent, "the page stays open")
        assertContains(error("""{"cmd":"browser","cancel":true,"answer":9}"""), "no page 9")
      }

      test("a share is answered with one of its targets") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["plugin inspect leaving share"] =
          """{"keep":true,"share":{"id":1,"text":"hi"}}"""
        app.answers["plugin inspect leaving share to Text%20app"] = """{"keep":true,"share":null}"""
        assertEquals(
          """{"policy":"sheet","drawn":false,"sheet":{"id":1,"text":"hi"}}""",
          result("""{"cmd":"share"}"""),
        )
        assertEquals(
          """{"policy":"sheet","drawn":false,"sheet":null}""",
          result("""{"cmd":"share","answer":"Text app"}"""),
        )
        assertContains(error("""{"cmd":"share","policy":"ask"}"""), "sheet or handoff")
      }

      test("credentials are saved, offered and answered") {
        withGoogle.start(fresh = false)
        val app = google.single()
        fun ask(request: String) =
          withGoogle.reply(Json.parseToJsonElement(request).jsonObject).toString()
        app.answers["google"] = "accounts=[a@b] choose=ask signed-in=none"
        app.answers["google passwords"] = """["a b"]"""
        app.answers["google waiting"] = """{"op":"get","entries":[{"id":"a b"}]}"""
        app.sent.clear()
        val asked =
          ask("""{"cmd":"credentials","policy":"ask","save":{"id":"a b","password":"p%"}}""")
        assertContains(
          asked,
          """{"policy":"ask","passwords":["a b"],"waiting":[{"op":"get","entries":[{"id":"a b"}]}]}""",
        )
        assertEquals(
          listOf("google choose ask", "google passwords save a+b p%25"),
          app.sent.take(2),
        )
        ask("""{"cmd":"credentials","answer":{"id":"a b"}}""")
        assertTrue("google answer a+b" in app.sent)
        ask("""{"cmd":"credentials","answer":"continue"}""")
        assertTrue("google answer first" in app.sent)
        assertContains(ask("""{"cmd":"credentials","answer":"scanned"}"""), "not scanned")
        assertContains(
          ask("""{"cmd":"credentials","answer":{"id":"x","password":"y"}}"""),
          "`save`",
        )
      }

      test("a resize takes a density by name or number, and refuses one it does not know") {
        bridge.start(fresh = false)
        val app = apps.single().first
        fun resize(density: String) =
          reply("""{"cmd":"resize","widthDp":400,"heightDp":800,"density":"$density"}""")
        resize("hdpi")
        assertEquals("device 400x800@1.5", app.sent.last())
        resize("320dpi")
        assertEquals("device 400x800@2.0", app.sent.last())
        assertEquals("false", resize("nodpi")["ok"]?.jsonPrimitive?.content)
        assertEquals("device 400x800@2.0", app.sent.last())
      }

      test("the control panels show what the app's services say, and set it") {
        withGoogle.start(fresh = true)
        val app = google.last()
        fun state(used: String, billing: String) {
          app.answers["billing"] = billing
          app.answers["state"] =
            """{"used":[$used],"answers":{"billing":"$billing","update":"available=none flow=accept download=auto"}}"""
        }
        app.failures["widget info"] = "the device has no app widgets"
        app.failures["glasses info"] = "no glasses are connected"
        app.failures["xr info"] = "no headset"
        app.answers["location"] = "51.5074, -0.1278"
        state("", "available=on purchase=buy products=[x ${'$'}1.99] purchases=[]")
        fun panels() =
          googleResult("""{"cmd":"controls"}""").getValue("panels").jsonArray.associate {
            it.jsonObject.getValue("id").jsonPrimitive.content to it.jsonObject
          }

        val panels = panels()
        assertEquals(setOf("location", "play-billing", "play-core"), panels.keys)
        val billing = panels.getValue("play-billing")
        assertEquals("false", billing["active"].toString())
        assertEquals(
          """{"available":true,"outcome":"ok","products":"x ${'$'}1.99","purchases":"0 (0 pending, 0 acknowledged)"}""",
          billing["values"].toString(),
        )
        // What apksim has nothing for is not offered.
        assertFalse("countryCode" in billing["controls"].toString())
        assertFalse("item_unavailable" in billing["controls"].toString())

        state("\"billing\"", "available=off purchase=pending products=any purchases=[]")
        val set =
          googleResult(
            """{"cmd":"controls","op":"set","panel":"play-billing","values":{"available":false,"outcome":"pending"}}""",
          )
        assertTrue("billing available off" in app.played)
        assertTrue("billing purchase pending" in app.played)
        assertEquals("true", set.getValue("panel").jsonObject["active"].toString())

        // An update has a version, and what no answer tells is what was chosen.
        app.answers["update"] = "available=none flow=accept download=auto"
        val core =
          googleResult(
            """{"cmd":"controls","op":"set","panel":"play-core","key":"priority","value":4}""",
          )
        assertTrue("update available 2100000 priority=4" in app.played, "${app.played}")
        assertContains(core.toString(), "\"priority\":4")

        // The page sets a scan's format and its value one after the other.
        app.answers["scan"] = "scans=0 open=false next=none"
        app.answers["state"] =
          """{"used":[],"answers":{"billing":"","scan":"scans=0 open=false next=none"}}"""
        for ((key, value) in
          listOf("barcodeFormat" to "EAN_13", "barcodeValue" to "4006381333931")) {
          googleResult(
            """{"cmd":"controls","op":"set","panel":"gms-scanner","key":"$key","value":"$value"}""",
          )
        }
        assertEquals(
          listOf("scan code format=ean13 4006381333931"),
          app.played.filter { it.startsWith("scan code") },
        )

        app.sent.clear()
        googleResult(
          """{"cmd":"controls","op":"set","panel":"location","key":"place","value":"Tokyo"}""",
        )
        assertTrue("location 35.6762 139.6503" in app.sent, "${app.sent}")
        // Those this device does not have are asked for once.
        assertFalse("glasses info" in app.sent)

        for ((request, why) in
          listOf(
            """"panel":"gms-pay","key":"outcome","value":"ok"""" to "no panel gms-pay",
            """"panel":"location","key":"speed","value":1""" to "no control speed",
            """"panel":"location","key":"lat","value":200""" to "lat must be in",
            """"panel":"play-billing","key":"products","value":"x"""" to "read-only",
            """"panel":"location"""" to "`key` is required",
          )) {
          assertContains(googleError("""{"cmd":"controls","op":"set",$request}"""), why)
        }
      }

      test("a control panel that changes by itself is an event, once a client has the panels") {
        bridge.start(fresh = true)
        val app = apps.last().first
        app.answers["location"] = "1.0, 2.0"
        for (line in listOf("widget info", "glasses info", "xr info")) app.failures[line] = "none"
        fun events() = lines().filter { it["event"]?.jsonPrimitive?.content == "controls" }

        Thread.sleep(AgloseControls.EVERY_MS)
        assertFalse("location" in app.sent)
        fields("""{"cmd":"controls"}""")
        assertTrue(events().isEmpty())
        app.answers["location"] = "35.6762, 139.6503"
        eventually("an event") { events().isNotEmpty() }
        assertContains(events().single()["panel"].toString(), "Tokyo")
      }

      test("a location is checked, set and read back, and a stopped route stays where it was") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["location"] = "48.850000, 2.350000"
        app.answers["location run"] = "moving: 73 points, 1676 s a loop"
        assertEquals(
          """{"lat":48.85,"lng":2.35}""",
          result("""{"cmd":"location","lat":48.85,"lng":2.35}"""),
        )
        assertTrue("location 48.85 2.35" in app.sent)
        result("""{"cmd":"location","route":"run"}""")
        assertTrue("location run" in app.sent)
        app.sent.clear()
        result("""{"cmd":"location","op":"stop"}""")
        assertEquals(listOf("location", "location 48.85 2.35", "location"), app.sent)
        app.failures["location bike"] = "location: a route needs at least two points"
        assertTrue("two points" in error("""{"cmd":"location","route":"bike"}"""))
        assertTrue("go together" in error("""{"cmd":"location","lat":5}"""))
        assertTrue("place" in error("""{"cmd":"location","place":"Paris"}"""))
      }

      test("a network mode sets both radios, and comes back online first") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["network"] =
          "network: live, offline; wifi on, not connected (offline), -50 dBm (level 4 of 4); mobile data off"
        val offline = result("""{"cmd":"network"}""")
        assertTrue(
          """"mode":"offline","wifi":true,"data":false,"connected":false""" in offline,
          offline,
        )
        app.sent.clear()
        result("""{"cmd":"network","mode":"cellular"}""")
        assertEquals(
          listOf("network", "network online", "network wifi off", "network cellular on", "network"),
          app.sent,
        )
        app.answers["network"] =
          "network: live, online; wifi off; mobile data on, connected (LTE), the default network"
        val cellular = result("""{"cmd":"network"}""")
        assertTrue(""""default":"cellular","metered":true""" in cellular, cellular)
        app.sent.clear()
        result("""{"cmd":"network","latencyMs":200,"kbps":500}""")
        assertEquals(listOf("network latency 200 bandwidth 500", "network"), app.sent)
      }

      test("sensors are read back by type, and what apksim refuses is an error") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["sensor"] =
          "sensors: 2, listeners: 0, events: 0; steps: 10.00  [Step Counter, type 19, on-change, 0 listeners, 0 events]"
        assertTrue(""""steps":10""" in result("""{"cmd":"health","steps":10}"""))
        app.failures["sensor heart-rate 80"] = "sensor: error: this device has no heart-rate sensor"
        assertTrue("no heart-rate sensor" in error("""{"cmd":"health","heartRate":80}"""))
        app.answers["sensor"] +=
          "; heart-rate: 81.00  [Heart rate, type 21, on-change, 0 listeners]"
        assertTrue(""""heartRate":81""" in result("""{"cmd":"health","heartRate":81}"""))
        result("""{"cmd":"rotary","delta":-3}""")
        assertEquals("rotary 3.0 1 20", app.sent.last())
      }

      test("a language and night mode are qualifiers, a shape is not") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.sent.clear()
        result("""{"cmd":"qualifiers","value":"+fr-rFR-night"}""")
        assertEquals(listOf("locale fr-FR", "appearance dark"), app.sent.take(2))
        app.sent.clear()
        result("""{"cmd":"qualifiers","value":"+ar-ldrtl"}""")
        assertEquals(listOf("locale ar", "debug rtl on"), app.sent.take(2))
        app.sent.clear()
        assertTrue("not land" in error("""{"cmd":"qualifiers","value":"+land"}"""))
        assertEquals(emptyList(), app.sent)
      }

      test("permissions, jobs, alarms and activities are read from apksim's lines") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["permission"] =
          "waiting: ACCESS_FINE_LOCATION; granted: CAMERA, health.READ_STEPS, app.OWN"
        val permissions = result("""{"cmd":"permissions"}""")
        for (name in
          listOf(
            "android.permission.ACCESS_FINE_LOCATION",
            "android.permission.CAMERA",
            "android.permission.health.READ_STEPS",
            "app.OWN",
          )) assertTrue(""""$name"""" in permissions, permissions)
        app.answers["jobs"] =
          "7: app/.Sync every 900 s (waits for charging/idle) ; 8: app/.Once running"
        val jobs = result("""{"cmd":"jobs"}""")
        assertTrue(""""jobId":7""" in jobs && """"intervalMs":900000""" in jobs, jobs)
        assertTrue(""""jobId":8""" in jobs, jobs)
        assertTrue(
          """"waitingFor":"charging/idle"""" in jobs && """"waitingFor":null""" in jobs,
          jobs,
        )
        app.answers["alarms"] = "type 3 at 1500 ; type 0 at 99 every 60 ms"
        val alarms = result("""{"cmd":"alarms"}""")
        assertTrue("ELAPSED_REALTIME" in alarms && """"intervalMs":60""" in alarms, alarms)
        app.answers["stack"] = "app.Detail=resumed; app.Main=stopped"
        assertEquals(
          """{"activities":[{"state":"resumed","activity":"app.Detail"},{"state":"stopped","activity":"app.Main"}]}""",
          result("""{"cmd":"activities"}"""),
        )
        app.failures["permission allow"] = "permission: no permission request is waiting"
        assertTrue("no permission" in error("""{"cmd":"permissions","answer":"grant"}"""))
      }

      test("a notification's buttons count from one") {
        bridge.start(fresh = false)
        val app = apps.single().first
        val list = """[{"key":"k","title":"Trip","icon":"aWNvbg=="}]"""
        app.answers["notifications shell"] = Base64.getEncoder().encodeToString(list.toByteArray())
        assertEquals(
          """{"notifications":[{"key":"k","title":"Trip"}]}""",
          result("""{"cmd":"notifications"}"""),
        )
        result("""{"cmd":"notification","key":"k","op":"action","index":0}""")
        assertEquals("notifications action k 1", app.sent.last())
      }

      test("a reply goes to the first button that takes one") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["notifications actions k"] =
          "1: Mark read ; 2: Reply (takes a text: Yes, On my way) ; 3: Mute"
        assertEquals(
          """{"key":"k","reply":"See you soon"}""",
          result("""{"cmd":"notification","key":"k","op":"reply","text":"See you soon"}"""),
        )
        assertEquals("notifications reply k See you soon", app.sent.last())
        result("""{"cmd":"notification","key":"k","op":"reply","index":1,"text":"Yes"}""")
        assertEquals("notifications reply k Yes", app.sent.last())
        val other =
          error("""{"cmd":"notification","key":"k","op":"reply","index":0,"text":"Yes"}""")
        assertContains(other, "action 1, not 0")
        val lines = error("""{"cmd":"notification","key":"k","op":"reply","text":"a\nb"}""")
        assertContains(lines, "one line")
        // A tag with a space in it.
        val key = "0|app|1|a tag|10001"
        val encoded = Base64.getEncoder().encodeToString(key.toByteArray())
        result("""{"cmd":"notification","key":"$key","op":"dismiss"}""")
        assertEquals("notifications dismiss b64:$encoded", app.sent.last())
      }

      test("the watch's own screens go by the simulator's names") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.failures["launcher status"] = "no launcher (start a watch with --launcher)"
        assertEquals("{}", result("""{"cmd":"home"}"""))
        assertTrue("surface" !in reply("""{"cmd":"info"}""").getValue("result").jsonObject)
        app.failures.clear()
        app.answers["launcher status"] = "face"
        assertEquals("""{"surface":"watchface"}""", result("""{"cmd":"home"}"""))
        app.answers["launcher status"] = "notifications"
        assertEquals(
          """{"surface":"notifications"}""",
          result("""{"cmd":"notifications","op":"open"}"""),
        )
        assertTrue("launcher notifications" in app.sent)
        app.answers["launcher status"] = "apps"
        app.answers["launcher list"] = """1: app/.Main "Run; now" ; 2: app/other.Second "Laps""""
        app.answers["notifications ongoing"] = "1: Morning run — Lap 1 05:12 ; 2: Kettle — 01:30"
        assertEquals(
          """{"surface":"launcher","apps":[""" +
            """{"label":"Run; now","component":"app.Main"},""" +
            """{"label":"Laps","component":"other.Second"}],"ongoing":[""" +
            """{"title":"Morning run","status":"Lap 1 05:12"},""" +
            """{"title":"Kettle","status":"01:30"}]}""",
          result("""{"cmd":"launcher"}"""),
        )
        assertEquals(
          """{"component":"other.Second"}""",
          result("""{"cmd":"launcher","label":"laps"}"""),
        )
        assertEquals("launcher open 2", app.sent.last())
        result("""{"cmd":"launcher","index":0}""")
        assertEquals("launcher open 1", app.sent.last())
        assertContains(error("""{"cmd":"launcher","index":2}"""), "2 apps, no 2")
        result("""{"cmd":"ongoing","op":"tap","index":1}""")
        assertTrue("notifications ongoing 2" in app.sent)
        app.answers["notifications ongoing"] = "none"
        assertEquals("""{"ongoing":[]}""", result("""{"cmd":"ongoing"}"""))
      }

      test("a tile is taken away once it is the one shown") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["tile list"] = """tiles: app/.Steps "Steps"; app/other.Goal "Goal""""
        app.answers["tile"] = "app/.Steps shown requests=1 renders=1"
        app.answers["launcher status"] = "tiles"
        assertEquals(
          """{"available":[{"component":"app.Steps","label":"Steps"},""" +
            """{"component":"other.Goal","label":"Goal"}],"page":"app.Steps",""" +
            """"status":"shown requests=1 renders=1","surface":"tiles"}""",
          result("""{"cmd":"tiles","op":"show","component":".Steps"}"""),
        )
        assertTrue("tile show app.Steps" in app.sent)
        app.sent.clear()
        result("""{"cmd":"tiles","op":"remove","index":1}""")
        assertEquals(
          listOf("tile show other.Goal", "tile remove"),
          app.sent.filter { " " in it && "list" !in it && "status" !in it },
        )
        app.sent.clear()
        result("""{"cmd":"tiles","op":"show","component":"app/app.Steps"}""")
        result("""{"cmd":"tiles","op":"show","component":"app/.Steps"}""")
        assertEquals(2, app.sent.count { it == "tile show app.Steps" })
        app.answers["tile"] = "no tile"
        assertContains(result("""{"cmd":"tiles"}"""), """"page":null,"surface"""")
        assertContains(error("""{"cmd":"tiles","op":"next"}"""), "not next")
      }

      test("a watch face has its slots, sources and style in the simulator's fields") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["watchface"] =
          "app/.Plain shown; slot 100 [91,295][204,386] SHORT_TEXT: app/.Count SHORT_TEXT shown " +
            """requests=1 answers=2 text="0; slot 7 off" title="a" description="The \"count\"\nof taps" icon tap; """ +
            "slot 101 [250,295][363,386] LONG_TEXT,SHORT_TEXT; " +
            """slot 102 off SHORT_TEXT: battery SHORT_TEXT shown text="60" icon"""
        app.answers["watchface style"] = "color=red*|green hour=0..24,12"
        app.answers["watchface list"] = """watch faces: app/.Plain "Plain""""
        app.answers["complication list"] =
          """complications: app/.Broken "Broken" SHORT_TEXT; app/.Count "Count" SHORT_TEXT,RANGED_VALUE"""
        val shown =
          """{"watchFace":"app/.Plain","kind":"androidx","rendering":false,"error":null,"slots":[""" +
            """{"id":100,"supportedTypes":[3],"bounds":{"left":91,"top":295,"right":204,"bottom":386,""" +
            """"centerX":147,"centerY":340}},""" +
            """{"id":101,"supportedTypes":[4,3],"bounds":{"left":250,"top":295,"right":363,""" +
            """"bottom":386,"centerX":306,"centerY":340}},{"id":102,"supportedTypes":[3]}],""" +
            """"configurations":[{"id":"color","value":"red","options":[{"id":"red"},{"id":"green"}]},""" +
            """{"id":"hour","value":"12","min":"0","max":"24"}],"complications":[""" +
            """{"slot":100,"source":"app/.Count","type":3,"updates":2,"text":"0; slot 7 off",""" +
            """"title":"a","hasTapAction":true},""" +
            """{"slot":102,"source":"battery","type":3,"text":"60","hasTapAction":false}],""" +
            """"available":{"watchFaces":["app/.Plain"],"complicationSources":["app/.Broken","app/.Count"]}}"""
        assertEquals(shown, result("""{"cmd":"watchface"}"""))
        fun sent(request: String): List<String> {
          app.sent.clear()
          result(request)
          return app.sent.filter { it.startsWith("tap ") || it.count { c -> c == ' ' } > 1 }
        }
        assertEquals(
          listOf("watchface show .Plain"),
          sent("""{"cmd":"watchface","op":"set","component":".Plain"}"""),
        )
        assertEquals(
          listOf("watchface set 101 battery LONG_TEXT"),
          sent(
            """{"cmd":"watchface","op":"complication","slot":101,"component":"battery","type":4}""",
          ),
        )
        assertEquals(
          listOf("watchface set 100"),
          sent("""{"cmd":"watchface","op":"uncomplication","slot":100}"""),
        )
        assertEquals(
          listOf("watchface style color=green", "watchface style hour=3"),
          sent("""{"cmd":"watchface","op":"config","config":{"color":"green","hour":3}}"""),
        )
        assertContains(error("""{"cmd":"watchface","op":"tap","slot":100}"""), "covers the face")
        app.activity = "dev.apksim.WearWatchFaces\$FaceActivity"
        assertEquals(
          """{"slot":100,"tapped":true}""",
          result("""{"cmd":"watchface","op":"tap","slot":100}"""),
        )
        assertTrue("tap 147 340" in app.sent)
        assertEquals(
          listOf("watchface style color=red"),
          sent("""{"cmd":"watchface","op":"config","values":{"color":"red"}}"""),
        )
        app.answers["watchface style"] = "theme=Deep Blue*|Red size=(16 bytes)*"
        assertContains(
          result("""{"cmd":"watchface"}"""),
          """{"id":"theme","value":"Deep Blue","options":[{"id":"Deep Blue"},{"id":"Red"}]},""" +
            """{"id":"size","value":"(16 bytes)"""",
        )
        assertContains(error("""{"cmd":"watchface","op":"tap","slot":102}"""), "no slot 102")
        assertContains(error("""{"cmd":"watchface","op":"pushed"}"""), "not pushed")
        assertContains(
          error("""{"cmd":"watchface","op":"set","slot":1}"""),
          "does not take slot",
        )
        assertContains(
          error("""{"cmd":"watchface","op":"set","component":"no.apk"}"""),
          "no such APK",
        )
        app.answers["watchface"] = "app/.Plain error: it threw"
        assertContains(error("""{"cmd":"watchface","op":"set","component":".Plain"}"""), "it threw")
      }

      test("a complication needs no watch face") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["watchface"] = "no watch face"
        app.answers["watchface list"] = "watch faces: none (no service with the category X)"
        app.answers["complication list"] = """complications: app/.Count "Count" SHORT_TEXT"""
        app.answers["complication"] =
          "app/.Count RANGED_VALUE shown requests=1 answers=1 value=4.0 title=\"C:\\\\new\" tap"
        assertEquals(
          """{"watchFace":null,"complications":[{"source":"app/.Count","type":5,"updates":1,""" +
            """"text":null,"title":"C:\\new","value":4.0,"hasTapAction":true}],""" +
            """"available":{"watchFaces":[],"complicationSources":["app/.Count"]}}""",
          result(
            """{"cmd":"watchface","op":"complication","component":".Count","type":"ranged_value"}""",
          ),
        )
        assertTrue("complication show .Count RANGED_VALUE" in app.sent)
        assertEquals("""{"tapped":true}""", result("""{"cmd":"watchface","op":"tap"}"""))
        result("""{"cmd":"watchface","op":"unset"}""")
        assertTrue("watchface remove" !in app.sent)
        assertTrue("complication tap" in app.sent)
        app.answers["complication"] = "no complication"
        assertContains(
          result("""{"cmd":"watchface","op":"uncomplication"}"""),
          """"complications":[]""",
        )
        assertTrue("complication remove" in app.sent)
        assertContains(
          error("""{"cmd":"watchface","op":"complication","component":".Count","slot":1}"""),
          "no watch face",
        )
      }

      test("widgets are named as in the simulator, by class, short class or label") {
        bridge.start(fresh = false)
        val app = apps.single().first
        val info =
          """{"providers":[{"provider":"app.Clock","label":"Time"}],"widgets":[],"shown":false}"""
        app.answers["widget info"] = info
        assertEquals(info, result("""{"cmd":"widgets"}"""))
        fun sent(request: String): List<String> {
          app.sent.clear()
          result(request)
          return app.sent.filter { it != "widget info" }
        }
        assertEquals(
          listOf("widget add app.Clock 2x1 0,3"),
          sent(
            """{"cmd":"widget","action":"add","provider":"Clock","spanX":2,"spanY":1,"cellX":0,"cellY":3}""",
          ),
        )
        for (name in listOf("Time", ".Clock", "app/.Clock", "app/app.Clock")) {
          assertEquals(
            listOf("widget add app.Clock"),
            sent("""{"cmd":"widget","action":"add","provider":"$name"}"""),
          )
        }
        assertEquals(
          listOf("widget resize 4 3x2"),
          sent("""{"cmd":"widget","action":"resize","widgetId":4,"spanX":3,"spanY":2}"""),
        )
        assertEquals(
          listOf("widget configure 4"),
          sent("""{"cmd":"widget","action":"reconfigure","widgetId":4}"""),
        )
        assertEquals(listOf("widget update"), sent("""{"cmd":"widget","action":"update"}"""))
        assertEquals(
          listOf("widget pin accept"),
          sent("""{"cmd":"widget","action":"pin","answer":"accept"}"""),
        )
        assertContains(error("""{"cmd":"widget","action":"add","provider":"ock"}"""), "[app.Clock]")
        assertContains(error("""{"cmd":"widget","action":"remove"}"""), "widgetId")
        assertContains(
          error("""{"cmd":"widget","action":"add","provider":"Clock","spanX":2}"""),
          "together",
        )
      }

      test("a headset's view and head keep what a command leaves out") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["xr info"] =
          """{"space":"full","scene":true,"yaw":5,"pitch":0,"distance":1.6,"focus":null,"guides":true,""" +
            """"passthrough":1,"panels":[{"name":"main","width":2048,"height":1280,"metres":[1.024,0.64],""" +
            """"position":[0,0.5,0],"bounds":[1,2,3,4]}],"head":[0,0.25,1.5,0,-3],"planes":5,"anchors":0,""" +
            """"persistedAnchors":0}"""
        val described =
          result("""{"cmd":"xr","space":"full","pitch":10,"head":{"x":1},"roomGuides":false}""")
        assertEquals(
          listOf(
            "xr space full",
            "xr view 5.0 10.0 1.6",
            "xr guides off",
            "xr head 1.0 0.25 1.5 0 -3",
          ),
          app.sent.filter { it.startsWith("xr ") && it != "xr info" },
        )
        assertContains(described, """"focus":"none","roomGuides":true""")
        assertContains(described, """"head":{"x":0,"y":0.25,"z":1.5,"yaw":0,"pitch":-3}""")
        assertContains(described, """"widthMeters":1.024,"heightMeters":0.64,"x":0,"y":0.5,"z":0""")
        app.sent.clear()
        result("""{"cmd":"xr"}""")
        assertEquals(listOf("xr info"), app.sent)
        assertContains(error("""{"cmd":"xr","action":"spin"}"""), "not spin")
      }

      test("the session page's wheel scrolls, and only up and down") {
        bridge.start(fresh = false)
        val app = apps.single().first
        result("""{"cmd":"scroll","x":5,"y":6,"vscroll":-1.5,"hscroll":0.1,"settleMs":0}""")
        assertTrue("wheel 5 6 -1.5" in app.sent)
        assertContains(
          error("""{"cmd":"scroll","x":5,"y":6,"vscroll":0,"hscroll":2}"""),
          "use swipe",
        )
      }

      test("AI glasses have the simulator's names, and a screen of their own") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["glasses info"] =
          """{"display":2,"device":"Glasses","active":true,"battery":80,"charging":true,"visuals":true,"audio":true}"""
        val described = result("""{"cmd":"glasses","batteryLevel":30,"visualsOn":false}""")
        assertContains(described, """"deviceName":"Glasses","active":true,"batteryLevel":80""")
        assertTrue("glasses battery 30 charging" in app.sent)
        assertTrue("glasses visuals off" in app.sent)
        assertEquals(
          """{"gesture":"swipe_forward","display":2}""",
          result("""{"cmd":"touchpad","gesture":"swipe_forward"}"""),
        )
        assertTrue("glasses swipe forward" in app.sent)
        assertContains(error("""{"cmd":"touchpad","gesture":"pinch"}"""), "not pinch")
        assertContains(error("""{"cmd":"screenshot","display":3}"""), "the glasses' 2")
        app.failures["glasses info"] = "no glasses are connected"
        assertContains(error("""{"cmd":"screenshot","display":2}"""), "no display 2")
      }

      test("a battery command says only what changes, and reads the whole back") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["battery"] = "battery: 100%, unplugged, saver off"
        app.answers["battery 9 unplugged saver on"] = "battery: 9%, unplugged, saver on"
        assertEquals(
          """{"level":100,"plugged":"none","charging":false,"powerSave":false}""",
          result("""{"cmd":"battery"}"""),
        )
        assertEquals(
          """{"level":9,"plugged":"none","charging":false,"powerSave":true}""",
          result("""{"cmd":"battery","level":9,"plugged":"none","powerSave":true}"""),
        )
      }

      test("weather goes in as Celsius and comes back in the watch's unit") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["watch weather"] =
          "weather on now rain precip 80 uv 1 temp 50F; hour 2 snow precip 80 uv 1 temp 32F; " +
            "day 0 rain precip 80 uv 1 night rain high 59F low 41F; " +
            "day 1 sunny precip 80 uv 1 night clear high 68F low 41F"
        assertEquals(
          """{"available":true,"condition":6,"temperature":50,"temperatureHigh":59,""" +
            """"temperatureLow":41,"temperatureUnit":"F","chanceOfPrecipitation":80,"uvIndex":1}""",
          result(
            """{"cmd":"weather","condition":"RAIN","temperature":50,"temperatureHigh":59,""" +
              """"temperatureLow":41,"temperatureUnit":"F","chanceOfPrecipitation":80,"uvIndex":1,""" +
              """"hours":[{"hour":2,"condition":7,"temperature":32}],""" +
              """"days":[{"conditionDay":"SUNNY","conditionNight":"clear","temperatureHigh":68},""" +
              """{"condition":"FOG"}]}""",
          ),
        )
        assertEquals(
          listOf(
            "watch weather unit f",
            "watch weather rain temp 10.00 precip 80 uv 1",
            "watch weather day 0 high 15.00 low 5.00",
            "watch weather hour 2 snow temp 0.00",
            "watch weather day 1 sunny night clear high 20.00",
            "watch weather day 2 fog",
            "watch weather",
          ),
          app.sent.takeLast(7),
        )
        // With no unit given, degrees are in the watch's.
        result("""{"cmd":"weather","temperature":212,"available":false}""")
        assertEquals(
          listOf("watch weather temp 100.00", "watch weather off", "watch weather"),
          app.sent.takeLast(3),
        )
      }

      test("weather that cannot be set changes nothing") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["watch weather"] =
          "weather on now clear precip 10 uv 3 temp 21C; " +
            "day 0 clear precip 10 uv 3 night clear high 24C low 16C"
        for (request in
          listOf(
            """{"cmd":"weather","temperature":3,"hours":[{"condition":"hail"}]}""",
            """{"cmd":"weather","temperature":3,"days":[{"conditionDay":1,"chanceOfPrecipitationNight":4}]}""",
            """{"cmd":"weather","temperature":3,"temperatureUnit":"K"}""",
          )) {
          assertTrue(error(request).startsWith("weather: "), error(request))
        }
        assertTrue(app.sent.none { it.startsWith("watch weather ") })
      }

      test("a step goal is set on the watch and read back") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["watch step-goal 8000"] =
          "watch worn, heart-rate 72, steps 1200 of 8000, interactive"
        app.answers["sensor"] =
          "heart_rate: 72.00  [Heart, type 21, on]; steps: 1200.00  [Steps, type 19, on]"
        assertEquals(
          """{"heartRate":72,"steps":1200,"stepGoal":8000}""",
          result("""{"cmd":"health","stepGoal":8000}"""),
        )
      }

      test("an exercise's totals go in as what they lack") {
        bridge.start(fresh = false)
        val app = apps.single().first
        val today = " | today steps=130 distance=20.0m calories=1.5kcal floors=0.0"
        app.answers["whs"] =
          "exercise active running active=12s steps=30 distance=20.0m calories=1.5kcal laps=1 " +
            "floors=0.0 climbed=2.5m$today | heart-rate off-body | asleep | lacks golf yoga"
        assertEquals(
          """{"exercise":{"state":"ACTIVE","exerciseType":"RUNNING","activeDurationMs":12000,""" +
            """"lapCount":1,"elevationGainMeters":2.5,"steps":30,"distanceMeters":20.0,""" +
            """"calories":1.5,"floors":0.0,"otherAppActive":false},"today":{"steps":130,""" +
            """"distanceMeters":20.0,"calories":1.5,"floors":0.0},""" +
            """"heartRateAvailability":"UNAVAILABLE_DEVICE_OFF_BODY",""" +
            """"locationAvailability":"AVAILABLE","asleep":true,"lacks":["golf","yoga"]}""",
          result("""{"cmd":"whs"}"""),
        )
        app.sent.clear()
        result(
          """{"cmd":"whs","op":"exerciseUpdate","steps":100,"distanceMeters":20,"calories":2,""" +
            """"heartRate":140,"paceMillisPerKm":400000}""",
        )
        assertEquals(
          listOf("whs", "sensor steps +70", "whs calories 0.5", "sensor heart-rate 140") +
            listOf("whs speed 2.5", "whs"),
          app.sent.toList(),
        )
        app.sent.clear()
        assertTrue(
          "down from 30 to 10" in error("""{"cmd":"whs","op":"exerciseUpdate","steps":10}"""),
        )
        assertEquals(listOf("whs"), app.sent.toList())

        app.answers["whs"] = "exercise none | other-app yoga$today"
        app.sent.clear()
        val none = result("""{"cmd":"whs","op":"exerciseUpdate","steps":10,"speedMps":3}""")
        assertTrue(
          """{"state":"UNKNOWN","otherAppActive":true,"otherAppExerciseType":"YOGA"}""" in none,
          none,
        )
        assertEquals(listOf("whs", "whs speed 3", "whs"), app.sent.toList())
      }

      test("what a watch does and lacks goes by apksim's words") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["whs"] =
          "exercise none | today steps=0 distance=0.0m calories=0.0kcal floors=0.0 | lacks falls golf"
        fun sent(request: String): List<String> {
          app.sent.clear()
          result("""{"cmd":"whs",$request}""")
          return app.sent.filter { it != "whs" }
        }
        assertEquals(
          listOf("whs gps no-gnss"),
          sent(""""op":"availability","dataType":"LOCATION","availability":"NO_GNSS""""),
        )
        assertEquals(
          listOf("whs heart-rate auto"),
          sent(""""op":"availability","availability":"AVAILABLE""""),
        )
        assertEquals(
          listOf("whs end pause-expired"),
          sent(""""op":"endExercise","reason":"AUTO_END_PAUSE_EXPIRED""""),
        )
        assertEquals(
          listOf("whs other-app stationary-biking"),
          sent(""""op":"otherAppExercise","exerciseType":"BIKING_STATIONARY""""),
        )
        assertEquals(
          listOf("whs other-app off"),
          sent(""""op":"otherAppExercise","active":false"""),
        )
        assertEquals(listOf("whs fall"), sent(""""op":"healthEvent""""))
        assertEquals(listOf("whs asleep"), sent(""""op":"userActivity","state":"ASLEEP""""))
        // The exercises are given anew; what else the watch lacks stays.
        val lacks =
          sent(""""op":"capabilities","exerciseTypes":["RUNNING","GOLF"],"autoPause":false""")
            .single()
            .split(' ')
            .drop(2)
        assertTrue(lacks.containsAll(listOf("falls", "auto-pause", "walking", "hiit")), "$lacks")
        assertTrue("running" !in lacks && "golf" !in lacks, "$lacks")

        val reset = sent(""""op":"reset"""")
        assertTrue(reset.all { it.startsWith("whs ") } && "whs lacks nothing" in reset, "$reset")

        app.sent.clear()
        for (request in
          listOf(
            """{"cmd":"whs","op":"lap"}""",
            """{"cmd":"whs","op":"endExercise"}""",
            """{"cmd":"whs","op":"metrics","elevationGainMeters":3}""",
            """{"cmd":"whs","op":"status","steps":3}""",
            """{"cmd":"whs","op":"metrics","latitude":3}""",
            """{"cmd":"whs","op":"healthEvent","type":"LOW_HR"}""",
            """{"cmd":"whs","op":"otherAppExercise","exerciseType":"CHESS"}""",
          )) assertTrue(error(request).startsWith("whs: "), error(request))
        assertEquals(emptyList(), app.sent.toList())
      }

      test("a launch option is one that the launcher's script reads") {
        val launcher = tmp.newFile("apksim").apply { writeText("    --processes)\n") }
        assertTrue(AgloseBridge.takes(launcher, "--processes"))
        assertTrue(!AgloseBridge.takes(launcher, "--launcher"))
        assertTrue(!AgloseBridge.takes(File(tmp.root, "none"), "--processes"))
      }

      test("the cameras see a picture or the test card") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["camera"] = "camera image; open: none"
        val picture = tmp.newFile("a code.png")
        app.sent.clear()
        assertEquals(
          """{"answer":"camera image; open: none"}""",
          result("""{"cmd":"camera","image":"$picture"}"""),
        )
        result("""{"cmd":"camera","image":null}""")
        assertEquals(
          listOf("camera image $picture", "camera", "camera pattern", "camera"),
          app.sent.toList(),
        )
        app.sent.clear()
        val frame = """{"base64":"${Base64.getEncoder().encodeToString("jpeg".toByteArray())}"}"""
        repeat(2) { result("""{"cmd":"camera","frame":$frame}""") }
        val film = File(app.sent.last().removePrefix("camera image "))
        assertEquals(listOf("camera image $film", "camera image $film"), app.sent.toList())
        assertEquals("jpeg", film.readText())
        result("""{"cmd":"camera","live":false}""")
        assertTrue(!film.exists())
        assertEquals(listOf("camera pattern", "camera"), app.sent.drop(2))
        assertTrue("no such image" in error("""{"cmd":"camera","image":"/none.png"}"""))
      }

      test("a recording is kept at its path when it stops, at its limit or with the app") {
        bridge.start(fresh = false)
        val app = apps.single().first
        val file = File(tmp.root, "movies/a tour.avi")
        fun start(more: String = "") = result("""{"cmd":"screenrecord","path":"$file"$more}""")
        assertTrue(""""state":"recording"""" in start())
        val movie = app.sent.last().removePrefix("record start ")
        assertTrue(' ' !in movie, movie)
        assertTrue("is running" in error("""{"cmd":"screenrecord","path":"$file"}"""))
        File(movie).writeText("frames")
        assertTrue(""""state":"stopped"""" in result("""{"cmd":"screenrecord","op":"stop"}"""))
        assertEquals("record stop", app.sent.last())
        assertEquals("frames", file.readText())
        assertTrue(!File(movie).exists())
        assertEquals("""{"state":"idle"}""", result("""{"cmd":"screenrecord"}"""))
        assertTrue("no recording" in error("""{"cmd":"screenrecord","op":"stop"}"""))

        fun events() = lines().filter { it["event"]?.jsonPrimitive?.content == "screenrecord" }
        start(""","maxSeconds":1""")
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (events().isEmpty() && System.nanoTime() < end) Thread.sleep(20)
        assertEquals("timeLimit", events().single()["reason"]?.jsonPrimitive?.content)

        // Turned meanwhile: apksim has stopped by itself, and what there is is kept.
        app.failures["record stop"] = "not recording"
        start()
        bridge.close()
        assertEquals("quit", events().last()["reason"]?.jsonPrimitive?.content)
        assertEquals("stopped", events().last()["state"]?.jsonPrimitive?.content)
      }

      test("an intent goes through the device's shell, its activity in the app's own package") {
        bridge.start(fresh = false)
        val app = apps.single().first
        result(
          """{"cmd":"startActivity","intent":{"component":".Detail","extras":{"title":"a 'b","n":7}}}""",
        )
        result("""{"cmd":"broadcast","action":"app.PING"}""")
        assertEquals(
          listOf(
            listOf(
              "am",
              "start",
              "-W",
              "-n",
              "app/.Detail",
              "--es",
              "title",
              "a 'b",
              "--ei",
              "n",
              "7",
            ),
            listOf("am", "broadcast", "-a", "app.PING"),
          ),
          app.shells,
        )
        assertTrue("needs a component" in error("""{"cmd":"startActivity"}"""))
      }

      test("the log is dumped by level, tag and place, and starts again once cleared") {
        bridge.start(fresh = false)
        fun log(level: Char, tag: String, message: String) =
          appLog(AgloseApp.LogLine(level, java.time.Instant.EPOCH, 7, tag, message))
        log('D', "Net", "one")
        log('W', "Net", "two")
        log('E', "Ui", "three")
        fun dump(fields: String = "") =
          reply("""{"cmd":"logcat"$fields}""").getValue("result").jsonObject
        fun messages(dump: JsonObject) =
          dump.getValue("entries").jsonArray.map { it.jsonObject.string("message") }
        val all = dump()
        assertEquals(listOf("one", "two", "three"), messages(all))
        assertTrue(
          all
            .getValue("lines")
            .jsonArray
            .last()
            .jsonPrimitive
            .content
            .endsWith("42     7 E Ui: three"),
        )
        assertEquals(
          listOf("three"),
          messages(dump(""","default":"W","filters":{"Net":"S"}""")),
        )
        assertEquals(listOf("two", "three"), messages(dump(""","tail":2""")))
        result("""{"cmd":"restart"}""")
        log('I', "Ui", "again")
        assertEquals(
          listOf(42, 43),
          dump(""","tail":2""").getValue("entries").jsonArray.map { it.jsonObject.int("pid") },
        )
        val seen = ""","since":${dump()["next"]},"generation":${all["generation"]}"""
        assertEquals(emptyList(), messages(dump(seen)))
        result("""{"cmd":"logcat","op":"clear"}""")
        log('I', "Ui", "four")
        val after = dump(seen)
        assertEquals(listOf("four"), messages(after))
        assertEquals("true", after["reset"]?.jsonPrimitive?.content)
        assertTrue("dump or clear" in error("""{"cmd":"logcat","op":"follow"}"""))
      }

      test("a log that is full drops its oldest lines, and a place in it still holds") {
        val log = AgloseLog(capacity = 2)
        fun dump(since: Int) =
          log.handle(Json.parseToJsonElement("""{"since":$since}""").jsonObject)
        for (message in listOf("one", "two", "three")) {
          log.add(
            AgloseApp.LogLine('I', java.time.Instant.EPOCH, 1, "Tag", message),
            AgloseLog.Run(),
          )
        }
        assertEquals(2, dump(0).getValue("entries").jsonArray.size)
        assertEquals(3, dump(0).int("next"))
        assertEquals(1, dump(2).getValue("entries").jsonArray.size)
      }

      test("a restart is not the app exiting, but the app ending by itself is") {
        bridge.start(fresh = false)
        reply("""{"cmd":"restart","keepData":false}""")
        assertEquals(listOf(false, true), apps.map { it.second })
        assertTrue(apps.first().first.closed)
        assertEquals(emptyList(), exits)
        reply("""{"cmd":"resize","widthDp":400,"heightDp":800}""")
        reply("""{"cmd":"restart"}""")
        assertTrue("device 400x800" in apps.last().first.sent)
        apps.last().first.exit.complete(AgloseApp.Exit(10, "the app crashed"))
        assertEquals(listOf(10), exits)
        assertEquals("exit", lines().last()["event"]?.jsonPrimitive?.content)
      }

      test("live frames reach the desktop window's reader, at each size") {
        val app = AgloseBridgeFakeApp(pid = 42)
        val file = File(tmp.root, "frames")
        FramePump(app, file) {}
          .use {
            FrameReader(file).use { reader ->
              for ((width, height) in listOf(16 to 32, 64 to 48)) {
                app.pictures +=
                  AgloseFrames.Frame(width, height, nowMicros()) {
                    it.fill(Color.RED.rgb, 0, width * height)
                  }
                val deadline = System.nanoTime() + 10_000_000_000
                var frame: FrameReader.Frame? = null
                while (frame == null && System.nanoTime() < deadline) {
                  frame = reader.read()
                  Thread.sleep(2)
                }
                val image = assertNotNull(frame).image
                assertEquals(width to height, image.width to image.height)
                val color = Color(image.getRGB(width / 2, height / 2))
                assertEquals(Color.RED, color)
                assertTrue(System.nanoTime() - frame.capturedNanos in 0..10_000_000_000)
              }
            }
          }
      }

      test("settings are read, put and deleted, and one that is not there is null") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.shellAnswers["settings get global here"] = "0"
        app.shellAnswers["settings get global gone"] = "null"
        assertEquals(
          "0",
          fields("""{"cmd":"settings","namespace":"global","key":"here"}""")["value"]
            ?.jsonPrimitive
            ?.content,
        )
        assertEquals(
          JsonNull,
          fields("""{"cmd":"settings","op":"get","namespace":"global","key":"gone"}""")["value"],
        )
        fields("""{"cmd":"settings","namespace":"secure","key":"mine","value":"a b"}""")
        assertEquals(listOf("settings", "put", "secure", "mine", "a b"), app.shells.last())
        fields("""{"cmd":"settings","op":"delete","namespace":"secure","key":"mine"}""")
        assertEquals(listOf("settings", "delete", "secure", "mine"), app.shells.last())
        val ran = app.shells.size
        assertTrue(
          "`op`" in error("""{"cmd":"settings","op":"list","namespace":"global","key":"k"}"""),
        )
        assertTrue("`namespace`" in error("""{"cmd":"settings","namespace":"mine","key":"k"}"""))
        assertEquals(ran, app.shells.size)
      }

      test("a shell line goes as it is, words are quoted, and a failure says its status") {
        bridge.start(fresh = false)
        val app = apps.single().first
        fun base64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())
        app.answers["tabshell full " + base64("echo a && echo b")] = "ok 0 " + base64("a\nb\n")
        app.answers["tabshell full " + base64("'echo' 'it'\\''s'")] = "ok 0 " + base64("it's\n")
        app.answers["tabshell full " + base64("true")] = "ok 0"
        app.answers["tabshell full " + base64("nosuch")] = "ok 127 " + base64("not found\n")
        fun output(request: String) =
          fields(request).getValue("result").jsonObject["output"]?.jsonPrimitive?.content
        assertEquals("a\nb\n", output("""{"cmd":"shell","command":"echo a && echo b"}"""))
        assertEquals("it's\n", output("""{"cmd":"shell","args":["echo","it's"]}"""))
        assertEquals("", output("""{"cmd":"shell","command":"true"}"""))
        assertEquals("shell: exit 127: not found", error("""{"cmd":"shell","command":"nosuch"}"""))
        assertTrue("required" in error("""{"cmd":"shell"}"""))
        assertTrue("required" in error("""{"cmd":"shell","command":"a","args":["b"]}"""))
      }

      test("properties and the package are read from what the shell prints") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.shellAnswers["getprop"] = "[ro.build.tags]: [test-keys]\n[ro.empty]: []"
        val properties = fields("""{"cmd":"getprop"}""").getValue("properties").jsonObject
        assertEquals("test-keys", properties["ro.build.tags"]?.jsonPrimitive?.content)
        assertEquals("", properties["ro.empty"]?.jsonPrimitive?.content)
        app.shellAnswers["dumpsys package app"] =
          "  Package [app] (1):\n    versionCode=7 minSdk=26 targetSdk=36\n    versionName=1.0"
        app.shellAnswers["pm path app"] = "package:/app.apk"
        val info = fields("""{"cmd":"package"}""")
        assertEquals(
          listOf("1.0", "7", "36", "/app.apk"),
          listOf("versionName", "versionCode", "targetSdk", "path").map {
            info[it]?.jsonPrimitive?.content
          },
        )
        app.shellAnswers["pm list packages"] = "package:app\npackage:other"
        assertEquals(
          """["other"]""",
          fields("""{"cmd":"packages","filter":"oth"}""")["packages"].toString(),
        )
      }

      test("the node at a pixel is the deepest one the hierarchy lists") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["ui at 200 850"] = """{"path":["w1","v1","c2","c99"]}"""
        app.answers["ui at 5 9000"] = """{"path":[]}"""
        val node = fields("""{"cmd":"nodeAt","x":200,"y":850}""").getValue("node").jsonObject
        assertEquals("Item 1", node["text"]?.jsonPrimitive?.content)
        assertEquals(JsonNull, fields("""{"cmd":"nodeAt","x":5,"y":9000}""")["node"])
      }

      test("the app leaves the screen, comes back, dies and starts a service") {
        bridge.start(fresh = false)
        val app = apps.single().first
        fields("""{"cmd":"home"}""")
        assertEquals(listOf("home", "launcher status"), app.sent.takeLast(2))
        assertEquals("app.Main", fields("""{"cmd":"launch"}""")["activity"]?.jsonPrimitive?.content)
        assertEquals(listOf("monkey", "-p", "app"), app.shells.last().take(3))
        fields("""{"cmd":"kill"}""")
        assertEquals("process-death", app.sent.last())
        fields("""{"cmd":"startService","component":".Sync"}""")
        assertEquals(listOf("am", "start-service", "-n", "app/.Sync"), app.shells.last())
      }

      test("a picker gets files or is cancelled, and a phone has no ambient mode") {
        bridge.start(fresh = false)
        val app = apps.single().first
        fields("""{"cmd":"pick","answer":"next","files":["/tmp/a.png","/sdcard/b.png"]}""")
        assertEquals("pick /tmp/a.png /sdcard/b.png", app.sent.last())
        fields("""{"cmd":"pick","cancel":true}""")
        assertEquals("pick cancel", app.sent.last())
        assertTrue("space" in error("""{"cmd":"pick","path":"/tmp/a b.png"}"""))
        assertTrue("required" in error("""{"cmd":"pick"}"""))
        assertTrue("watch" in error("""{"cmd":"ambient","value":true}"""))
        assertEquals("pick cancel", app.sent.last())
      }

      test("Play services commands need a build that has them") {
        bridge.start(fresh = true)
        val error = reply("""{"cmd":"billing"}""").getValue("error").jsonPrimitive.content
        assertContains(error, "no Play services")
        assertTrue("billing purchase buy" !in apps.single().first.sent)
      }

      test("a purchase goes through at once, after a restart too, until told otherwise") {
        withGoogle.start(fresh = true)
        assertTrue("billing purchase buy" in google.single().sent)
        google("""{"cmd":"restart"}""")
        val app = google.last()
        assertTrue("billing purchase buy" in app.sent)
        app.answers["billing"] =
          "available=on purchase=cancel products=[pro ${'$'}4.99] " +
            "purchases=[pro acknowledged, coins pending]"
        val result =
          googleResult(
            """{"cmd":"billing","action":"addProduct","productId":"pro","type":"subs",""" +
              """"billingPeriod":"P1Y","priceMicros":4990000,"outcome":"user_canceled"}""",
          )
        assertEquals(
          listOf(
            """billing product {"id":"pro","type":"subs","micros":4990000,"period":"P1Y"}""",
            "billing purchase cancel",
            "billing",
          ),
          app.sent.takeLast(3),
        )
        assertEquals(
          """[{"productId":"pro","purchaseState":"purchased","acknowledged":true},""" +
            """{"productId":"coins","purchaseState":"pending","acknowledged":false}]""",
          result["purchases"].toString(),
        )
        assertEquals("user_canceled", result["purchaseOutcome"]?.jsonPrimitive?.content)
        assertContains(googleError("""{"cmd":"billing","outcome":"item_unavailable"}"""), "outcome")
        assertContains(googleError("""{"cmd":"billing","action":"cancel"}"""), "not cancel")
      }

      test("an update is described in parts") {
        withGoogle.start(fresh = true)
        val app = google.single()
        app.answers["review"] = "flow=done requested=1 launched=2 submitted=0"
        assertContains(googleError("""{"cmd":"playCore","updateAvailable":true}"""), "VersionCode")
        googleResult("""{"cmd":"playCore","updateAvailable":true,"availableVersionCode":7}""")
        assertTrue("update available 7" in app.sent)
        val result =
          googleResult(
            """{"cmd":"playCore","allowFlexible":false,"priority":5,"stalenessDays":3}""",
          )
        assertTrue("update available 7 immediate priority=5 staleness=3" in app.sent)
        assertEquals("2", result["reviewPromptCount"]?.jsonPrimitive?.content)
        googleResult("""{"cmd":"playCore","bytesDownloaded":3000000000}""")
        assertTrue("update status downloading 3000000000" in app.sent)
        googleResult("""{"cmd":"playCore","action":"clear"}""")
        assertEquals(
          listOf("update none", "update flow accept", "review flow done", "review", "update"),
          app.sent.takeLast(5),
        )
      }

      test("what the app sends is listed once recording, in full and as a HAR") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["network exchanges 0"] = """[{"id":3,"method":"GET","url":"u","status":200}]"""
        app.answers["network exchanges 3"] = "[]"
        fields("""{"cmd":"http","record":true}""")
        exchange(app, 4, 200)
        val har = tmp.root.resolve("out.har")
        val listed = fields("""{"cmd":"http","har":"$har"}""")
        val row = listed.getValue("exchanges").jsonArray.single().jsonObject
        assertEquals(
          listOf("1", "complete", "200", "h2", "7"),
          listOf("id", "state", "code", "protocol", "ms").map { row[it]?.jsonPrimitive?.content },
        )
        assertContains(output.toString(), """{"event":"http","id":1,"state":"complete"""")
        val whole = fields("""{"cmd":"http","exchange":1}""")
        assertEquals("{}", whole["responseBody"]?.jsonObject?.get("text")?.jsonPrimitive?.content)
        val entry =
          Json.parseToJsonElement(har.readText())
            .jsonObject["log"]!!
            .jsonObject["entries"]!!
            .jsonArray
            .single()
            .jsonObject
        assertEquals(
          """[{"name":"q","value":"x y"}]""",
          entry["request"]!!.jsonObject["queryString"].toString(),
        )
        exchange(app, 5, 0)
        val failed = fields("""{"cmd":"http"}""").getValue("exchanges").jsonArray.last().jsonObject
        assertEquals("refused", failed["error"]?.jsonPrimitive?.content)
        // A new run of the app numbers its exchanges from one, and the list goes on.
        fields("""{"cmd":"http","record":false}""")
        assertTrue("no exchange 9" in error("""{"cmd":"http","exchange":9}"""))
        assertTrue("redact" in error("""{"cmd":"http","redact":false}"""))
      }

      test("routes are apksim's rules, all at once, and again after a restart") {
        bridge.start(fresh = false)
        val app = apps.single().first
        fun rules(of: AgloseBridgeFakeApp) = of.sent.last { it.startsWith("network rule") }
        fields(
          """{"cmd":"http","routes":[{"match":{"method":"GET","url":"https://h.x/feed*"},
        "respond":{"status":503,"delayMs":20,"body":{"a":1}}}]}"""
            .replace("\n", ""),
        )
        val body = Base64.getEncoder().encodeToString("""{"a":1}""".toByteArray())
        val first = "GET https://h.x/feed* 503 20 application/json;charset=utf-8 $body -"
        assertEquals("network rule set 1 $first", rules(app))
        fields(
          """{"cmd":"http","addRoute":{"match":{"host":"h.x","path":"/me"},"respond":{"status":204}}}""",
        )
        // One path, with and without a query, over either scheme.
        val type = "204 0 application/octet-stream - -"
        val more =
          listOf("http", "https").flatMap {
            listOf("* *$it://h.x/me $type", "* $it://h.x/me?* $type")
          }
        assertEquals("network rule set 5 $first ${more.joinToString(" ")}", rules(app))
        val sent = app.sent.size
        assertTrue(
          "route 3: apksim fails a request by connectionReset, eof, timeout, not dnsError" in
            error("""{"cmd":"http","addRoute":{"match":{"url":"*"},"fail":"dnsError"}}"""),
        )
        assertEquals(sent, app.sent.size)
        fields("""{"cmd":"restart"}""")
        assertEquals(
          "network rule set 5 $first ${more.joinToString(" ")}",
          rules(apps.last().first),
        )
        fields("""{"cmd":"http","clearRoutes":true}""")
        assertEquals("network rule set 0", rules(apps.last().first).trim())
        fields(
          """{"cmd":"http","routes":[{"match":{"url":"*/a"},"fail":"timeout"},
        {"fail":{"kind":"connectionReset","delayMs":5}}]}"""
            .replace("\n", ""),
        )
        assertEquals(
          "network rule set 2 * */a fail 0 timeout - - * * fail 5 reset - -",
          rules(apps.last().first),
        )
      }

      test("a map's camera and markers") {
        withGoogle.start(fresh = true)
        val app = google.single()
        app.answers["map"] =
          "camera=51.50000,-0.12000 zoom=11.00 tilt=0 bearing=0 type=1 shapes=2 " +
            "markers=[Tower, Bridge@300,-20, m2@5,6 hidden] window=Tower, Bridge"
        val result = googleResult("""{"cmd":"maps","zoom":14}""")
        assertTrue("map camera 51.50000,-0.12000 14.0" in app.sent)
        assertEquals(
          """[{"title":"Tower, Bridge","x":300,"y":-20,"visible":true},""" +
            """{"title":"m2","x":5,"y":6,"visible":false}]""",
          result["markers"].toString(),
        )
        googleResult("""{"cmd":"maps","action":"tapMarker","title":"Tower, Bridge"}""")
        assertTrue("map marker Tower, Bridge" in app.sent)
        assertContains(googleError("""{"cmd":"maps","lat":1}"""), "together")
      }

      test("the smaller Play services") {
        withGoogle.start(fresh = true)
        val app = google.single()
        app.answers["scan"] = "scans=3 open=false next=none"
        app.answers["referrer"] = "utm_source=x"
        val scanned =
          googleResult(
            """{"cmd":"scanner","action":"scanBarcode","format":"CODE_128","value":"a b"}""",
          )
        assertTrue("scan code format=code128 a b" in app.sent)
        assertEquals("3", scanned["scanCount"]?.jsonPrimitive?.content)
        googleResult("""{"cmd":"scanner","action":"scanBarcode","value":"x"}""")
        assertTrue("scan code format=qr x" in app.sent)
        googleResult("""{"cmd":"auth","action":"sms","message":"Code 123456 {hash}"}""")
        assertTrue("sms +15550100 Code 123456 {hash}" in app.sent)
        googleResult("""{"cmd":"blockstore","action":"put","value":"a b"}""")
        assertTrue("blockstore put default a b" in app.sent)
        assertEquals(
          """{"referrer":"utm_source=x"}""",
          googleResult("""{"cmd":"referrer","referrer":"utm_source=x"}""").toString(),
        )
        googleResult(
          """{"cmd":"firebase","action":"fcmSend","data":{"k":"v"},""" +
            """"notification":{"title":"T","channelId":"c"}}""",
        )
        assertEquals(
          """fcm {"data":{"k":"v"},"notification":{"title":"T","channel_id":"c"}}""",
          app.sent.last(),
        )
        assertContains(googleError("""{"cmd":"auth","action":"appSignOut"}"""), "not appSignOut")
        assertContains(
          googleError("""{"cmd":"blockstore","action":"put","value":"a\nb"}"""),
          "one line",
        )
      }

      test("the Firebase Auth emulator is turned on and off, and tells its accounts") {
        withGoogle.start(fresh = true)
        val app = google.single()
        app.answers["firebase-auth"] =
          """{"on":false,"wiring":"wired","projectId":"p","users":[{"email":"a b"}],"at":"h:1"}"""
        assertEquals(
          """{"projectId":"p","authEmulator":false,"wiring":{"auth":{"status":"wired","target":"h:1"}}}""",
          googleResult("""{"cmd":"firebase","authEmulator":false}""").toString(),
        )
        assertEquals(listOf("firebase-auth off", "firebase-auth"), app.sent.takeLast(2))
        assertEquals(
          """{"recordsCount":"1","userInfo":[{"email":"a b"}]}""",
          googleResult("""{"cmd":"firebase","action":"authListUsers"}""").toString(),
        )
        assertContains(googleError("""{"cmd":"firebase","action":"clear"}"""), "not clear")
      }

      test("a server that refuses the simulated sign-in is told of in the log, with its reason") {
        withGoogle.start(fresh = true)
        val app = google.single()
        fun exchange(id: Int, status: Int, headers: String = "", more: String = "") {
          val body = Base64.getEncoder().encodeToString("no\n  kid".toByteArray())
          app.answers["network detail $id"] =
            """{"id":$id,"method":"POST","url":"https://a.example/q?key=1","reqHeaders":[$headers],""" +
              """"respBody":"$body"}"""
          app.watching!!("""{"id":$id,"method":"POST","status":$status$more}""")
        }
        fun said() =
          googleResult("""{"cmd":"logcat"}""")["entries"]!!
            .jsonArray
            .map { it.jsonObject["message"]!!.jsonPrimitive.content }
            .filter { "a.example" in it }
        val asks = """["authorization","REDACTED"]"""
        app.answers["google"] = "accounts=[a@b] choose=first signed-in=none"
        app.answers["firebase-auth"] = """{"on":true,"wiring":"wired","users":[]}"""
        exchange(1, 401, asks)
        app.answers["google"] = "accounts=[a@b] choose=first signed-in=a@b"
        exchange(2, 200, asks)
        exchange(3, 401)
        exchange(4, 401, asks, ""","rule":1""")
        assertEquals(emptyList(), said())
        exchange(5, 401, asks)
        assertContains(said().single(), "POST https://a.example/q answered 401 while the app is")
        assertContains(said().single(), "here. It said: no kid")
        app.answers["google"] = "accounts=[] choose=first signed-in=none"
        // Signed out, and on the real Firebase: the emulator still has the account.
        val users = """"users":[{"email":"a@b"}]"""
        app.answers["firebase-auth"] = """{"wiring":"wired",$users,"signedIn":null}"""
        exchange(6, 403, asks)
        app.answers["firebase-auth"] = """{"wiring":"off",$users}"""
        exchange(7, 403, asks)
        assertEquals(1, said().size)
        app.answers["firebase-auth"] = """{"wiring":"wired",$users,"signedIn":"u1"}"""
        exchange(8, 403, asks)
        assertEquals(2, said().size)
        assertContains(said().last(), "answered 403")
        assertContains(googleResult("""{"cmd":"errors"}""").toString(), "SimulatorSignIn")
        googleResult("""{"cmd":"restart"}""")
        assertNotNull(google.last().watching)
      }

      test("the on-device model is the simulator's, through the plugin") {
        withGoogle.start(fresh = true)
        val app = google.single()
        app.onCommand = { """{"status":"available"}""".takeIf { _ -> it.startsWith("genai ") } }
        assertEquals(
          """{"status":"available"}""",
          googleResult("""{"cmd":"genai","status":"available","rules":[]}""").toString(),
        )
        val sent = String(Base64.getDecoder().decode(app.sent.last().removePrefix("genai ")))
        assertEquals("""{"status":"available","rules":[]}""", sent)
        assertTrue("`voice` in `genai`" in googleError("""{"cmd":"genai","voice":"x"}"""))
        // Its events come as lines of apksim's own log, where an app can print too.
        assertTrue(withGoogle.heard("""[genai] {"event":"genai","op":"request","promptId":1}"""))
        assertFalse(withGoogle.heard("""[genai] {"event":"exit"}"""))
        assertFalse(withGoogle.heard("[genai] hello"))
        assertTrue("Play services" in error("""{"cmd":"genai","status":"available"}"""))
      }

      test("what a server knows apksim to set up, the bridge takes") {
        for ((command, arguments) in AppSimulatorAglose.SETS) {
          assertNull(AgloseBridge.missing(command, arguments), command)
        }
      }

      test("the device's Google accounts") {
        withGoogle.start(fresh = true)
        val app = google.single()
        assertTrue("google accounts simulator@example.com" in app.sent)
        assertTrue("google choose first" in app.sent)
        app.answers["google"] = "accounts=[a@x.com, b@x.com] choose=first signed-in=b@x.com"
        app.answers["sms"] = "retriever=true consent=false hash=h"
        val state = googleResult("""{"cmd":"auth"}""")
        assertEquals(
          """{"signedIn":true,"email":"a@x.com","accounts":[{"email":"a@x.com"},""" +
            """{"email":"b@x.com"}],"appSignedIn":true,"appAccount":"b@x.com","picker":"auto",""" +
            """"smsRetrieverActive":true""",
          state.toString().substringBefore(""","status""""),
        )
        fun sets(request: String, line: String) {
          app.sent.clear()
          googleResult(request)
          assertTrue(line in app.sent, app.sent.toString())
        }
        sets(
          """{"cmd":"auth","action":"signIn","email":"c@x.com"}""",
          "google accounts c@x.com a@x.com b@x.com",
        )
        sets(
          """{"cmd":"auth","action":"addAccount","email":"c@x.com"}""",
          "google accounts a@x.com b@x.com c@x.com",
        )
        sets(
          """{"cmd":"auth","action":"removeAccount","email":"a@x.com"}""",
          "google accounts b@x.com",
        )
        sets(
          """{"cmd":"auth","action":"selectAccount","email":"b@x.com"}""",
          "google accounts b@x.com a@x.com",
        )
        sets("""{"cmd":"auth","action":"signOut"}""", "google accounts none")
        sets("""{"cmd":"auth","picker":"cancel"}""", "google choose cancel")
        assertContains(
          googleError("""{"cmd":"auth","action":"selectAccount","email":"z@x.com"}"""),
          "no account z@x.com",
        )
      }

      test("passkeys and the restore key") {
        withGoogle.start(fresh = true)
        val app = google.single()
        app.answers["google passkeys"] =
          "passkeys=[ada@x.com@example.com id=a-1 user-id=dQ, Ada L@site.org id=b_2 user-id=dg]"
        app.answers["google passkeys add example.com ada dQ"] =
          "ok ada@example.com id=c3 user-id=dQ public-key=MFkw"
        val added =
          googleResult(
            """{"cmd":"passkeys","add":{"rpId":"example.com","userName":"ada","userId":"dQ"}}""",
          )
        assertEquals(
          """{"passkeys":[{"credentialId":"a-1","rpId":"example.com","userId":"dQ","userName":"ada@x.com"},""" +
            """{"credentialId":"b_2","rpId":"site.org","userId":"dg","userName":"Ada L"}],""" +
            """"added":{"credentialId":"c3","rpId":"example.com","userId":"dQ","userName":"ada","publicKey":"MFkw"}""",
          added.toString().substringBefore(""","status""""),
        )
        assertContains(
          googleError("""{"cmd":"passkeys","add":{"rpId":"example.com","otherDevice":true}}"""),
          "no otherDevice",
        )
        app.answers["google restore-key"] = "restore-key=k-1 rp-id=example.com user-id=dQ blob=5"
        assertEquals(
          """{"credentialId":"k-1","rpId":"example.com","userId":"dQ","largeBlobBytes":5""",
          googleResult("""{"cmd":"restoreCredential","action":"clear"}""")
            .toString()
            .substringBefore(""","status""""),
        )
        assertTrue("google restore-key clear" in app.sent)
        app.answers["google restore-key"] = "restore-key=none"
        assertEquals(
          """{"status":"restore-key=none"}""",
          googleResult("""{"cmd":"restoreCredential"}""").toString(),
        )
      }

      test("ads fail as told") {
        withGoogle.start(fresh = true)
        val app = google.single()
        app.answers["ads"] = "initialized=true load=ok show=ask loaded={banner=1}"
        googleResult("""{"cmd":"ads","adOutcome":"error"}""")
        assertTrue("ads load no-fill" in app.sent)
        googleResult("""{"cmd":"ads","adOutcome":"error","errorCode":2}""")
        assertTrue("ads load network" in app.sent)
        assertContains(googleError("""{"cmd":"ads","errorCode":2}"""), "goes with")
        assertContains(
          googleError("""{"cmd":"ads","adOutcome":"error","errorCode":9}"""),
          "no fill",
        )
        app.answers["ads"] = "initialized=true load=no-fill show=ask loaded={}"
        assertEquals(
          """{"initialized":true,"adOutcome":"error","errorCode":3""",
          googleResult("""{"cmd":"ads"}""").toString().substringBefore(""","status""""),
        )
      }

      test("a text message is for Play services") {
        withGoogle.start(fresh = true)
        val app = google.single()
        app.answers["sms"] = "retriever=false consent=false hash=h"
        app.answers["sms +15550100 code {hash}"] = "retrieved"
        assertEquals(
          "retrieved",
          googleResult("{\"cmd\":\"sms\",\"body\":\"code {hash}\"}")["playServices"]
            ?.jsonPrimitive
            ?.content,
        )
        app.failures["sms 123 hi"] = "the app is not waiting for a message"
        assertContains(
          googleError("{\"cmd\":\"sms\",\"from\":\"123\",\"body\":\"hi\"}"),
          "passed this one to nobody (apksim: the app is not waiting for a message)",
        )
      }

      test("Google Pay pays with the simulator's card until told otherwise") {
        withGoogle.start(fresh = true)
        val app = google.single()
        assertTrue("pay sheet ok" in app.sent)
        assertTrue("pay card VISA 4242" in app.sent)
        app.answers["pay"] =
          "ready=on sheet=error 10 card=MASTERCARD 4242 token=a b paid=2 passes=cancel 8 " +
            "saved=[genericObjects 1.a, offerObjects 1.b]"
        val state =
          googleResult(
            """{"cmd":"pay","readyToPay":true,"outcome":"developer_error","cardLast4":"4242",""" +
              """"paymentToken":"a b","savePassesOutcome":"canceled"}""",
          )
        assertEquals(
          listOf("pay ready on", "pay sheet error 10", "pay passes cancel", "pay") +
            listOf("pay card MASTERCARD 4242", "pay token a b", "pay"),
          app.sent.takeLast(7),
        )
        assertEquals(
          """{"readyToPay":true,"payApiAvailable":true,"outcome":"developer_error",""" +
            """"cardNetwork":"MASTERCARD","cardLast4":"4242","paymentToken":"a b",""" +
            """"savePassesOutcome":"canceled","payments":2,"savedPassesCount":2""",
          state.toString().substringBefore(",\"status\""),
        )
        googleResult("""{"cmd":"pay","action":"clear"}""")
        assertTrue("pay token default" in app.sent)
        assertContains(googleError("""{"cmd":"pay","outcome":"maybe"}"""), "not maybe")
      }

      test("a Cast session, its receiver and what plays") {
        withGoogle.start(fresh = true)
        val app = google.single()
        app.answers["cast"] = "receivers=[Living Room TV, Kitchen] session=none messages=[]"
        assertEquals(
          """{"castStateName":"NOT_CONNECTED","connected":false,"suspended":false,"devices":[""" +
            """{"friendlyName":"Living Room TV"},{"friendlyName":"Kitchen"}],"activeDevice":null,""" +
            """"playerStateName":"IDLE""",
          googleResult("""{"cmd":"cast"}""").toString().substringBefore("\",\"status\""),
        )
        app.answers["cast"] =
          "receivers=[Living Room TV, Kitchen] session=connected on=\"Kitchen\" app=CC1AD845 volume=25 muted " +
            "media=paused 1.5/60.0 item=1/2 \"One: a film\" https://media.example/1.mp4 load=fail messages=[ns {\"a\":[1]}]"
        val state =
          googleResult(
            """{"cmd":"cast","action":"connect","device":"Kitchen","volume":0.25,"mute":true,""" +
              """"positionMs":1500}""",
          )
        assertEquals(
          listOf("cast connect Kitchen", "cast volume 25", "cast mute on", "cast seek 1.5", "cast"),
          app.sent.takeLast(5),
        )
        assertContains(
          state.toString(),
          """"castStateName":"CONNECTED","connected":true,"suspended":false""",
        )
        assertContains(
          state.toString(),
          """"activeDevice":{"friendlyName":"Kitchen"},"volume":0.25,"mute":true,""" +
            """"playerStateName":"PAUSED","streamPositionMs":1500,"streamDurationMs":60000,""" +
            """"mediaTitle":"One: a film","contentId":"https://media.example/1.mp4"""",
        )
        googleResult("""{"cmd":"cast","action":"clear"}""")
        assertEquals(
          listOf("cast disconnect", "cast remove Living Room TV", "cast remove Kitchen") +
            listOf("cast add Living Room TV", "cast launch ok", "cast load ok", "cast"),
          app.sent.takeLast(7),
        )
        assertContains(googleError("""{"cmd":"cast","action":"volume"}"""), "`volume` is required")
        assertContains(googleError("""{"cmd":"cast","action":"receiver"}"""), "no receiver")
      }

      test("the phones around, their connections and what they send") {
        withGoogle.start(fresh = true)
        val app = google.single()
        assertTrue("nearby answer ask" in app.sent)
        app.answers["nearby"] =
          "advertising=app.svc as=\"My phone\" discovering=none phones=[] answer=ask sent=[]"
        googleResult(
          """{"cmd":"nearby","action":"discoverEndpoint","endpointId":"E1","endpointName":"An Ann"}""",
        )
        assertEquals(listOf("nearby", "nearby add id=E1 An Ann", "nearby"), app.sent.takeLast(3))
        app.answers["nearby"] =
          "advertising=app.svc as=\"My phone\" discovering=none phones=[E1 \"An Ann\" found, E2 \"Bo] answer=B\" to accept, " +
            "E3 \"Cy\" connected] answer=ask sent=[Cy bytes \"E4 \"x\" near] answer=\"]"
        val state =
          googleResult(
            """{"cmd":"nearby","action":"incomingConnection","endpointId":"E1","autoAccept":true}""",
          )
        assertEquals(
          listOf("nearby", "nearby connect E1", "nearby accept E1", "nearby"),
          app.sent.takeLast(4),
        )
        assertEquals(
          """{"advertising":true,"advertisingServiceId":"app.svc","advertisingEndpointName":"My phone",""" +
            """"discovering":false,"discoveryServiceId":"","discoveredEndpoints":[""" +
            """{"endpointId":"E1","endpointName":"An Ann"}],"pendingConnections":[""" +
            """{"endpointId":"E2","endpointName":"Bo] answer=B","localAccepted":true}],"connectedEndpoints":[""" +
            """{"endpointId":"E3","endpointName":"Cy"}]""",
          state.toString().substringBefore(",\"status\""),
        )
        googleResult(
          """{"cmd":"nearby","action":"receivePayload","endpointId":"E3","text":"a b"}""",
        )
        assertTrue("nearby send-bytes E3 YSBi" in app.sent)
        assertContains(googleError("""{"cmd":"nearby","action":"accept"}"""), "`endpointId`")
        googleResult("""{"cmd":"nearby","action":"clear"}""")
        assertEquals(
          listOf("nearby remove E3", "nearby transfer ok", "nearby fail ok", "nearby answer ask"),
          app.sent.takeLast(5).dropLast(1),
        )
      }

      test("the devices in Google's home and its Thread networks") {
        withGoogle.start(fresh = true)
        val app = google.single()
        assertTrue("matter screen ok" in app.sent && "thread screen ok" in app.sent)
        app.answers["matter"] = "screen=ok next=none devices=[] shared=[] services=[]"
        app.answers["thread"] = "screen=ok preferred=none credentials=[]"
        googleResult(
          """{"cmd":"gmsHome","action":"addDevice","deviceId":"d1","deviceName":"My plug","vendorId":65522,""" +
            """"roomName":"Living room"}""",
        )
        assertTrue("matter add vendor=65522 product=32768 room=Living_room My plug" in app.sent)
        app.answers["matter"] =
          "screen=cancel next=none devices=[\"My plug\" vendor=0xFFF2 product=0x8000 type=0x0100 room=\"Living room\", " +
            "\"Lamp, 2\" vendor=0xFFF1 product=0x8001 type=0x0100 token=\"t\"] shared=[Lamp, Plug] services=[]"
        app.answers["thread"] =
          "screen=cancel preferred=01 credentials=[01 \"Net, 1\" own 0102, 02 \"B\" 0304]"
        val state = googleResult("""{"cmd":"gmsHome","commissionOutcome":"canceled"}""")
        assertTrue("matter screen cancel" in app.sent && "thread screen cancel" in app.sent)
        assertEquals(
          """{"commissionOutcome":"canceled","devices":[{"deviceId":"d1","deviceName":"My plug","vendorId":65522,""" +
            """"productId":32768,"roomName":"Living room","token":""},{"deviceId":"Lamp, 2","deviceName":"Lamp, 2",""" +
            """"vendorId":65521,"productId":32769,"roomName":"","token":"t"}],"deviceCount":2,"shareCount":2,""" +
            """"threadCredentials":[{"borderAgentId":"01","datasetHex":"0102","networkName":"Net, 1","preferred":true},""" +
            """{"borderAgentId":"02","datasetHex":"0304","networkName":"B","preferred":false}],""" +
            """"hasPreferredThreadCredentials":true,"preferredThreadDatasetHex":"0102"""",
          state.toString().substringBefore(",\"status\""),
        )
        googleResult(
          """{"cmd":"gmsHome","action":"addDevice","deviceId":"d1","deviceName":"New plug"}""",
        )
        assertTrue("matter remove My plug" in app.sent && "matter remove Lamp, 2" !in app.sent)
        googleResult("""{"cmd":"gmsHome","action":"removeDevice","deviceId":"d1"}""")
        assertTrue("matter remove New plug" in app.sent)
        googleResult(
          """{"cmd":"gmsHome","action":"setThreadCredentials","datasetHex":"0A0B","borderAgentId":"0C"}""",
        )
        assertTrue("thread add id=0c own 0A0B" in app.sent && "thread prefer 0c" in app.sent)
        googleResult("""{"cmd":"gmsHome","action":"clearThreadCredentials"}""")
        assertEquals(
          listOf("thread", "thread clear", "thread screen cancel"),
          app.sent.takeLast(5).dropLast(2),
        )
        assertContains(
          googleError("""{"cmd":"gmsHome","action":"setThreadCredentials"}"""),
          "`datasetHex` is required",
        )
        assertContains(
          googleError("""{"cmd":"gmsHome","commissionOutcome":"no"}"""),
          "is ok, canceled",
        )
      }

      test("Play services' location, activity and geofences") {
        withGoogle.start(fresh = true)
        val app = google.single()
        app.answers["gms-location"] =
          "location=51.5,-0.12 updates=2 activity=walking confidence=60 from=command activity-updates=1 transitions=0 " +
            "geofences=[the park, north @51.5,-0.12 r=200.0 inside, b @1.0E-5,2.0 r=50.0 unknown]"
        app.shellAnswers["settings get secure location_mode"] = "3"
        val state =
          googleResult(
            "{\"cmd\":\"gmsLocation\",\"activity\":\"WALKING\",\"confidence\":60,\"geofence\":\"the park, north\"}",
          )
        assertTrue("gms-location activity walking 60" in app.sent)
        assertTrue("gms-location geofence the park, north enter" in app.sent)
        assertEquals(
          "{\"available\":true,\"settingsEnabled\":true,\"lastLocation\":{\"lat\":51.5,\"lng\":-0.12}," +
            "\"activity\":\"WALKING\",\"activityConfidence\":60,\"listeners\":2,\"geofences\":[" +
            "{\"id\":\"the park, north\",\"lat\":51.5,\"lng\":-0.12,\"radiusMeters\":200.0,\"inside\":true}," +
            "{\"id\":\"b\",\"lat\":1.0E-5,\"lng\":2.0,\"radiusMeters\":50.0,\"inside\":false}]," +
            "\"geofenceTriggered\":true",
          state.toString().substringBefore(",\"status\""),
        )
        googleResult("{\"cmd\":\"gmsLocation\",\"settingsEnabled\":false}")
        assertEquals("location none", app.sent.last { it.startsWith("location ") })
        assertTrue(listOf("settings", "put", "secure", "location_mode", "0") in app.shells)
        app.answers["gms-location"] =
          "location=none updates=0 activity=still confidence=100 geofences=[]"
        googleResult("{\"cmd\":\"gmsLocation\",\"settingsEnabled\":true}")
        assertEquals("location 51.5 -0.12", app.sent.last { it.startsWith("location ") })
        // A place given while the location is away waits for it too.
        googleResult("""{"cmd":"gmsLocation","available":false,"lat":1,"lng":2}""")
        googleResult("""{"cmd":"gmsLocation","settingsEnabled":true}""")
        assertEquals("location none", app.sent.last { it.startsWith("location ") })
        googleResult("""{"cmd":"gmsLocation","available":true}""")
        assertEquals("location 1.0 2.0", app.sent.last { it.startsWith("location ") })
        // One that came by `location` meanwhile stays.
        googleResult("""{"cmd":"gmsLocation","available":false}""")
        app.answers["gms-location"] =
          "location=3.0,4.0 updates=0 activity=still confidence=100 geofences=[]"
        googleResult("""{"cmd":"gmsLocation","action":"clear"}""")
        assertEquals("location none", app.sent.last { it.startsWith("location ") })
        assertContains(googleError("{\"cmd\":\"gmsLocation\",\"confidence\":5}"), "`activity`'s")
      }

      test("the app's files are those of apksim's folders on this machine") {
        bridge.start(fresh = false)
        val app = apps.single().first
        val data = tmp.root.resolve("a slot").apply { mkdirs() }
        data.resolve(".lock").writeText("")
        app.answers["stats"] = "frames=1 pid=2 data=$data clockAheadMs=0 lastDown=none"
        val pkg = app.info().packageName
        fields("""{"cmd":"files","op":"write","path":"files/a.txt","text":"hi"}""")
        fields("""{"cmd":"files","op":"write","path":"/sdcard/Download/b","base64":"/w=="}""")
        assertEquals("hi", data.resolve("files/a.txt").readText())
        assertEquals(1, tmp.root.resolve("a slot.device/sdcard/Download/b").length())
        val read = fields("""{"cmd":"files","op":"read","path":"/data/data/$pkg/files/a.txt"}""")
        assertEquals("hi", read["text"]?.jsonPrimitive?.content)
        assertEquals(
          "/w==",
          fields("""{"cmd":"files","op":"read","path":"/storage/emulated/0/Download/b"}""")[
              "base64"]
            ?.jsonPrimitive
            ?.content,
        )
        val names =
          fields("""{"cmd":"files","op":"list","recursive":true}""")
            .getValue("entries")
            .jsonArray
            .map {
              it.jsonObject.getValue("name").jsonPrimitive.content
            }
        assertEquals(listOf("files", "files/a.txt"), names)
        val out = tmp.root.resolve("out").apply { mkdirs() }
        fields("""{"cmd":"files","op":"pull","path":"files","to":"$out"}""")
        assertEquals("hi", out.resolve("files/a.txt").readText())
        fields("""{"cmd":"files","op":"push","path":"files","from":"$out/files/a.txt"}""")
        val self = data.resolve("files/a.txt")
        assertTrue(
          "itself" in error("""{"cmd":"files","op":"pull","path":"files/a.txt","to":"$self"}"""),
        )
        assertEquals("hi", self.readText())
        out.resolve("tree/empty").mkdirs()
        fields("""{"cmd":"files","op":"push","path":"files/tree","from":"$out/tree"}""")
        assertTrue(data.resolve("files/tree/empty").isDirectory)
        assertTrue(
          "climbs out" in error("""{"cmd":"files","op":"read","path":"../out/files/a.txt"}"""),
        )
        assertTrue("outside" in error("""{"cmd":"files","op":"list","path":"/etc"}"""))
        assertTrue("recursively" in error("""{"cmd":"files","op":"delete","path":"files"}"""))
        assertTrue(
          "whole" in error("""{"cmd":"files","op":"delete","path":".","recursive":true}"""),
        )
        fields("""{"cmd":"files","op":"delete","path":"files","recursive":true}""")
        assertEquals(listOf(".lock"), data.list()?.toList())
        fields("""{"cmd":"clearData"}""")
        assertEquals(2, apps.size)
      }

      test("snapshots are saved by name, listed, deleted, and are the first start's alone") {
        bridge.start(fresh = true, from = "/saved")
        assertEquals(listOf("--data-from", "/saved"), started.last())
        fields("""{"cmd":"restart"}""")
        assertEquals(emptyList(), started.last())

        val root = Files.createTempDirectory("snap shots").toFile()
        val app = AgloseBridgeFakeApp(pid = 9)
        val snapshots = AgloseSnapshots({ root }) { app }
        fun send(line: String) = snapshots.handle(Json.parseToJsonElement(line).jsonObject)
        app.onCommand = { line ->
          if (line.startsWith("data save ")) {
            val dir = File(line.removePrefix("data save ").replace("%20", " "))
            dir.mkdirs()
            dir.resolve("apksim-data.json").writeText("{}")
            """{"package":"com.example","versionCode":7,"permissions":[],"path":"$dir","files":3}"""
          } else null
        }
        val pkg = app.info().packageName
        val saved = send("""{"save":"on"}""")
        val dir = root.resolve(pkg).resolve("on")
        assertEquals(dir.path, saved.string("path"))
        assertEquals("aglose", saved.string("backend"))
        assertEquals(3, saved.int("files"))
        assertTrue(dir.resolve("snapshot.json").isFile)
        assertContains(assertFails { send("""{"save":"on"}""") }.message!!, "overwrite")
        assertContains(assertFails { send("""{"save":"../on"}""") }.message!!, "a snapshot name")
        send("""{"save":"on","overwrite":true}""")
        root.resolve("$pkg/theirs").mkdirs()
        val listed = send("{}").getValue("snapshots").jsonArray.map { it.jsonObject }
        assertEquals(listOf("on", "theirs"), listed.map { it.string("name") })
        assertEquals(listOf("aglose", "robolectric"), listed.map { it.string("backend") })
        send("""{"delete":"on"}""")
        assertContains(assertFails { send("""{"delete":"on"}""") }.message!!, "no snapshot")
        assertEquals(listOf("theirs"), root.resolve(pkg).list()?.toList())
        root.deleteRecursively()
      }

      test("a backup names its files as the rules do, and restores on a new phone") {
        bridge.start(fresh = true)
        val app = apps.last().first
        app.onCommand = { line ->
          Regex("data backup (\\S+) (cloud|d2d)").matchEntire(line)?.let {
            if (it.groupValues[2] == "d2d") {
              throw AgloseCommandFailed("apksim: error: data: nothing is backed up: no reason")
            }
            val dir = File(it.groupValues[1])
            for (file in
              listOf(
                "apksim-data.json",
                "data/shared_prefs/user.xml",
                "data/app_x/y",
                "device/sdcard/Android/data/app/files/a/b.txt",
                "device/user_de/files/alarm.txt",
              )) {
              dir.resolve(file).apply { parentFile.mkdirs() }.writeText("ab")
            }
            """{"rules":"dataExtractionRules","notTaken":4}"""
          }
        }
        val to = tmp.newFolder()
        val set = fields("""{"cmd":"backup","to":"$to"}""")
        assertEquals(4, set.int("files"))
        assertEquals(4, set.int("excludedFiles"))
        assertEquals(
          """["root:app_x/y","sharedpref:user.xml","external:a/b.txt","device_file:alarm.txt"]""",
          set.getValue("included").toString(),
        )
        val none = fields("""{"cmd":"backup","to":"$to/none","transport":"d2d"}""")
        assertEquals("no reason", none.string("disabled"))
        assertContains(error("""{"cmd":"backup","to":"$to"}"""), "not an empty directory")
        val taken = tmp.newFile().apply { writeText("mine") }
        assertContains(error("""{"cmd":"backup","to":"$taken"}"""), "not an empty directory")
        assertEquals("mine", taken.readText())
        assertContains(error("""{"cmd":"restore","from":"${tmp.root}"}"""), "not one")
        assertEquals("restore", fields("""{"cmd":"restore","from":"$to"}""").string("reason"))
        assertEquals(listOf("--data-from", "$to"), started.last())
        apps.last().first.onCommand = app.onCommand
        val now = fields("""{"cmd":"restore"}""")
        assertEquals(4, now.getValue("backup").jsonObject.int("files"))
        assertEquals("--data-from", started.last().first())
        assertTrue(!File(started.last().last()).exists())
        // Nothing to back up: the new phone starts with nothing.
        apps.last().first.onCommand = app.onCommand
        fields("""{"cmd":"restore","transport":"d2d"}""")
        assertEquals(emptyList(), started.last())
      }

      test("a cutout is set by our name, read back, and kept over a restart") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["cutout"] = "hole [Rect(30, 30 - 98, 97)] safe=Rect(0, 97 - 0, 0)"
        val cutout =
          fields("""{"cmd":"display","cutout":"punch-hole"}""").getValue("cutout").jsonObject
        assertContains(app.sent, "cutout hole")
        assertEquals(
          """{"name":"punch-hole","boundingRects":[{"left":30,"top":30,"right":98,"bottom":97}],""" +
            """"safeInsets":{"left":0,"top":97,"right":0,"bottom":0}}""",
          cutout.toString(),
        )
        fields("""{"cmd":"restart"}""")
        assertEquals(listOf("--cutout", "hole"), started.last())
        assertContains(error("""{"cmd":"display","cutout":"big"}"""), "not big")
      }

      test("the keyboard, the lock screen and the navigation bar are apksim's") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["keyboard"] = "software keyboard on, showing (642 px)"
        assertEquals(
          """{"shown":true,"heightPx":642,"software":true}""",
          fields("""{"cmd":"keyboard","op":"show"}""").toString(),
        )
        assertContains(app.sent, "keyboard soft on")
        assertContains(app.sent, "keyboard show")
        app.answers["keyboard"] = "software keyboard off, hidden"
        assertEquals(
          """{"shown":false,"heightPx":0,"software":false}""",
          fields("""{"cmd":"keyboard"}""").toString(),
        )
        app.answers["info"] = "width=1 activity=app.Main behind=lock kind=phone name=phone"
        val locked = fields("""{"cmd":"lockScreen","op":"lock"}""")
        assertContains(app.sent, "lock")
        assertEquals("true", locked["locked"]?.jsonPrimitive?.content)
        app.answers["bars"] = "status on (shown), nav off"
        assertEquals(
          """{"mode":"none","visible":false}""",
          fields("""{"cmd":"navigationBar","mode":"none"}""").toString(),
        )
        assertContains(app.sent, "bars nav off")
      }

      test("toasts are kept from the event feed, each once") {
        bridge.start(fresh = false)
        val app = apps.single().first
        assertContains(app.sent, "events on")
        app.answers["events 0"] =
          """{"next":3,"missed":0,"events":[{"seq":1,"timeMs":5,"kind":"activity","detail":"a"},""" +
            """{"seq":3,"timeMs":7,"kind":"toast","detail":"Saved"}]}"""
        val one = """{"toasts":[{"text":"Saved","time":7}]}"""
        assertEquals(one, fields("""{"cmd":"toasts"}""").toString())
        app.answers["events 3"] = """{"next":3,"missed":0,"events":[]}"""
        assertEquals(one, fields("""{"cmd":"toasts","clear":true}""").toString())
        assertContains(app.sent, "events 3")
        assertEquals("""{"toasts":[]}""", fields("""{"cmd":"toasts"}""").toString())
      }

      test("a rotation in degrees is reached by quarter turns") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.sent.clear()
        fields("""{"cmd":"rotate","value":270}""")
        assertEquals(List(3) { "rotate right" }, app.sent.filter { it.startsWith("rotate") })
        app.sent.clear()
        fields("""{"cmd":"rotate","value":0}""")
        assertEquals(emptyList(), app.sent.filter { it.startsWith("rotate") })
        fields("""{"cmd":"rotate","value":"landscape"}""")
        assertContains(app.sent, "rotate landscape")
      }

      test("an app behind the home screen has no activity in front") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["info"] = "width=1 activity=app.Main behind=none kind=phone name=phone"
        assertEquals("app.Main", fields("""{"cmd":"info"}""")["activity"]?.jsonPrimitive?.content)
        app.answers["info"] = "width=1 activity=app.Main behind=home kind=phone name=phone"
        assertNull(fields("""{"cmd":"info"}""")["activity"])
      }

      test("the permission policy holds for the next start too, and a reset grants again") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.answers["permission"] = "waiting: none; granted: none"
        fields("""{"cmd":"permissions","reset":true,"policy":"deny"}""")
        assertEquals(
          listOf("permission reset", "permission policy deny"),
          app.sent.filter { it.startsWith("permission ") },
        )
        fields("""{"cmd":"restart"}""")
        assertEquals(listOf("--permissions", "deny"), started.last())
        apps.last().first.answers["permission"] = "waiting: none; granted: none"
        fields("""{"cmd":"permissions","reset":true}""")
        fields("""{"cmd":"restart"}""")
        assertEquals(listOf("--permissions", "grant"), started.last())
        assertContains(error("""{"cmd":"permissions","policy":"maybe"}"""), "not maybe")
      }

      test("a stopped clock and the animation scale are given to the app's next start") {
        bridge.start(fresh = false)
        assertEquals(emptyList(), started.last())
        val app = apps.single().first
        app.answers["clock 2026-06-01T09:30:00Z frozen"] = "2026-06-01T09:30:00Z (frozen)"
        app.answers["clock 2026-06-01T09:30:00.020Z frozen"] = "2026-06-01T09:30:00.020Z (frozen)"
        val set =
          fields(
            """{"cmd":"clock","time":"2026-06-01T09:30:00Z","timeZone":"UTC","frozen":true,"advanceMs":20}""",
          )
        assertEquals("2026-06-01T09:30:00.020Z", set["time"]?.jsonPrimitive?.content)
        assertContains(app.sent, "timezone UTC")
        fields(
          """{"cmd":"settings","op":"put","namespace":"global","key":"animator_duration_scale","value":"0"}""",
        )
        fields("""{"cmd":"startActivity","component":"app/.Other","forceStop":true}""")
        val options = listOf("--timezone", "UTC", "--clock", "2026-06-01T09:30:00.020Z,frozen")
        assertEquals(options + listOf("--anim-scale", "0", "--no-activity"), started.last())
        assertEquals(false, apps.last().second)
        assertEquals("start", apps.last().first.shells.last()[1])
        fields("""{"cmd":"restart"}""")
        assertEquals(options + listOf("--anim-scale", "0"), started.last())
        fields("""{"cmd":"clock","reset":true}""")
        fields("""{"cmd":"restart"}""")
        assertEquals(listOf("--timezone", "UTC", "--anim-scale", "0"), started.last())
        // A build that runs on whatever it is told.
        assertContains(
          error("""{"cmd":"clock","time":"2026-06-01T09:30:00Z","frozen":true}"""),
          "cannot stop",
        )
        assertContains(error("""{"cmd":"clock","time":"noon"}"""), "ISO-8601")
      }

      test("a query reaches apksim whole, and its answer has the simulator's shape") {
        bridge.start(fresh = false)
        val app = apps.single().first
        fun base64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())
        app.answers["plugin app-data db"] =
          """{"databases":[{"name":"a.db","open":true,"tables":[{"name":"item"},{"name":"room_master_table"}]}]}"""
        val table = fields("""{"cmd":"db"}""").getValue("databases").jsonArray[0].jsonObject
        assertEquals(
          listOf("false", "true"),
          table.getValue("tables").jsonArray.map {
            it.jsonObject.getValue("internal").jsonPrimitive.content
          },
        )
        val query = base64("SELECT  'a  b'\nFROM item WHERE id > ?")
        app.answers["plugin app-data db a.db limit=9 args=${base64("[0]")} sql=$query"] =
          """{"name":"a.db","live":true,"columns":["id"],"rows":[[1],[2]]}"""
        val rows =
          fields(
            """{"cmd":"db","sql":"SELECT  'a  b'\nFROM item WHERE id > ?","args":[0],"limit":9}""",
          )
        assertEquals("2", rows["count"]?.jsonPrimitive?.content)
        // It waits for a transaction of the app's.
        app.answers["plugin app-data db my%20app.db write sql=${base64("DELETE FROM item")}"] =
          """{"later":7}"""
        var asked = 0
        app.onCommand = { line ->
          if (line != "plugin app-data later 7") null
          else if (++asked < 3) """{"later":7}"""
          else """{"name":"my app.db","live":false,"changes":1}"""
        }
        val done =
          fields("""{"cmd":"db","name":"my app.db","sql":"DELETE FROM item","write":true}""")
        assertEquals("1", done["changes"]?.jsonPrimitive?.content)
      }

      test("preferences are read and set by type, and a DataStore is only read") {
        bridge.start(fresh = false)
        val app = apps.single().first
        val data = tmp.root.resolve("slot").apply { resolve("files/datastore").mkdirs() }
        data.resolve("files/datastore/user.preferences_pb").writeText("")
        data.resolve("files/datastore/state.pb").writeText("")
        app.answers["stats"] = "frames=1 pid=2 data=$data clockAheadMs=0 lastDown=none"
        app.answers["plugin app-data prefs"] =
          """{"s":{"t":{"type":"set","value":["a"]},"a b":{"type":"int","value":3}}}"""
        app.answers["plugin app-data datastore user"] = """{"on":{"type":"boolean","value":true}}"""
        app.answers["plugin app-data datastore"] =
          """{"user":{"on":{"type":"boolean","value":true}}}"""
        assertEquals(
          """{"sharedPreferences":["s"],"dataStores":["user"],"protoDataStores":["state.pb"]}""",
          fields("""{"cmd":"prefs"}""").toString(),
        )
        assertEquals(
          """{"name":"s","key":"t","exists":true,"type":"stringSet","value":["a"]}""",
          fields("""{"cmd":"prefs","op":"get","name":"s","key":"t"}""").toString(),
        )
        fun set(more: String): String {
          fields("""{"cmd":"prefs","op":"set","name":"s","key":"a b",$more}""")
          return app.sent
            .last { it.startsWith("plugin app-data prefs set") }
            .removePrefix("plugin app-data prefs set s a%20b ")
        }
        assertEquals("int 4", set(""""value":4"""))
        assertEquals("long 5000000000", set(""""value":5000000000"""))
        assertEquals("float 0.5", set(""""value":0.5"""))
        assertEquals("boolean true", set(""""value":true"""))
        assertEquals("string 100%25%20sure", set(""""value":"100% sure""""))
        assertEquals("long 4", set(""""value":4,"type":"long""""))
        assertEquals("""set ["a%20b","c"]""", set(""""value":["a b","c"]"""))
        assertEquals("string [\"a\"]", set(""""value":["a"],"type":"string""""))
        fields("""{"cmd":"prefs","op":"set","name":"s","key":"t","value":null}""")
        assertEquals("plugin app-data prefs remove s t", app.sent.last())
        fields("""{"cmd":"prefs","op":"clear","name":"s"}""")
        assertEquals("plugin app-data prefs clear s", app.sent.last())
        assertEquals(
          """{"name":"user","store":"datastore","entries":{"on":{"type":"boolean","value":true}}}""",
          fields("""{"cmd":"prefs","op":"get","name":"user"}""").toString(),
        )
        assertEquals(
          """{"dataStores":{"user":{"on":{"type":"boolean","value":true}}}}""",
          fields("""{"cmd":"datastore"}""").toString(),
        )
        assertContains(
          error("""{"cmd":"prefs","op":"set","name":"user","key":"on","value":false}"""),
          "only reads",
        )
        assertContains(error("""{"cmd":"prefs","op":"get","name":"state"}"""), "no proto store")
      }

      test("a recording that ffmpeg cannot convert is kept as it was recorded") {
        bridge.start(fresh = false)
        val app = apps.single().first
        val media = AgloseMedia(ffmpeg = { "/bin/false" }, event = {}) { app }
        fun send(json: String) =
          media.handle("screenrecord", Json.parseToJsonElement(json).jsonObject)
        send("""{"op":"start","path":"${tmp.root}/a.mp4"}""")
        File(app.sent.last { it.startsWith("record start") }.split(" ")[2]).writeText("movie")
        val message = assertFailsWith<IllegalStateException> { send("""{"op":"stop"}""") }.message!!
        val kept = File(message.substringAfter("the recording is "))
        assertEquals("movie", kept.readText())
        kept.delete()
      }

      test("the screen reader goes from stop to stop, says what is there and keeps a transcript") {
        bridge.start(fresh = false)
        val app = apps.single().first
        reads(app)
        assertEquals("false", fields("""{"cmd":"screenReader"}""")["enabled"].toString())
        val first = fields("""{"cmd":"screenReader","op":"next"}""")
        assertContains(app.sent, "screenreader on")
        assertEquals("Item 1, heading", first.string("announcement"))
        assertEquals("Item 1", first.getValue("focused").jsonObject.string("text"))
        val to = fields("""{"cmd":"screenReader","op":"to","label":"HELLO"}""")
        assertEquals("1", to["steps"].toString())
        val done = fields("""{"cmd":"screenReader","op":"customAction","label":"Clear"}""")
        assertEquals("""["Cleared \"q\""]""", done["liveAnnouncements"].toString())
        // Over the end to the start.
        val wrapped = fields("""{"cmd":"screenReader","op":"next","count":2}""")
        assertEquals("true", wrapped["wrapped"].toString())
        assertEquals("0", wrapped["index"].toString())
        // A switch stops only at what can be acted on.
        val switch = fields("""{"cmd":"screenReader","op":"nodes","switchAccess":true}""")
        assertEquals("1", switch["count"].toString())
        assertContains(
          error("""{"cmd":"screenReader","op":"to","label":"Pay"}"""),
          "\"Pay\" is unreachable by screen-reader traversal",
        )
        val report = fields("""{"cmd":"screenReader","op":"report"}""")
        assertEquals(
          listOf("Item 1, heading", "hello, edit box", "Cleared \"q\"", "Unlabeled, button") +
            "Item 1, heading",
          report.getValue("transcript").jsonArray.map { it.jsonObject.string("text") },
        )
        assertEquals(1, report.getValue("unlabelled").jsonArray.size)
        assertEquals(1, report.getValue("unreachable").jsonArray.size)
        assertContains(lines().map { it.string("event") }, "screenReader")
        // It is the device's setting, so the next start has it too.
        fields("""{"cmd":"restart"}""")
        assertContains(apps.last().first.sent, "screenreader on")
      }

      test("a build whose screen reader is not for programs says so") {
        bridge.start(fresh = false)
        apps.single().first.answers["screenreader traversal json"] = "[]"
        assertContains(error("""{"cmd":"screenReader","op":"next"}"""), "cannot be read")
      }

      test("the keyboard goes by Tab, and a control that keeps it is a trap") {
        bridge.start(fresh = false)
        val app = apps.single().first
        var at = 0
        var last = 2
        app.onCommand = { line ->
          when (line) {
            "key TAB" -> "ok".also { at = if (at == last) (if (last == 2) 1 else at) else at + 1 }
            "ui tree" ->
              (1..2).joinToString(
                ",",
                """{"display":{"width":822,"height":1782},"windows":[
              {"type":"window","id":"w","bounds":[0,0,822,1782],"focused":true,"children":[""",
                "]}]}",
              ) {
                """{"id":"c$it","bounds":[32,552,790,664],"semantics":{"focused":${it == at}},
              "children":[{"id":"t$it","bounds":[0,0,1,1],"text":"Label $it"}]}"""
              }
            else -> null
          }
        }
        assertEquals(JsonNull, fields("""{"cmd":"focus"}""")["focused"])
        val audit = fields("""{"cmd":"focus","op":"audit"}""")
        assertEquals("2", audit["count"].toString())
        assertEquals("[]", audit["focusTraps"].toString())
        val to = fields("""{"cmd":"focus","op":"to","label":"label 2"}""")
        assertEquals("c2", to.getValue("focused").jsonObject.string("key"))
        assertContains(
          error("""{"cmd":"focus","op":"to","label":"Pay"}"""),
          "unreachable by keyboard",
        )
        fields("""{"cmd":"focus","op":"activate","key":"SPACE"}""")
        assertContains(app.sent, "key SPACE")
        last = 1
        at = 1
        val trap =
          fields("""{"cmd":"focus","op":"audit"}""").getValue("focusTraps").jsonArray.single()
        assertEquals("Tab focus trapped on Label 1", trap.jsonObject.string("reason"))
      }

      test("a node under another that takes touches is found with what covers it") {
        bridge.start(fresh = false)
        val app = apps.single().first
        fun covered() =
          fields("""{"cmd":"find","text":"Item 1"}""")
            .getValue("nodes")
            .jsonArray
            .single()
            .jsonObject
        app.onCommand = { line ->
          when {
            line.startsWith("ui find enabled=true") ->
              """{"count":2,"nodes":[
            {"id":"v1","bounds":[168,828,264,876],"text":"Item 1","role":"Button","clickable":true},
            {"id":"v2","bounds":[0,0,822,1782],"desc":"Loading","role":"View","clickable":true}]}"""
            line == "ui at 216 852" ->
              """{"id":"v2","path":["w","v2"],"others":[{"path":["w","v1"]}]}"""
            else -> null
          }
        }
        assertEquals("Loading", covered().getValue("coveredBy").jsonObject.string("desc"))
        app.onCommand = { line ->
          if (line == "ui at 216 852") """{"id":"c2","path":["w","c2"]}""" else null
        }
        assertNull(covered()["coveredBy"])
      }

      test("a screen's fingerprint is its shape, not its words, and its hierarchy's") {
        bridge.start(fresh = false)
        val app = apps.single().first
        fun of(text: String, role: String): String? {
          app.onCommand = { line ->
            if (line.startsWith("ui find enabled=true")) {
              """{"count":1,"nodes":[
            {"id":"v1","bounds":[0,0,9,9],"text":"$text","role":"$role","clickable":true}]}"""
            } else null
          }
          val shown = fields("""{"cmd":"info"}""").string("screenFingerprint")
          // A recording hashes the hierarchy, and its replay asks for `info`.
          assertEquals(
            ScenarioPhoneSteps.screenFingerprint(fields("""{"cmd":"hierarchy"}""")),
            shown,
          )
          return shown
        }
        val one = assertNotNull(of("1 item", "Button"))
        assertEquals(one, of("2 items", "Button"))
        assertTrue(one != of("1 item", "TextView"))
      }

      test("a state file's clock counts for the bridge alone too, unless one is named") {
        val file = tmp.newFile("state.yaml")
        file.writeText("clock:\n  time: \"2026-06-01T09:30:00Z\"\n  frozen: true\n")
        val args = listOf("--state", file.path)
        assertEquals(
          args + listOf("--clock", "2026-06-01T09:30:00Z,frozen"),
          AgloseBridge.withStateClock(args),
        )
        val named = args + listOf("--timezone", "UTC")
        assertEquals(named, AgloseBridge.withStateClock(named))
      }

      test("the state is there before the first screen, on each start") {
        val state =
          AgloseState.Entry("battery", Json.parseToJsonElement("""{"level":9}""").jsonObject)
        val order = CopyOnWriteArrayList<String>()
        val bridge =
          AgloseBridge(
            launch = { fresh, options, _ ->
              order += options
              AgloseBridgeFakeApp(pid = 42L + apps.size).also {
                it.answers["battery 9"] = "battery: 9%, unplugged, saver off"
                apps += it to fresh
              }
            },
            out = PrintStream(output),
            onAppExit = { exits += it },
            state = listOf(state),
            activity = "app/.Other",
          )
        bridge.start(fresh = true)
        val first = apps.single().first
        assertEquals(listOf("--no-activity"), order)
        assertTrue(first.sent.any { it.startsWith("battery 9") }, "${first.sent}")
        assertEquals(listOf("am", "start", "-W", "-n", "app/.Other"), first.shells.single())
        bridge.reply(Json.parseToJsonElement("""{"cmd":"restart"}""").jsonObject)
        assertTrue(apps.last().first.sent.any { it.startsWith("battery 9") })
      }

      test("configure applies the sections it has and names the others") {
        bridge.start(fresh = false)
        val app = apps.single().first
        app.onCommand = {
          if (it.startsWith("battery")) "battery: 9%, unplugged, saver off" else null
        }
        val done =
          fields(
            """{"cmd":"configure","state":{"name":"low","battery":{"level":9},"sharp":[{}]}}""",
          )
        assertEquals("""["battery"]""", done["applied"].toString())
        assertEquals("""["sharp"]""", done["skipped"].toString())
        assertContains(
          error("""{"cmd":"configure","state":{"battery":{"volts":4}}}"""),
          "state section `battery`: battery: the app runs on apksim, which has no `volts` in `battery`",
        )
        assertContains(
          error("""{"cmd":"configure","state":{"devices":{}}}"""),
          "takes no `devices`",
        )
      }
    }
}

private class AgloseBridgeFixture {
  val tmp = TemporaryFolder().apply { create() }

  val apps = CopyOnWriteArrayList<Pair<AgloseBridgeFakeApp, Boolean>>()

  val started = mutableListOf<List<String>>()

  val exits = CopyOnWriteArrayList<Int>()

  var appLog: (AgloseApp.LogLine) -> Unit = {}

  val output = ByteArrayOutputStream()

  val bridge =
    AgloseBridge(
      launch = { fresh, options, log ->
        appLog = log
        started += options
        AgloseBridgeFakeApp(pid = 42L + apps.size).also { apps += it to fresh }
      },
      out = PrintStream(output),
      onAppExit = { exits += it },
    )

  fun lines(): List<JsonObject> =
    output.toString().lines().filter(String::isNotBlank).map {
      Json.parseToJsonElement(it).jsonObject
    }

  fun reply(request: String) = bridge.reply(Json.parseToJsonElement(request).jsonObject)

  /** A bridge with `--host-events`, as the desktop shell starts it. */
  fun hosting() =
    AgloseBridge(
      launch = { fresh, _, _ ->
        AgloseBridgeFakeApp(pid = 42L + apps.size).also { apps += it to fresh }
      },
      out = PrintStream(output),
      onAppExit = { exits += it },
      hostEvents = true,
    )

  /** A bridge with `--relaunch`, whose apps may finish as soon as they started. */
  fun relaunching(relaunchAfterMs: Long = 0, launcher: Boolean = false) =
    AgloseBridge(
      launch = { fresh, _, _ ->
        AgloseBridgeFakeApp(pid = 42L + apps.size).also { apps += it to fresh }
      },
      out = PrintStream(output),
      err = PrintStream(ByteArrayOutputStream()),
      onAppExit = { exits += it },
      relaunch = true,
      launcher = launcher,
      relaunchAfterMs = relaunchAfterMs,
    )

  fun eventually(what: String, met: () -> Boolean) {
    val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (!met()) {
      assertTrue(System.nanoTime() < until, what)
      Thread.sleep(10)
    }
  }

  fun result(request: String) = reply(request).getValue("result").toString()

  fun error(request: String) = reply(request)["error"]?.jsonPrimitive?.content.orEmpty()

  fun nowMicros() = java.time.Instant.now().let { it.epochSecond * 1_000_000 + it.nano / 1_000 }

  fun fields(request: String): JsonObject {
    val reply = reply(request)
    return assertNotNull(reply["result"]?.jsonObject, "$reply")
  }

  val google = mutableListOf<AgloseBridgeFakeApp>()

  val withGoogle =
    AgloseBridge(
      launch = { _, _, _ -> AgloseBridgeFakeApp(pid = 7).also { google += it } },
      out = PrintStream(ByteArrayOutputStream()),
      onAppExit = {},
      playServices = true,
    )

  fun google(request: String): JsonObject =
    withGoogle.reply(Json.parseToJsonElement(request).jsonObject)

  fun googleResult(request: String): JsonObject {
    val reply = google(request)
    return assertNotNull(reply["result"], "$reply").jsonObject
  }

  fun googleError(request: String) = assertNotNull(google(request)["error"]).jsonPrimitive.content

  fun exchange(app: AgloseBridgeFakeApp, id: Int, status: Int, path: String = "/a?q=x%20y") {
    fun base64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())
    val url = "https://api.example.com$path"
    app.answers["network exchanges $id"] = "[]"
    app.answers["network detail $id"] =
      """{"id":$id,"method":"GET","url":"$url","status":$status,"reqHeaders":[["Cookie","REDACTED"]],
        "respHeaders":[["Content-Type","application/json"]],"reqBody":"","reqCut":false,
        "respBody":"${base64(if (status == 0) "refused" else "{}")}","respCut":false}"""
    // Last: the bridge looks by itself while it records, and then asks for the rest.
    app.answers["network exchanges ${id - 1}"] =
      """[{"id":$id,"t":1000,"method":"GET","url":"$url","status":$status,"ms":7,"reqBytes":0,"respBytes":2,"http":"HTTP/2"}]"""
  }

  /** A screen of three stops, whose focus and log go on as apksim's do. */
  fun reads(app: AgloseBridgeFakeApp) {
    var focus = -1
    val log = StringBuilder()
    app.onCommand = { line ->
      when {
        line == "screenreader traversal json" ->
          """{"focus":$focus,"stops":[
            {"id":"c2","bounds":[168,828,264,876],"label":"Item 1","says":"Item 1, heading","heading":true},
            {"id":"c1","bounds":[32,552,790,664],"label":"hello","says":"hello, edit box","actions":["Clear"]},
            {"id":"c9","bounds":[0,0,48,48],"label":"Unlabeled","says":"Unlabeled, button","unlabeled":true}]}"""
        line.startsWith("screenreader focus ") -> {
          focus = line.substringAfterLast(' ').toInt()
          "#$focus"
        }
        line == "screenreader action Clear" -> {
          log.append("#4 action \"Clear on hello\"\n#5 live \"Cleared \\\"q\\\"\"\n")
          "ok"
        }
        line == "screenreader log" -> log.toString()
        else -> null
      }
    }
  }
}

private class AgloseBridgeFakeApp(override val pid: Long) : AgloseApp {
  val sent = CopyOnWriteArrayList<String>()
  val pictures = LinkedBlockingQueue<AgloseFrames.Frame>()
  var closed = false
  @Volatile var activity: String? = "app.Main"
  val answers: MutableMap<String, String> = ConcurrentHashMap()
  val failures = mutableMapOf("key NOPE" to "key: unknown key: NOPE")
  var onCommand: (String) -> String? = { null }
  val shells = CopyOnWriteArrayList<List<String>>()
  val shellAnswers = mutableMapOf<String, String>()

  /** The lines that were for our Play services plugin, which are in [sent] without its name. */
  val played = CopyOnWriteArrayList<String>()

  override fun command(line: String): String {
    val own = line.removePrefix("plugin play-services ")
    if (own != line) played += own
    return answer(own)
  }

  private fun answer(line: String): String {
    sent += line
    onCommand(line)?.let {
      return it
    }
    return when {
      line == "ping" -> "pong"
      line.startsWith("plugin inspect app-control restore ") -> "{}"
      line.startsWith("ui find enabled=true") ->
        """{"count":5,"nodes":[
            {"id":"v1","bounds":[0,0,822,1782],"role":"FrameLayout","clickable":false,"enabled":true},
            {"id":"c4","bounds":[168,1668,264,1716],"text":"Item 7","role":"TextView","clickable":false,"enabled":true,"offscreen":true},
            {"id":"c1","bounds":[32,552,790,664],"role":"EditText","text":"hello","resId":"app:id/q","clickable":true,"enabled":true,"field":true},
            {"id":"c2","bounds":[168,828,264,876],"text":"Item 1","role":"TextView","clickable":false,"enabled":true,"field":false},
            {"id":"c3","bounds":[0,2000,10,2010],"text":"Below","role":"TextView","clickable":false,"enabled":true,"offscreen":true}]}"""
      line.startsWith("ui find enabled=false") -> """{"count":0,"nodes":[]}"""
      line in failures -> throw AgloseCommandFailed("apksim: ${failures[line]}")
      line in answers -> answers.getValue(line)
      else -> "ok"
    }
  }

  override fun shell(command: List<String>): String {
    shells += command
    return shellAnswers[command.joinToString(" ")] ?: "Status: ok"
  }

  override fun info() =
    AgloseApp.Info(
      packageName = "app",
      activity = activity,
      apiLevel = 37,
      width = 822,
      height = 1782,
      density = 2.0,
      rotation = 0,
      round = false,
      night = false,
      fontScale = 1.0,
      locale = "en-US",
    )

  override fun screenshot() = ByteArray(0)

  override fun frames() =
    object : AgloseFrames {
      override fun next(timeoutMs: Long): AgloseFrames.Frame? {
        if (closed) throw IOException("the app has ended")
        return pictures.poll(timeoutMs, TimeUnit.MILLISECONDS)
      }

      override fun close() {}
    }

  /** Null once nobody watches. */
  @Volatile var watching: ((String) -> Unit)? = null

  override fun exchanges(heard: (String) -> Unit): AutoCloseable {
    watching = heard
    return AutoCloseable { watching = null }
  }

  override val exit = CompletableFuture<AgloseApp.Exit>()

  override fun close() {
    closed = true
    exit.complete(AgloseApp.Exit(0, "quit command"))
  }
}
