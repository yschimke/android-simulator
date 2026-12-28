package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.service.SimulatorControlPolicy.Decision
import ee.schimke.composeai.simulator.service.SimulatorControlPolicy.Tier
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

val SimulatorControlPolicyTest by testSuite {
  testFixture { SimulatorControlPolicyFixture() } asContextForEach
    {
      test("only the operator answers which hosts an app may reach") {
        assertIs<Decision.Refused>(check("""{"cmd":"hosts","allow":"example.com"}"""))
        val d =
          assertIs<Decision.Allowed>(
            check(
              """{"cmd":"hosts","allow":["example.com"],"deny":"ads.test","path":"/x"}""",
              tier = Tier.OPERATOR,
            ),
          )
        assertEquals(
          obj("""{"cmd":"hosts","allow":["example.com"],"deny":"ads.test"}"""),
          d.command,
        )
        assertIs<Decision.Refused>(
          check("""{"cmd":"hosts","allow":"a b"}""", tier = Tier.OPERATOR),
        )
      }

      test("a viewer sets the watch's network, never the phone's") {
        val pair = listOf(SimulatorDevice.PHONE, SimulatorDevice.WATCH)
        fun viewer(text: String, watchNetwork: Boolean = true) =
          SimulatorControlPolicy.check(obj(text), pair, Tier.VIEWER, watchNetwork = watchNetwork)
        val lte =
          """{"cmd":"network","device":"watch","mode":"wear","mobile":"auto","bluetooth":false,"data":false}"""
        val d = assertIs<Decision.Allowed>(viewer(lte))
        assertEquals(SimulatorDevice.WATCH, d.device)
        // Mobile data's own switch is the operator's.
        assertEquals(
          obj("""{"cmd":"network","mode":"wear","mobile":"auto","bluetooth":false}"""),
          d.command,
        )
        assertIs<Decision.Refused>(viewer(lte, watchNetwork = false))
        assertIs<Decision.Refused>(viewer("""{"cmd":"network","device":"phone","wifi":false}"""))
        // No device named is the first, the phone.
        assertIs<Decision.Refused>(viewer("""{"cmd":"network","wifi":false}"""))
        assertIs<Decision.Refused>(
          viewer("""{"cmd":"network","device":"watch","mode":"ethernet"}"""),
        )
        assertTrue("network" !in SimulatorControlPolicy.commands(Tier.VIEWER))
        assertTrue("network" in SimulatorControlPolicy.commands(Tier.VIEWER, watchNetwork = true))

        val state =
          obj("""{"mode":"wear","default":"wifi","traffic":{"lanHosts":{"nas.local":null}}}""")
        assertEquals(
          obj("""{"mode":"wear","default":"wifi"}"""),
          SimulatorControlPolicy.result(d, Tier.VIEWER, state),
        )
        assertEquals(state, SimulatorControlPolicy.result(d, Tier.OPERATOR, state))
      }

      test("input commands pass with only their own arguments") {
        val d =
          assertIs<Decision.Allowed>(
            check("""{"cmd":"touch","action":"down","x":10,"y":20.5,"path":"/etc/passwd"}"""),
          )
        assertEquals(obj("""{"cmd":"touch","action":"down","x":10.0,"y":20.5}"""), d.command)
        assertEquals(SimulatorDevice.PHONE, d.device)
      }

      test("a touch may say when it was seen and what a move stands for") {
        val d =
          assertIs<Decision.Allowed>(
            check(
              """{"cmd":"touch","action":"move","x":10,"y":20,"t":1234.5,"history":[[10,30,1220]]}""",
            ),
          )
        assertEquals(
          obj(
            """{"cmd":"touch","action":"move","x":10.0,"y":20.0,"t":1234.5,"history":[[10.0,30.0,1220.0]]}""",
          ),
          d.command,
        )
        assertIs<Decision.Refused>(check("""{"cmd":"touch","action":"move","x":1,"y":1,"t":-5}"""))
        val tooMany = (0..32).joinToString(",") { "[1,1,$it]" }
        assertIs<Decision.Refused>(
          check("""{"cmd":"touch","action":"move","x":1,"y":1,"t":40,"history":[$tooMany]}"""),
        )
      }

      test("a touch may be of several fingers, and run off the screen") {
        val pinch =
          """{"cmd":"touch","action":"pointerDown","x":10.0,"y":-900.0,"pointerIndex":1,"pointers":[{"id":0,"x":10.0,"y":-900.0},{"id":1,"x":30.0,"y":20.0}]}"""
        assertEquals(obj(pinch), assertIs<Decision.Allowed>(check(pinch)).command)
        assertIs<Decision.Allowed>(check("""{"cmd":"touch","action":"cancel","x":1,"y":1}"""))
        val crowd = (0..10).joinToString(",") { """{"id":$it,"x":1,"y":1}""" }
        assertIs<Decision.Refused>(
          check("""{"cmd":"touch","action":"move","x":1,"y":1,"pointers":[$crowd]}"""),
        )
      }

      test("a viewer sends its own camera's frames but never a host file") {
        val d =
          assertIs<Decision.Allowed>(
            check(
              """{"cmd":"camera","frame":{"base64":"/9j/"},"image":"/etc/passwd","video":"/x.mp4"}""",
            ),
          )
        assertEquals(obj("""{"cmd":"camera","frame":{"base64":"/9j/"}}"""), d.command)
        assertEquals(
          obj("""{"cmd":"camera","live":false}"""),
          assertIs<Decision.Allowed>(check("""{"cmd":"camera","live":false,"size":0.5}""")).command,
        )
        val event =
          SimulatorControlPolicy.event(
            obj("""{"event":"camera","state":"open","camera":"1","facing":"front"}"""),
            Tier.VIEWER,
            emptyList(),
          )
        assertEquals(
          obj("""{"event":"camera","state":"open","camera":"1","facing":"front"}"""),
          event,
        )
      }

      test("a viewer sends its own microphone's samples but never a host file") {
        val d =
          assertIs<Decision.Allowed>(
            check(
              """{"cmd":"microphone","samples":{"base64":"AAAA"},"rate":48000,"audio":"/x.wav"}""",
            ),
          )
        assertEquals(
          obj("""{"cmd":"microphone","samples":{"base64":"AAAA"},"rate":48000}"""),
          d.command,
        )
        assertIs<Decision.Refused>(check("""{"cmd":"microphone","rate":4}"""))
        assertEquals(
          obj("""{"event":"microphone","state":"open"}"""),
          SimulatorControlPolicy.event(
            obj("""{"event":"microphone","state":"open"}"""),
            Tier.VIEWER,
            emptyList(),
          ),
        )
      }

      test("host path arguments never reach the simulator") {
        // screenshot is the server's to take, not the client's
        assertIs<Decision.Refused>(check("""{"cmd":"screenshot","path":"/etc/passwd"}"""))
        val h =
          assertIs<Decision.Allowed>(
            check("""{"cmd":"hierarchy","path":"/tmp/x.json","flat":true}"""),
          )
        assertEquals(obj("""{"cmd":"hierarchy","flat":true}"""), h.command)
        for (cmd in
          listOf(
            "files",
            "shell",
            "quit",
            "update",
            "restart",
            "snapshotData",
            "pick",
            "zoom",
            "reload",
          )) {
          assertIs<Decision.Refused>(check("""{"cmd":"$cmd"}""", tier = Tier.OPERATOR), cmd)
        }
      }

      test("the operator's debug tools take no host path") {
        val leaks =
          assertIs<Decision.Allowed>(
            check(
              """{"cmd":"leaks","op":"analyze","wait":true,"hprof":"/tmp/heap.hprof"}""",
              tier = Tier.OPERATOR,
            ),
          )
        assertEquals(obj("""{"cmd":"leaks","op":"analyze","wait":true}"""), leaks.command)
        assertIs<Decision.Refused>(check("""{"cmd":"leaks"}""", tier = Tier.VIEWER))
        val http =
          assertIs<Decision.Allowed>(
            check("""{"cmd":"http","logcat":"headers","har":"/tmp/x.har"}""", tier = Tier.OPERATOR),
          )
        assertEquals(obj("""{"cmd":"http","logcat":"headers"}"""), http.command)
        assertIs<Decision.Refused>(
          check("""{"cmd":"strictMode","op":"follow"}""", tier = Tier.OPERATOR),
        )
        assertIs<Decision.Allowed>(
          check("""{"cmd":"strictMode","op":"enable"}""", tier = Tier.OPERATOR),
        )
      }

      test("a known argument with a bad value refuses the command") {
        assertIs<Decision.Refused>(check("""{"cmd":"touch","action":"explode","x":1,"y":1}"""))
        assertIs<Decision.Refused>(check("""{"cmd":"tap","x":"10","y":1}"""))
        assertIs<Decision.Refused>(check("""{"cmd":"tap","x":1e9,"y":1}"""))
        assertIs<Decision.Refused>(
          check("""{"cmd":"swipe","x1":0,"y1":0,"x2":1,"y2":1,"durationMs":60000}"""),
        )
        assertIs<Decision.Refused>(check("""{"cmd":"text","text":"${"a".repeat(2001)}"}"""))
      }

      test("a viewer strokes AI glasses' touchpad by gesture alone") {
        val d =
          assertIs<Decision.Allowed>(
            check("""{"cmd":"touchpad","gesture":"swipe_forward","x1":0,"y1":0,"x2":1,"y2":1}"""),
          )
        assertEquals(obj("""{"cmd":"touchpad","gesture":"swipe_forward"}"""), d.command)
        assertIs<Decision.Refused>(check("""{"cmd":"touchpad","gesture":"pinch"}"""))
        val onPad =
          assertIs<Decision.Allowed>(
            check("""{"cmd":"touchpad","action":"move","x":700,"y":150,"display":1}"""),
          )
        assertEquals(
          obj("""{"cmd":"touchpad","action":"move","x":700.0,"y":150.0,"display":1}"""),
          onPad.command,
        )
        assertIs<Decision.Refused>(check("""{"cmd":"touchpad","action":"move","x":9000,"y":0}"""))
      }

      test("input names the display it goes to, one the device could have") {
        val back = assertIs<Decision.Allowed>(check("""{"cmd":"back","display":1}"""))
        assertEquals(obj("""{"cmd":"back","display":1}"""), back.command)
        assertIs<Decision.Allowed>(
          check("""{"cmd":"touch","action":"down","x":1,"y":1,"display":1}"""),
        )
        val scroll =
          assertIs<Decision.Allowed>(
            check("""{"cmd":"scroll","x":1,"y":1,"vscroll":-1,"display":2}"""),
          )
        assertEquals(2, scroll.command["display"]!!.jsonPrimitive.int)
        assertIs<Decision.Refused>(check("""{"cmd":"back","display":65}"""))
        assertIs<Decision.Refused>(check("""{"cmd":"key","key":"ENTER","display":"x"}"""))
      }

      test("keys are an allowlist and are normalised") {
        val d = assertIs<Decision.Allowed>(check("""{"cmd":"key","key":"keycode_back"}"""))
        assertEquals(obj("""{"cmd":"key","key":"BACK"}"""), d.command)
        assertIs<Decision.Allowed>(check("""{"cmd":"key","key":["DPAD_DOWN","ENTER"]}"""))
        assertIs<Decision.Refused>(check("""{"cmd":"key","key":"CALL"}"""))
      }

      test("operator commands need the operator tier") {
        val text = """{"cmd":"permissions","grant":["android.permission.CAMERA"]}"""
        assertIs<Decision.Refused>(check(text, tier = Tier.VIEWER))
        assertIs<Decision.Allowed>(check(text, tier = Tier.OPERATOR))
        assertTrue("permissions" !in SimulatorControlPolicy.commands(Tier.VIEWER))
        assertTrue("permissions" in SimulatorControlPolicy.commands(Tier.OPERATOR))
      }

      test("a viewer changes its own display settings but not the display's size") {
        val night = assertIs<Decision.Allowed>(check("""{"cmd":"uimode","night":"yes"}"""))
        assertEquals(obj("""{"cmd":"uimode","night":"yes"}"""), night.command)
        assertIs<Decision.Refused>(check("""{"cmd":"uimode","night":"sometimes"}"""))
        assertIs<Decision.Allowed>(check("""{"cmd":"fontScale","value":1.3}"""))
        assertIs<Decision.Refused>(check("""{"cmd":"fontScale","value":9}"""))
        // `display` only describes for a viewer: `wm size` / `wm density` arguments are dropped.
        val display =
          assertIs<Decision.Allowed>(check("""{"cmd":"display","size":"100x100","density":120}"""))
        assertEquals(obj("""{"cmd":"display"}"""), display.command)
        assertIs<Decision.Refused>(check("""{"cmd":"qualifiers","value":"+night"}"""))
      }

      test("a paired session routes by device and refuses one it does not run") {
        val w =
          assertIs<Decision.Allowed>(
            check("""{"cmd":"rotary","device":"watch","delta":-1}""", paired),
          )
        assertEquals(SimulatorDevice.WATCH, w.device)
        assertFalse(
          "device" in w.command,
          "the server routes; the device is not passed as an argument",
        )
        val p = assertIs<Decision.Allowed>(check("""{"cmd":"back"}""", paired))
        assertEquals(SimulatorDevice.PHONE, p.device)
        assertIs<Decision.Refused>(check("""{"cmd":"back","device":"watch"}""", phone))
        assertIs<Decision.Refused>(check("""{"cmd":"back","device":"tv"}""", paired))
      }

      test("device specific commands stay on their device") {
        assertIs<Decision.Refused>(check("""{"cmd":"rotary","delta":1}""", phone))
        assertIs<Decision.Allowed>(check("""{"cmd":"rotary","delta":1}""", watch))
        assertIs<Decision.Refused>(check("""{"cmd":"rotate"}""", watch))
        assertIs<Decision.Allowed>(check("""{"cmd":"rotate","value":"landscape"}""", phone))
      }

      test("the watch's carousel takes tiles and widgets by component") {
        val add =
          assertIs<Decision.Allowed>(
            check(
              """{"cmd":"tiles","op":"add","component":"com.example/.media.MediaTileService"}""",
              watch,
            ),
          )
        assertEquals(
          obj("""{"cmd":"tiles","op":"add","component":"com.example/.media.MediaTileService"}"""),
          add.command,
        )
        assertIs<Decision.Allowed>(
          check("""{"cmd":"tiles","op":"remove","component":"MediaTileService"}""", watch),
        )
        assertIs<Decision.Allowed>(
          check("""{"cmd":"tiles","op":"show","component":"com.example.Outer${'$'}Tile"}""", watch),
        )
        assertIs<Decision.Refused>(
          check("""{"cmd":"tiles","op":"add","component":"com.example/../../etc"}""", watch),
        )
        assertIs<Decision.Refused>(
          check("""{"cmd":"tiles","op":"add","component":"a b"}""", watch),
        )
        assertIs<Decision.Refused>(
          check("""{"cmd":"tiles","op":"add","component":"${"a".repeat(301)}"}""", watch),
        )
        assertIs<Decision.Refused>(check("""{"cmd":"tiles","op":"clear"}""", watch))
        assertIs<Decision.Allowed>(
          check("""{"cmd":"tiles","op":"layout","value":"tiles"}""", watch),
        )
        assertIs<Decision.Allowed>(
          check("""{"cmd":"tiles","op":"layout","value":"pages"}""", watch),
        )
        assertIs<Decision.Refused>(check("""{"cmd":"tiles","op":"layout","value":"grid"}""", watch))
        assertIs<Decision.Allowed>(
          check("""{"cmd":"tiles","op":"renderer","value":"latest"}""", watch),
        )
        assertIs<Decision.Refused>(
          check("""{"cmd":"tiles","op":"add","component":"com.example/.T"}""", phone),
        )
      }

      test("start activity keeps only the intent's plain fields") {
        val d =
          assertIs<Decision.Allowed>(
            check(
              """{"cmd":"startActivity","intent":{"action":"android.intent.action.VIEW","data":"app://x","extras":{"f":"/etc"}}}""",
              tier = Tier.OPERATOR,
            ),
          )
        assertEquals(
          obj(
            """{"cmd":"startActivity","intent":{"action":"android.intent.action.VIEW","data":"app://x"}}""",
          ),
          d.command,
        )
      }

      test("redaction removes host paths but keeps device paths") {
        val redacted =
          SimulatorControlPolicy.redact(
            obj(
              """{"apk":"/srv/a.apk","note":"loaded /srv/simulator/state/x","nested":[{"hostPath":"/srv"}],"file":"/data/x","uri":"/sdcard/Download/a.txt"}""",
            ),
            listOf("/srv/simulator"),
          )
        assertEquals(obj("""{"note":"…","nested":[{}],"uri":"/sdcard/Download/a.txt"}"""), redacted)
      }

      test("viewers change control panel values, bounded in shape") {
        val one =
          assertIs<Decision.Allowed>(
            check("""{"cmd":"controls","op":"set","panel":"whs","key":"steps","value":1200}"""),
          )
        assertEquals(
          obj("""{"cmd":"controls","op":"set","panel":"whs","key":"steps","value":1200.0}"""),
          one.command,
        )
        val many =
          assertIs<Decision.Allowed>(
            check(
              """{"cmd":"controls","op":"set","panel":"location","values":{"lat":51.5,"lng":-0.1}}""",
            ),
          )
        assertEquals(obj("""{"lat":51.5,"lng":-0.1}"""), many.command["values"])
        assertIs<Decision.Allowed>(
          check("""{"cmd":"controls","op":"set","panel":"p","key":"on","value":true}"""),
        )
        assertIs<Decision.Allowed>(check("""{"cmd":"controls"}"""))
        assertIs<Decision.Refused>(check("""{"cmd":"controls","op":"remove"}"""))
        assertIs<Decision.Refused>(check("""{"cmd":"controls","panel":"../x"}"""))
        assertIs<Decision.Refused>(
          check("""{"cmd":"controls","op":"set","panel":"p","value":{"a":1}}"""),
        )
        assertIs<Decision.Refused>(
          check("""{"cmd":"controls","op":"set","panel":"p","values":{"bad key":1}}"""),
        )
        val shown =
          SimulatorControlPolicy.event(
            obj("""{"event":"controls","panel":{"id":"whs","active":true},"extra":1}"""),
            Tier.VIEWER,
            emptyList(),
          )
        assertEquals(obj("""{"event":"controls","panel":{"id":"whs","active":true}}"""), shown)
      }

      test("viewers see only listed events and fields") {
        val roots = listOf("/srv")
        assertNull(
          SimulatorControlPolicy.event(
            obj("""{"event":"conversion","classesJar":"/srv/x.jar"}"""),
            Tier.VIEWER,
            roots,
          ),
        )
        assertNull(
          SimulatorControlPolicy.event(
            obj("""{"event":"log","lines":["secret"]}"""),
            Tier.VIEWER,
            roots,
          ),
        )
        assertEquals(
          obj("""{"event":"activity","state":"resumed","activity":"a.Main"}"""),
          SimulatorControlPolicy.event(
            obj("""{"event":"activity","state":"resumed","activity":"a.Main","task":7}"""),
            Tier.VIEWER,
            roots,
          ),
        )
        // A Data Layer path is the app's message path, not a file.
        assertEquals(
          obj("""{"event":"datalayer","kind":"message","path":"/start"}"""),
          SimulatorControlPolicy.event(
            obj("""{"event":"datalayer","kind":"message","path":"/start","data":"x"}"""),
            Tier.VIEWER,
            roots,
          ),
        )
        // The operator sees every event, redacted.
        assertEquals(
          obj("""{"event":"conversion","ms":3}"""),
          SimulatorControlPolicy.event(
            obj("""{"event":"conversion","classesJar":"/srv/x.jar","ms":3}"""),
            Tier.OPERATOR,
            roots,
          ),
        )
      }

      test("a find keeps every selector the scenario runner sends") {
        val find =
          kotlinx.serialization.json.Json.parseToJsonElement(
            """{"cmd":"find","textContains":"Connect","descContains":"dev","cls":"android.widget.Button","clickable":true}""",
          ) as kotlinx.serialization.json.JsonObject
        val allowed =
          assertIs<SimulatorControlPolicy.Decision.Allowed>(
            SimulatorControlPolicy.check(
              find,
              SimulatorMode.PHONE.devices,
              SimulatorControlPolicy.Tier.VIEWER,
            ),
          )
        for (key in listOf("textContains", "descContains", "cls", "clickable")) {
          assertTrue(key in allowed.command, "$key kept: ${allowed.command}")
        }
      }

      test("scroll is allowed for viewers with bounded deltas, and rotary allows settleMs") {
        val s =
          assertIs<Decision.Allowed>(
            check(
              """{"cmd":"scroll","x":120.5,"y":340,"vscroll":-2.5,"hscroll":1.25,"path":"/etc"}""",
            ),
          )
        assertEquals(
          obj("""{"cmd":"scroll","x":120.5,"y":340.0,"vscroll":-2.5,"hscroll":1.25}"""),
          s.command,
        )
        assertIs<Decision.Refused>(check("""{"cmd":"scroll","x":10,"y":10,"vscroll":100}"""))
        assertIs<Decision.Refused>(check("""{"cmd":"scroll","x":10,"y":10,"hscroll":-51}"""))

        val r =
          assertIs<Decision.Allowed>(
            check("""{"cmd":"rotary","delta":-1.5,"count":1,"settleMs":0}""", watch),
          )
        assertEquals(
          obj("""{"cmd":"rotary","delta":-1.5,"count":1,"settleMs":0}"""),
          r.command,
        )
        assertIs<Decision.Refused>(
          check("""{"cmd":"rotary","delta":1,"settleMs":5000}""", watch),
        )
        assertIs<Decision.Refused>(
          check("""{"cmd":"rotary","delta":1,"settleMs":-1}""", watch),
        )
      }

      test("audio allows volume and mute for viewers, drops record path, and redacts host paths") {
        val allowed =
          assertIs<Decision.Allowed>(
            check("""{"cmd":"audio","volume":10,"mute":false,"record":"/tmp/secret.wav"}"""),
          )
        assertEquals(obj("""{"cmd":"audio","volume":10,"mute":false}"""), allowed.command)
        assertIs<Decision.Refused>(check("""{"cmd":"audio","volume":100}"""))

        val redacted =
          SimulatorControlPolicy.redact(
            obj(
              """{"playing":true,"volume":10,"ffmpeg":"/usr/bin/ffmpeg","recording":"/tmp/a.wav"}""",
            ),
            listOf("/usr"),
          )
        assertEquals(obj("""{"playing":true,"volume":10}"""), redacted)
      }

      test("a viewer folds a foldable and switches reference devices, an operator resizes") {
        val posture =
          assertIs<Decision.Allowed>(
            check(
              """{"cmd":"posture","value":"tabletop","orientation":"horizontal","hingeDp":24}""",
            ),
          )
        assertEquals(
          obj("""{"cmd":"posture","value":"tabletop","orientation":"horizontal","hingeDp":24.0}"""),
          posture.command,
        )
        assertIs<Decision.Refused>(check("""{"cmd":"posture","value":"twisted"}"""))
        assertIs<Decision.Refused>(check("""{"cmd":"posture","value":"flat"}""", watch))

        // The hinge, turned over a bounded time.
        assertIs<Decision.Allowed>(check("""{"cmd":"fold","value":"close","durationMs":800}"""))
        assertIs<Decision.Allowed>(check("""{"cmd":"fold","angle":90}"""))
        assertIs<Decision.Refused>(check("""{"cmd":"fold","angle":270}"""))
        assertIs<Decision.Refused>(check("""{"cmd":"fold","value":"close","durationMs":600000}"""))
        assertIs<Decision.Refused>(check("""{"cmd":"fold","value":"close"}""", watch))
        assertIs<Decision.Allowed>(check("""{"cmd":"device","value":"foldable-folded"}"""))
        assertIs<Decision.Refused>(check("""{"cmd":"device","value":"wall"}"""))
        // A density changes what the session costs: the operator's, and dropped for a viewer.
        assertEquals(
          obj("""{"cmd":"device","value":"tablet"}"""),
          assertIs<Decision.Allowed>(
              check("""{"cmd":"device","value":"tablet","density":"xxxhdpi"}"""),
            )
            .command,
        )
        assertIs<Decision.Allowed>(
          check("""{"cmd":"device","value":"tablet","density":"xhdpi"}""", tier = Tier.OPERATOR),
        )

        assertIs<Decision.Refused>(check("""{"cmd":"resize","widthDp":673,"heightDp":841}"""))
        val resize =
          assertIs<Decision.Allowed>(
            check(
              """{"cmd":"resize","widthDp":1000,"heightDp":700,"density":"420dpi","posture":"book"}""",
              tier = Tier.OPERATOR,
            ),
          )
        assertEquals(
          obj(
            """{"cmd":"resize","widthDp":1000,"heightDp":700,"density":"420dpi","posture":"book"}""",
          ),
          resize.command,
        )
        assertIs<Decision.Allowed>(
          check(
            """{"cmd":"resize","widthDp":800,"heightDp":600,"density":320}""",
            tier = Tier.OPERATOR,
          ),
        )
        assertIs<Decision.Refused>(
          check("""{"cmd":"resize","widthDp":99999,"heightDp":600}""", tier = Tier.OPERATOR),
        )
        assertIs<Decision.Refused>(
          check(
            """{"cmd":"resize","widthDp":800,"heightDp":600,"density":"/x"}""",
            tier = Tier.OPERATOR,
          ),
        )
      }

      test("an operator sends wm size and density through display") {
        assertIs<Decision.Allowed>(check("""{"cmd":"display"}"""))
        val d =
          assertIs<Decision.Allowed>(
            check("""{"cmd":"display","size":"1920x1200","density":320}""", tier = Tier.OPERATOR),
          )
        assertEquals(obj("""{"cmd":"display","size":"1920x1200","density":320}"""), d.command)
        assertIs<Decision.Allowed>(
          check("""{"cmd":"display","size":"reset","density":"reset"}""", tier = Tier.OPERATOR),
        )
        assertIs<Decision.Refused>(
          check("""{"cmd":"display","size":"big"}""", tier = Tier.OPERATOR),
        )
        assertTrue("posture" in SimulatorControlPolicy.commands(Tier.VIEWER))
        assertFalse("resize" in SimulatorControlPolicy.commands(Tier.VIEWER))
        assertTrue("resize" in SimulatorControlPolicy.commands(Tier.OPERATOR))
      }

      test("operator location commands accept place names and address metadata") {
        val byPlace =
          assertIs<Decision.Allowed>(
            check("""{"cmd":"location","place":"London"}""", tier = Tier.OPERATOR),
          )
        assertEquals(obj("""{"cmd":"location","place":"London"}"""), byPlace.command)
        val custom =
          assertIs<Decision.Allowed>(
            check(
              """{"cmd":"location","lat":51.5,"lng":-0.1,"locality":"London","country":"United Kingdom","countryCode":"GB","address":"10 Whitehall, London"}""",
              tier = Tier.OPERATOR,
            ),
          )
        assertEquals(
          obj(
            """{"cmd":"location","lat":51.5,"lng":-0.1,"locality":"London","country":"United Kingdom","countryCode":"GB","address":"10 Whitehall, London"}""",
          ),
          custom.command,
        )
        assertIs<Decision.Refused>(
          check("""{"cmd":"location","place":123}""", tier = Tier.OPERATOR),
        )
        assertIs<Decision.Refused>(
          check("""{"cmd":"location","place":"London"}""", tier = Tier.VIEWER),
        )
      }

      test("the app's storage is the operator's, by store name") {
        assertIs<Decision.Refused>(check("""{"cmd":"prefs","op":"list"}"""))
        assertIs<Decision.Refused>(check("""{"cmd":"db"}"""))
        val set =
          assertIs<Decision.Allowed>(
            check(
              """{"cmd":"prefs","op":"set","store":"sharedprefs","name":"com.example_preferences",""" +
                """"key":"onboarded","valueType":"boolean","value":true,"protoClass":"evil.Class"}""",
              tier = Tier.OPERATOR,
            ),
          )
        assertEquals(
          obj(
            """{"cmd":"prefs","op":"set","store":"sharedprefs","name":"com.example_preferences",""" +
              """"key":"onboarded","type":"boolean","value":true}""",
          ),
          set.command,
        )
        assertIs<Decision.Allowed>(
          check(
            """{"cmd":"prefs","op":"get","store":"mmkv","name":"mmkv.default"}""",
            tier = Tier.OPERATOR,
          ),
        )
        val stringSet =
          assertIs<Decision.Allowed>(
            check(
              """{"cmd":"prefs","op":"set","name":"tags","key":"t","valueType":"stringset","value":["a","b"]}""",
              tier = Tier.OPERATOR,
            ),
          )
        assertEquals(Json.parseToJsonElement("""["a","b"]"""), stringSet.command["value"])
        for (name in listOf("../../etc/passwd", "/data/x.db", ".hidden", "a/b", "")) {
          assertIs<Decision.Refused>(
            check("""{"cmd":"prefs","op":"get","name":"$name"}""", tier = Tier.OPERATOR),
            name,
          )
          assertIs<Decision.Refused>(
            check("""{"cmd":"db","name":"$name","sql":"SELECT 1"}""", tier = Tier.OPERATOR),
            name,
          )
        }
        assertIs<Decision.Allowed>(
          check("""{"cmd":"db","name":":memory:1","sql":"SELECT 1"}""", tier = Tier.OPERATOR),
        )
        val query =
          assertIs<Decision.Allowed>(
            check(
              """{"cmd":"db","name":"app.db","sql":"SELECT * FROM t WHERE id = ?","args":[3],""" +
                """"limit":50,"format":"sqlite3","dot":"schema"}""",
              tier = Tier.OPERATOR,
            ),
          )
        assertEquals(
          obj(
            """{"cmd":"db","name":"app.db","sql":"SELECT * FROM t WHERE id = ?","args":[3],"limit":50}""",
          ),
          query.command,
        )
      }

      test("a stored value too large for a long is kept as the number it is") {
        val big =
          assertIs<Decision.Allowed>(
            check(
              """{"cmd":"prefs","op":"set","name":"p","key":"k","valueType":"double","value":1e20}""",
              tier = Tier.OPERATOR,
            ),
          )
        assertEquals(1e20, (big.command["value"] as JsonPrimitive).content.toDouble())
        val whole =
          assertIs<Decision.Allowed>(
            check(
              """{"cmd":"prefs","op":"set","name":"p","key":"k","valueType":"long","value":5.0}""",
              tier = Tier.OPERATOR,
            ),
          )
        assertEquals("5", (whole.command["value"] as JsonPrimitive).content)
      }

      test("storage SQL cannot reach another file or load code") {
        for (sql in
          listOf(
            "ATTACH DATABASE '/etc/x' AS x",
            "attach '/tmp/a' as a",
            "DETACH x",
            "VACUUM INTO '/tmp/copy.db'",
            "SELECT load_extension('/tmp/x.so')",
          )) {
          assertIs<Decision.Refused>(
            check(
              """{"cmd":"db","name":"app.db","sql":"$sql","write":true}""",
              tier = Tier.OPERATOR,
            ),
            sql,
          )
        }
      }
    }
}

private class SimulatorControlPolicyFixture {
  val phone = listOf(SimulatorDevice.PHONE)

  val watch = listOf(SimulatorDevice.WATCH)

  val paired = listOf(SimulatorDevice.PHONE, SimulatorDevice.WATCH)

  fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

  fun check(
    text: String,
    devices: List<SimulatorDevice> = phone,
    tier: Tier = Tier.VIEWER,
  ) = SimulatorControlPolicy.check(obj(text), devices, tier)
}
