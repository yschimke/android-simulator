package ee.schimke.composeai.cli.simulator

import com.google.common.truth.Truth.assertThat
import de.infix.testBalloon.framework.core.testSuite
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.PrintStream
import java.io.SequenceInputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.util.Base64
import java.util.Collections
import java.util.Enumeration
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertThrows
import org.junit.rules.TemporaryFolder

val ApksimBridgeTest by testSuite {
  testFixture { ApksimBridgeFixture() } closeWith
    {
      tmp.delete()
    } asContextForEach
    {
      test("ready reports the app, its display and startup once apksim says it is idle") {
        val session = session()
        val ready = session.lines.first()
        assertThat(ready["event"]!!.jsonPrimitive.content).isEqualTo("ready")
        assertThat(ready["backend"]!!.jsonPrimitive.content).isEqualTo("apksim")
        assertThat(ready["package"]!!.jsonPrimitive.content).isEqualTo("com.example")
        assertThat(ready["width"]!!.jsonPrimitive.content).isEqualTo("1080")
        val display = ready["display"]!!.jsonObject
        assertThat(display["profile"]!!.jsonPrimitive.content).isEqualTo("phone")
        assertThat(display["densityDpi"]!!.jsonPrimitive.content).isEqualTo("420")
        assertThat(display["widthDp"]!!.jsonPrimitive.content).isEqualTo("411")
        assertThat(display["heightDp"]!!.jsonPrimitive.content).isEqualTo("914")
        assertThat(ready["engine"]!!.jsonPrimitive.content).isEqualTo("droidsim 0.1.0-test")
        assertThat(ready["startup"]!!.jsonObject.keys)
          .containsExactly("bindMs", "totalMs", "idleMs")
        // The app's own output is the simulator's log, and closing stdin quits the app.
        assertThat(session.logs).contains("DROIDSIM-RUN idle")
        assertThat(session.calls).contains("ctl test quit")
      }

      test("ready's capabilities are the commands this engine has the means for") {
        val capabilities = session().lines.first()["capabilities"]!!.jsonObject
        val commands = capabilities["commands"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertThat(commands)
          .containsAtLeast("tap", "touch", "screenshot", "info", "uimode", "restart")
        // This stand-in's `help` lists no rotate, location or logcat.
        assertThat(commands).containsNoneOf("rotate", "location", "logcat", "fold")
        assertThat(capabilities["limits"]!!.jsonArray).isNotEmpty()
      }

      test("an engine without help is taken to have every command") {
        val commands = ApksimCapabilities.of("", listOf("tap", "location"))["commands"]!!.jsonArray
        assertThat(commands.map { it.jsonPrimitive.content }).containsExactly("location", "tap")
      }

      test("a finger's steps and a wheel reach apksim's input") {
        val session =
          session(
            """{"id":1,"cmd":"touch","action":"down","x":10.4,"y":20,"t":5}""",
            """{"id":2,"cmd":"touch","action":"move","pointers":[{"id":0,"x":11,"y":21}],"history":[[1,2,3]]}""",
            """{"id":3,"cmd":"touch","action":"pointerDown","x":1,"y":1}""",
            """{"id":4,"cmd":"scroll","x":5,"y":6,"vscroll":-1.5,"settleMs":0}""",
          )
        assertThat(session.calls)
          .containsAtLeast(
            "input --instance test down 10 20",
            "input --instance test move 11 21",
            "input --instance test scroll 5 6 -1.5 0.0",
          )
        assertThat(session.reply(3)["error"]!!.jsonPrimitive.content).contains("one finger")
      }

      test("the display's night mode, size and place are apksim's") {
        val session =
          session(
            """{"id":1,"cmd":"uimode","night":"yes"}""",
            """{"id":2,"cmd":"resize","widthDp":400,"heightDp":800}""",
            """{"id":3,"cmd":"location","lat":51.5,"lng":-0.1,"accuracy":5}""",
            """{"id":4,"cmd":"location","lat":51.5}""",
          )
        val display = session.reply(1)["result"]!!.jsonObject
        assertThat(display["night"]!!.jsonPrimitive.content).isEqualTo("true")
        assertThat(display["density"]!!.jsonPrimitive.content).isEqualTo("2.625")
        assertThat(session.reply(3)["result"]!!.jsonObject["lng"]!!.jsonPrimitive.content)
          .isEqualTo("-0.1")
        assertThat(session.reply(4)["ok"]!!.jsonPrimitive.content).isEqualTo("false")
        assertThat(session.calls)
          .containsAtLeast(
            "ctl test night yes",
            "ctl test resize 1050 2100",
            "ctl test location set 51.5 -0.1 0.0 5.0",
          )
      }

      test("a screenshot the caller already has is not sent again") {
        val first = session("""{"id":1,"cmd":"screenshot","format":"jpeg","quality":70}""").reply(1)
        val result = first["result"]!!.jsonObject
        assertThat(result["codec"]!!.jsonPrimitive.content).isEqualTo("png")
        val digest = result["digest"]!!.jsonPrimitive.content
        val again =
          session("""{"id":1,"cmd":"screenshot","ifNoneMatch":"$digest"}""")
            .reply(1)["result"]!!
            .jsonObject
        assertThat(again["unchanged"]!!.jsonPrimitive.content).isEqualTo("true")
        assertThat(again).doesNotContainKey("png")
      }

      test("a log read again is joined to the last, and counted from where a viewer was") {
        val log = ApksimLog(capacity = 4)
        fun line(n: Int) = "12-24 12:00:00.00$n  1  2 I Tag: line $n"
        fun dump(since: Int, vararg more: Pair<String, String>) =
          log.dump(
            buildJsonObject {
              put("since", since)
              more.forEach { (key, value) -> put(key, value) }
            },
          )
        fun messages(result: JsonObject) =
          result["entries"]!!.jsonArray.map { it.jsonObject["message"]!!.jsonPrimitive.content }
        log.update(listOf(line(1), line(2)))
        log.update(listOf(line(1), line(2), line(3)))
        assertThat(messages(dump(0))).containsExactly("line 1", "line 2", "line 3").inOrder()
        log.update((2..6).map(::line))
        val next = dump(3)
        assertThat(messages(next)).containsExactly("line 4", "line 5", "line 6").inOrder()
        assertThat(next["next"]!!.jsonPrimitive.content).isEqualTo("6")
        assertThat(messages(dump(0, "default" to "W"))).isEmpty()
        log.clear()
        log.update((2..6).map(::line))
        assertThat(messages(dump(0))).isEmpty()
      }

      test("qualifiers become an apksim profile") {
        val watch = ApksimProfiles.json("wear", "w192dp-h192dp-round-watch-xhdpi")
        assertThat(watch["width"]!!.jsonPrimitive.content).isEqualTo("384")
        assertThat(watch["densityDpi"]!!.jsonPrimitive.content).isEqualTo("320")
        assertThat(watch["round"]!!.jsonPrimitive.content).isEqualTo("true")
        assertThat(watch["deviceType"]!!.jsonPrimitive.content).isEqualTo("wear")
        val phone = ApksimProfiles.json("phone", "w411dp-h914dp-420dpi")
        assertThat(phone["height"]!!.jsonPrimitive.content).isEqualTo("2399")
        assertThrows(IllegalArgumentException::class.java) { ApksimProfiles.json("phone", "land") }
        assertThat(ApksimProfiles.of("tv", null)).isEqualTo("tv")
      }

      test("a tap by selector taps the matching node's center") {
        val session = session("""{"id":1,"cmd":"tap","text":"Sign in"}""")
        val result = session.reply(1)["result"]!!.jsonObject
        assertThat(result["x"]!!.jsonPrimitive.content).isEqualTo("200")
        assertThat(result["y"]!!.jsonPrimitive.content).isEqualTo("230")
        assertThat(session.calls).contains("input --instance test tap 200 230")
      }

      test("hierarchy and find skip nodes that are not shown") {
        val session =
          session(
            """{"id":1,"cmd":"hierarchy"}""",
            """{"id":2,"cmd":"find","selector":{"textContains":"hidden"}}""",
          )
        val nodes = session.reply(1)["result"]!!.jsonObject["nodes"]!!.jsonArray
        assertThat(nodes.map { it.jsonObject["text"]?.jsonPrimitive?.content })
          .containsExactly(null, "Sign in")
        assertThat(session.reply(2)["result"]!!.jsonObject["count"]!!.jsonPrimitive.content)
          .isEqualTo("0")
      }

      test("a screenshot answers base64 PNG and its size, or writes the path asked for") {
        val path = File(tmp.root, "shot.png")
        val session =
          session(
            """{"id":1,"cmd":"screenshot"}""",
            """{"id":2,"cmd":"screenshot","path":"$path"}""",
          )
        val inline = session.reply(1)["result"]!!.jsonObject
        assertThat(inline["width"]!!.jsonPrimitive.content).isEqualTo("1080")
        assertThat(inline["height"]!!.jsonPrimitive.content).isEqualTo("2400")
        assertThat(Base64.getDecoder().decode(inline["png"]!!.jsonPrimitive.content).size)
          .isEqualTo(24)
        assertThat(session.reply(2)["result"]!!.jsonObject["path"]!!.jsonPrimitive.content)
          .isEqualTo(path.absolutePath)
        assertThat(path.length()).isEqualTo(24)
      }

      test("keys, text with replace, and back go to apksim's input and ctl") {
        val session =
          session(
            """{"id":1,"cmd":"key","key":["KEYCODE_ENTER","TAB"]}""",
            """{"id":2,"cmd":"text","text":"hi","replace":true}""",
            """{"id":3,"cmd":"back"}""",
          )
        assertThat(session.calls)
          .containsAtLeast(
            "input --instance test key ENTER TAB",
            "input --instance test key CTRL+A DEL",
            "input --instance test text hi",
            "ctl test back",
          )
          .inOrder()
        assertThat(session.reply(3)["ok"]!!.jsonPrimitive.content).isEqualTo("true")
      }

      test("an unmapped command, a missing node and a not-running app are errors that name why") {
        val session =
          session(
            """{"id":1,"cmd":"fold"}""",
            """{"id":2,"cmd":"tap","text":"Nowhere"}""",
            """{"id":3,"cmd":"rotate","value":"landscape"}""",
          )
        fun error(id: Int) = session.reply(id)["error"]!!.jsonPrimitive.content
        assertThat(error(1)).contains("unknown command: fold (the apksim backend supports")
        assertThat(error(2)).contains("no node matches")
        assertThat(error(3)).contains("the app is not running")
        // The control channel's `value`, in apksim's degrees.
        assertThat(session.calls).contains("rotate --instance test 90")
      }

      test("startActivity and broadcast read the control channel's nested intent") {
        val session =
          session(
            """{"id":1,"cmd":"startActivity","intent":{"component":".Settings","extras":{"n":2,"on":true,"s":"x"}}}""",
            """{"id":2,"cmd":"broadcast","intent":{"action":"com.example.PING","data":"app://x"}}""",
          )
        assertThat(session.reply(1)["ok"]!!.jsonPrimitive.content).isEqualTo("true")
        assertThat(session.calls)
          .containsAtLeast(
            "am --instance test start -W -n com.example/.Settings --ei n 2 --ez on true --es s x",
            "am --instance test broadcast -a com.example.PING -d app://x",
          )
          .inOrder()
      }

      test("extras keep the control channel's types, and what am cannot carry is refused") {
        fun args(json: String) = ApksimBridge.extraArgs("k", Json.parseToJsonElement(json))
        assertThat(args("5000000000")).containsExactly("--el", "k", "5000000000").inOrder()
        assertThat(args("1.5")).containsExactly("--ed", "k", "1.5").inOrder()
        assertThat(args("""["a","b,c"]""")).containsExactly("--esa", "k", "a,b\\,c").inOrder()
        assertThat(args("""{"type":"float","value":1.5}""")).containsExactly("--ef", "k", "1.5")
        assertThat(args("""{"type":"uri","value":"app://x"}"""))
          .containsExactly("--eu", "k", "app://x")
        assertThat(args("""{"type":"int[]","value":[1,2]}""")).containsExactly("--eia", "k", "1,2")
        assertThat(args("""{"type":"null"}""")).containsExactly("--esn", "k")
        for (bad in listOf("null", "[1,2]", """{"a":1}""", """{"type":"bundle","value":{}}""")) {
          assertThrows(IllegalArgumentException::class.java) { args(bad) }
        }
      }

      test("a keep-data restart marks the instance, and only its own mark keeps the data") {
        val to = tmp.newFolder("snapshot")
        val session = session("""{"id":1,"cmd":"snapshotData","to":"${to.path}"}""")
        assertThat(session.reply(1)["ok"]!!.jsonPrimitive.content).isEqualTo("true")
        assertThat(ApksimBridge.keepsInstanceData(to, "test")).isTrue()
        assertThat(ApksimBridge.keepsInstanceData(to, "other")).isFalse()
        assertThat(ApksimBridge.keepsInstanceData(tmp.newFolder("backup"), "test")).isFalse()
        assertThat(ApksimBridge.keepsInstanceData(null, "test")).isFalse()
      }

      test("wait until still compares screenshots, within its time") {
        val session =
          session(
            """{"id":1,"cmd":"wait","until":"still","quietMs":100,"ms":5000}""",
            """{"id":2,"cmd":"wait","until":"idle"}""",
          )
        val result = session.reply(1)["result"]!!.jsonObject
        assertThat(result["still"]!!.jsonPrimitive.content).isEqualTo("true")
        assertThat(session.calls.count { it.startsWith("screenshot --instance test") }).isAtLeast(2)
        assertThat(session.reply(2)["error"]!!.jsonPrimitive.content).contains("until: still")
      }

      test("an intent keeps its type, package, categories and flags") {
        val session =
          session(
            """{"id":1,"cmd":"startActivity","intent":{"component":".Main","flags":["CLEAR_TOP",268435456]}}""",
            """{"id":2,"cmd":"broadcast","intent":{"action":"a.B","type":"text/plain","package":"com.example","categories":["c.D"],"flags":"RECEIVER_FOREGROUND"}}""",
            """{"id":3,"cmd":"broadcast","intent":{"action":"a.B","selector":{}}}""",
            """{"id":4,"cmd":"broadcast","intent":{"action":"a.B","flags":["NO_SUCH"]}}""",
          )
        assertThat(session.calls)
          .containsAtLeast(
            "am --instance test start -W -n com.example/.Main -f 335544320",
            "am --instance test broadcast -a a.B -t text/plain -p com.example -c c.D -f 268435456",
          )
          .inOrder()
        assertThat(session.reply(3)["error"]!!.jsonPrimitive.content).contains("selector")
        assertThat(session.reply(4)["error"]!!.jsonPrimitive.content).contains("NO_SUCH")
      }

      test("each session gets its own apksim instance") {
        val a = ApksimCli.uniqueInstance("android-simulator-watch")
        val b = ApksimCli.uniqueInstance("android-simulator-watch")
        assertThat(a).isNotEqualTo(b)
        assertThat(a).startsWith("android-simulator-watch-${ProcessHandle.current().pid()}-")
      }

      test("a swipe that holds first is a drag of down, moves and up") {
        val session =
          session("""{"id":1,"cmd":"swipe","x1":100,"y1":200,"x2":600,"y2":700,"holdMs":50}""")
        assertThat(session.reply(1)["ok"]!!.jsonPrimitive.content).isEqualTo("true")
        assertThat(session.calls)
          .containsAtLeast(
            "input --instance test down 100 200",
            "input --instance test move 200 300",
            "input --instance test move 600 700",
            "input --instance test up 600 700",
          )
          .inOrder()
        assertThat(session.calls.none { it.startsWith("input --instance test swipe") }).isTrue()
      }

      test("a long-pressed key is held, and fields the backend cannot honour are refused") {
        val session =
          session(
            """{"id":1,"cmd":"key","key":"ENTER","longPress":true}""",
            """{"id":2,"cmd":"screenshot","square":true}""",
            """{"id":3,"cmd":"back","display":2}""",
            """{"id":4,"cmd":"back","display":0}""",
            """{"id":5,"cmd":"startActivity","intent":{"component":".Main"},"forceStop":true,"savedState":"x"}""",
            """{"id":7,"cmd":"logcat","tail":1}""",
          )
        assertThat(session.calls)
          .containsAtLeast(
            "input --instance test keydown ENTER",
            "input --instance test keyup ENTER",
          )
          .inOrder()
        assertThat(session.reply(2)["error"]!!.jsonPrimitive.content)
          .contains("does not take square")
        assertThat(session.reply(3)["error"]!!.jsonPrimitive.content).contains("one display")
        assertThat(session.reply(4)["ok"]!!.jsonPrimitive.content).isEqualTo("true")
        assertThat(session.reply(5)["error"]!!.jsonPrimitive.content)
          .contains("does not take forceStop, savedState")
        val log = session.reply(7)["result"]!!.jsonObject["lines"]!!.jsonArray
        assertThat(log.map { it.jsonPrimitive.content }).containsExactly("two")
      }

      test("every command the backend maps names the fields it takes") {
        for (cmd in ApksimBridge.SUPPORTED) {
          ApksimBridge.checkFields(cmd, buildJsonObject { put("cmd", cmd) })
        }
        assertThrows(IllegalArgumentException::class.java) {
          ApksimBridge.checkFields("tap", buildJsonObject { put("vision", true) })
        }
      }

      test("a command that stalls with its output open still times out") {
        val android =
          tmp.newFile("android-stall").apply {
            writeText("#!/usr/bin/env bash\necho started\nexec sleep 30\n")
            setExecutable(true)
          }
        val started = System.nanoTime()
        val run = ApksimCli(android.path).run(listOf("ctl", "x", "windows"), timeoutMs = 500)
        assertThat(run.exit).isEqualTo(124)
        assertThat(System.nanoTime() - started).isLessThan(10_000_000_000L)
      }

      test("the app's way to the network is its VM's own options") {
        val android =
          tmp.newFile("android-options").apply {
            writeText("#!/usr/bin/env bash\necho \"\$DROIDSIM_VM_OPTIONS\"\n")
            setExecutable(true)
          }
        val cli = ApksimCli(android.path, JailProxy.properties(4321))
        val options = cli.run(listOf("version"), timeoutMs = 5_000).stdoutText().trim().split(" ")
        assertThat(options).containsAtLeastElementsIn(JailProxy.properties(4321))
      }

      test("the apksim escape hatch runs any subcommand") {
        val session = session("""{"id":1,"cmd":"apksim","args":["logcat","-t","2"]}""")
        val result = session.reply(1)["result"]!!.jsonObject
        assertThat(result["exit"]!!.jsonPrimitive.content).isEqualTo("0")
        assertThat(result["stdout"]!!.jsonPrimitive.content).isEqualTo("one\ntwo\n")
      }

      test("a launch that never becomes idle is reported as not started") {
        val state = tmp.newFolder()
        val android =
          tmp.newFile("android-crash").apply {
            writeText(
              """
              #!/usr/bin/env bash
              shift 3
              case "$1" in
                version) echo "droidsim 0.1.0-test" ;;
                *) echo "Failure [INSTALL_PARSE_FAILED_NO_CERTIFICATES]"; exit 2 ;;
              esac
              """
                .trimIndent(),
            )
            setExecutable(true)
          }
        val err = ByteArrayOutputStream()
        val code =
          ApksimBridge(
              tmp.newFile("bad.apk"),
              "test",
              emptyList(),
              ApksimCli(android.path),
              null,
              PrintStream(ByteArrayOutputStream(), true),
              PrintStream(err, true),
              onAppExit = {},
            )
            .run("".reader().buffered())
        assertThat(code).isEqualTo(ApksimBridge.EXIT_NOT_STARTED)
        assertThat(err.toString()).contains("INSTALL_PARSE_FAILED_NO_CERTIFICATES")
        assertThat(err.toString()).contains("the app could not start")
        assertThat(state.list()).isEmpty()
      }

      test("commands go over apksim's control socket when it is there") {
        val state = tmp.newFolder()
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val socket = fakeSocket(state, lines)
        val session =
          session(
            socket,
            state,
            """{"id":1,"cmd":"tap","text":"Sign in"}""",
            """{"id":2,"cmd":"screenshot"}""",
            """{"id":3,"cmd":"text","text":"say \"hi\" twice"}""",
            """{"id":4,"cmd":"startActivity","intent":{"component":".Other","extras":{"k":"a b"}}}""",
            """{"id":5,"cmd":"back"}""",
            """{"id":6,"cmd":"rotate","value":"landscape"}""",
          )
        assertThat(session.lines.first()["transport"]!!.jsonPrimitive.content).isEqualTo("socket")
        assertThat(lines).contains("input tap 200 230")
        val png = session.reply(2)["result"]!!.jsonObject["png"]!!.jsonPrimitive.content
        assertThat(Base64.getDecoder().decode(png)).isEqualTo(PNG)
        // As `android apksim` writes them: text as a JSON string, `am`'s arguments as a JSON array.
        assertThat(lines).contains("""input text "say \"hi\" twice"""")
        assertThat(lines)
          .contains("""am ["start","-W","-n","com.example/.Other","--es","k","a b"]""")
        assertThat(session.reply(5)["error"]!!.jsonPrimitive.content)
          .contains("no resumed activity")
        assertThat(lines).contains("rotate 90")
        assertThat(lines).contains("quit")
        // Only the launch and `version` used the CLI.
        assertThat(
            session.calls.filterNot {
              it == "version" || it.endsWith(".apk --instance test --headless")
            },
          )
          .isEmpty()
      }

      test("a nested selector with a condition apksim cannot test is refused, not weakened") {
        val session =
          session(
            """{"id":1,"cmd":"tap","selector":{"text":"Sign in","enabled":true}}""",
            """{"id":2,"cmd":"tap","selector":{"text":"Sign in"}}""",
          )
        assertThat(session.reply(1)["error"]!!.jsonPrimitive.content)
          .contains("cannot select by enabled")
        assertThat(session.calls.count { it.startsWith("input --instance test tap") }).isEqualTo(1)
        assertThat(session.reply(2)["ok"]!!.jsonPrimitive.content).isEqualTo("true")
      }

      test("restart starts the app again in its instance, fresh when keepData is false") {
        val session =
          session(
            """{"id":1,"cmd":"restart","keepData":false,"settle":false}""",
            """{"id":2,"cmd":"restart","settle":false}""",
            """{"id":3,"cmd":"tap","x":1,"y":2}""",
          )
        val first = session.reply(1)["result"]!!.jsonObject
        assertThat(first["keptData"]!!.jsonPrimitive.content).isEqualTo("false")
        assertThat(first["info"]!!.jsonObject["package"]!!.jsonPrimitive.content)
          .isEqualTo("com.example")
        assertThat(session.reply(2)["result"]!!.jsonObject["keptData"]!!.jsonPrimitive.content)
          .isEqualTo("true")
        assertThat(session.reply(3)["ok"]!!.jsonPrimitive.content).isEqualTo("true")
        val launches = session.calls.filter { it.contains("app.apk --instance test") }
        assertThat(launches).hasSize(3)
        assertThat(launches[1]).endsWith("--headless --fresh")
        assertThat(launches[2]).endsWith("--headless")
        assertThat(session.calls.count { it == "ctl test quit" }).isEqualTo(3)
        assertThat(session.lines.count { it["event"]?.jsonPrimitive?.content == "restarted" })
          .isEqualTo(2)
        // A restart's stop is not the app ending: any exit is the last app's, as stdin closes.
        assertThat(session.lines.count { it["event"]?.jsonPrimitive?.content == "exit" })
          .isAtMost(1)
      }

      test("with keepAlive the app ending leaves the bridge waiting for a restart") {
        val exits = mutableListOf<Int>()
        val session =
          session(
            null,
            tmp.newFolder(),
            // The app ends by itself, as when Back finishes its last activity.
            """{"id":1,"cmd":"apksim","args":["ctl","test","quit"]}""",
            UNTIL + "exit",
            """{"id":2,"cmd":"wait","until":"still","ms":300}""",
            """{"id":3,"cmd":"tap","x":1,"y":2}""",
            """{"id":4,"cmd":"restart","keepData":false,"settle":false}""",
            """{"id":5,"cmd":"tap","x":1,"y":2}""",
            // A refused quit ends nothing; an accepted one ends the bridge, before request 8.
            """{"id":6,"cmd":"quit","display":1}""",
            """{"id":7,"cmd":"quit"}""",
            """{"id":8,"cmd":"ping"}""",
            keepAlive = true,
            exits = exits,
          )
        assertThat(exits).isEmpty()
        // The app ending by itself (and perhaps the restarted one's, as stdin closes).
        assertThat(session.lines.count { it["event"]?.jsonPrimitive?.content == "exit" }).isIn(1..2)
        assertThat(session.reply(3)["error"]!!.jsonPrimitive.content).contains("restart it")
        assertThat(session.reply(4)["ok"]!!.jsonPrimitive.content).isEqualTo("true")
        assertThat(session.reply(5)["ok"]!!.jsonPrimitive.content).isEqualTo("true")
        assertThat(session.reply(6)["ok"]!!.jsonPrimitive.content).isEqualTo("false")
        assertThat(session.reply(7)["ok"]!!.jsonPrimitive.content).isEqualTo("true")
        assertThat(session.lines.none { it["id"]?.jsonPrimitive?.content == "8" }).isTrue()
      }

      test("with relaunch an app that finishes is started again, its data kept") {
        val state = tmp.newFolder()
        val exits = mutableListOf<Int>()
        val session =
          session(
            null,
            state,
            """{"id":1,"cmd":"apksim","args":["ctl","test","quit"]}""",
            UNTIL + "restarted",
            """{"id":4,"cmd":"tap","x":1,"y":2}""",
            relaunch = true,
            exits = exits,
          )
        assertThat(session.lines.count { it["event"]?.jsonPrimitive?.content == "restarted" })
          .isEqualTo(1)
        assertThat(session.reply(4)["ok"]!!.jsonPrimitive.content).isEqualTo("true")
        assertThat(File(state, "launches").readText().trim()).isEqualTo("2")
        assertThat(session.calls.none { "--fresh" in it }).isTrue()
      }

      test("with relaunch a quit still ends the app") {
        val state = tmp.newFolder()
        val exits = mutableListOf<Int>()
        session(
          null,
          state,
          """{"id":1,"cmd":"quit"}""",
          """{"id":2,"cmd":"apksim","args":["version"]}""",
          UNTIL + "exit",
          relaunch = true,
          exits = exits,
        )
        assertThat(exits).containsExactly(0)
        assertThat(File(state, "launches").readText().trim()).isEqualTo("1")
      }

      test("a log read from a cursor holds every line since") {
        val log = ApksimLog()
        val lines = (1..500).map { "line $it" }
        log.update(lines)
        val dump = log.dump(buildJsonObject { put("since", 1) })
        assertThat(dump["lines"]!!.jsonArray).hasSize(499)
      }

      test("with relaunch an app that cannot start again ends the bridge") {
        val state = tmp.newFolder()
        File(state, "fail-launch-2").createNewFile()
        val exits = mutableListOf<Int>()
        val session =
          session(
            null,
            state,
            """{"id":1,"cmd":"apksim","args":["ctl","test","quit"]}""",
            UNTIL + "exit",
            relaunch = true,
            exits = exits,
          )
        val exit = session.lines.single { it["event"]?.jsonPrimitive?.content == "exit" }
        assertThat(exit["reason"]!!.jsonPrimitive.content).contains("could not start again")
        assertThat(exits).containsExactly(2)
      }

      test("with keepAlive a restart that does not start leaves the app stopped and quit ends") {
        val state = tmp.newFolder()
        File(state, "fail-launch-2").createNewFile()
        val session =
          session(
            null,
            state,
            """{"id":1,"cmd":"restart","settle":false}""",
            """{"id":2,"cmd":"tap","x":1,"y":2}""",
            """{"id":3,"cmd":"quit"}""",
            """{"id":4,"cmd":"ping"}""",
            keepAlive = true,
          )
        assertThat(session.reply(1)["error"]!!.jsonPrimitive.content)
          .contains("did not become idle")
        assertThat(session.reply(2)["error"]!!.jsonPrimitive.content).contains("restart it")
        assertThat(session.reply(3)["ok"]!!.jsonPrimitive.content).isEqualTo("true")
        assertThat(session.lines.none { it["id"]?.jsonPrimitive?.content == "4" }).isTrue()
      }

      test("a held swipe over the socket paces its moves over durationMs") {
        val state = tmp.newFolder()
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val times = Collections.synchronizedList(mutableListOf<Long>())
        val socket = fakeSocket(state, lines, times)
        session(
          socket,
          state,
          """{"id":1,"cmd":"swipe","x1":0,"y1":0,"x2":0,"y2":400,"steps":4,"durationMs":400}""",
        )
        val down = lines.indexOf("input down 0 0")
        val up = lines.indexOf("input up 0 400")
        assertThat(lines.subList(down + 1, up))
          .containsExactly(
            "input move 0 100",
            "input move 0 200",
            "input move 0 300",
            "input move 0 400",
          )
          .inOrder()
        assertThat((times[up] - times[down]) / 1_000_000).isAtLeast(400L)
      }

      test("a socket that cannot be reached falls back to the CLI") {
        val state = tmp.newFolder()
        // A socket file nobody listens on: as a crashed engine leaves it.
        val socket = File(tmp.newFolder(), "control.sock")
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use {
          it.bind(UnixDomainSocketAddress.of(socket.toPath()))
        }
        assertThat(socket.exists()).isTrue()
        val session = session(socket, state, """{"id":1,"cmd":"tap","x":5,"y":6}""")
        assertThat(session.reply(1)["ok"]!!.jsonPrimitive.content).isEqualTo("true")
        assertThat(session.calls).contains("input --instance test tap 5 6")
        assertThat(session.logs).contains("using `android apksim` from now on")
      }

      test("input that the socket line cannot carry goes through the CLI") {
        assertThat(ApksimControl.inputLine(listOf("tap", "1", "2"))).isEqualTo("input tap 1 2")
        assertThat(ApksimControl.inputLine(listOf("text", "a\nb")))
          .isEqualTo("input text \"a\\nb\"")
        assertThat(ApksimControl.inputLine(listOf("key", "A B"))).isNull()
        assertThat(ApksimControl.amLine(listOf("start", "-n", "a/.B")))
          .isEqualTo("""am ["start","-n","a/.B"]""")
      }
    }
}

/** Before an event's name, in place of a request: a fixed wait is too short on a busy machine. */
private const val UNTIL = "until "

private fun <T> Iterator<T>.asEnumeration(): Enumeration<T> =
  object : Enumeration<T> {
    override fun hasMoreElements(): Boolean = hasNext()

    override fun nextElement(): T = next()
  }

private class ApksimBridgeFixture {
  val tmp = TemporaryFolder().apply { create() }

  /**
   * A stand-in for `android`: `apksim -- version`, a launch that reports itself idle and runs until
   * `ctl quit`, and the `ctl`, `input`, `screenshot` and `logcat` subcommands the bridge calls.
   */
  fun fakeAndroid(state: File): File =
    File(tmp.newFolder(), "android").apply {
      writeText(
        """
        #!/usr/bin/env bash
        shift 3   # --no-metrics apksim --
        state='${state.path}'
        echo "$*" >> "${'$'}state/calls"
        case "$1" in
          version) echo "droidsim 0.1.0-test" ;;
          ctl)
            case "$3" in
              windows) echo '{"display":"0 0 1080 2400","rotation":0,"windows":[{"id":1}]}' ;;
              dump-views) echo '{"windows":[{"title":"app/.Main","root":{"class":"android.widget.FrameLayout","bounds":[0,0,1080,2400],"shown":true,"children":[
                {"virtual":true,"class":"android.widget.TextView","bounds":[100,200,300,260],"shown":true,"text":"Sign in","clickable":true},
                {"class":"android.widget.TextView","bounds":[0,0,10,10],"shown":false,"text":"Hidden"}]}}]}' ;;
              back) echo "back -> app/.Main" ;;
              help) printf 'windows  JSON\n             more of it\ninput tap X Y   touch\nscreenshot  PNG\nnight [yes|no]  mode\nquit  exit\n' ;;
              night) echo "Night mode: auto (configuration night=yes)" ;;
              "location state") echo '{"enabled":true,"position":{"latitude":51.5,"longitude":-0.1,"altitude":10,"accuracy":5}}' ;;
              resize*) echo "display -> resized" ;;
              quit) touch "${'$'}state/quit"; echo "bye" ;;
            esac ;;
          input) echo "${'$'}4 ${'$'}5 ${'$'}6 handled" ;;
          screenshot)
            printf '\x89PNG\r\n\x1a\n\x00\x00\x00\x0dIHDR\x00\x00\x04\x38\x00\x00\x09\x60' > "${'$'}4" ;;
          logcat) printf 'one\ntwo\n' ;;
          am) echo "Starting: ${'$'}*" ;;
          rotate) echo "rotation ${'$'}4"; exit 3 ;;
          *.apk)
            rm -f "${'$'}state/quit"
            n=${'$'}(( ${'$'}(cat "${'$'}state/launches" 2>/dev/null || echo 0) + 1 ))
            echo ${'$'}n > "${'$'}state/launches"
            if [ -f "${'$'}state/fail-launch-${'$'}n" ]; then echo "Failure [boom]"; exit 2; fi
            echo "droidsim: com.example: profile phone: 1080x2400 @420dpi (411x914 dp)"
            echo "DROIDSIM-RUN entry component=com.example/.Main how=MAIN/LAUNCHER"
            echo "DROIDSIM-RUN bound pkg=com.example bind_ms=12 total_ms=34"
            echo "DROIDSIM-RUN idle component=com.example/.Main state=RESUMED idle_ms=56"
            while [ ! -f "${'$'}state/quit" ]; do sleep 0.05; done
            echo "DROIDSIM-RUN exit status=0" ;;
        esac
        """
          .trimIndent(),
      )
      setExecutable(true)
    }

  /** Runs [requests] in turn; one that begins with [UNTIL] waits for that event instead. */
  fun session(vararg requests: String): ApksimBridgeSession =
    session(null, tmp.newFolder(), *requests)

  fun session(
    socket: File?,
    state: File,
    vararg requests: String,
    keepAlive: Boolean = false,
    exits: MutableList<Int> = mutableListOf(),
    relaunch: Boolean = false,
  ): ApksimBridgeSession {
    val out = ByteArrayOutputStream()
    val err = ByteArrayOutputStream()
    val bridge =
      ApksimBridge(
        apk = File(tmp.newFolder(), "app.apk").apply { createNewFile() },
        instance = "test",
        launchFlags = listOf("--headless"),
        cli = ApksimCli(fakeAndroid(state).path),
        controlSocket = socket,
        out = PrintStream(out, true),
        err = PrintStream(err, true),
        onAppExit = { exits += it },
        keepAlive = keepAlive,
        relaunch = relaunch,
        relaunchAfterMs = 0,
      )
    // Asked for one at a time, so a client that waits keeps its end open meanwhile, as a real one.
    val input =
      requests
        .asSequence()
        .map { request ->
          if (request.startsWith(UNTIL)) {
            awaitEvent(out, request.removePrefix(UNTIL), exits.takeUnless { keepAlive })
            InputStream.nullInputStream()
          } else "$request\n".byteInputStream()
        }
        .iterator()
    val code = bridge.run(SequenceInputStream(input.asEnumeration()).bufferedReader())
    assertThat(code).isEqualTo(0)
    return ApksimBridgeSession(
      out.toString().lines().filter(String::isNotBlank).map {
        Json.parseToJsonElement(it).jsonObject
      },
      err.toString(),
      File(state, "calls").readLines(),
    )
  }

  /** Until the bridge has said [event] and, for an `exit`, told [exits] of it. */
  private fun awaitEvent(out: ByteArrayOutputStream, event: String, exits: List<Int>?) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
    while (
      "\"event\":\"$event\"" !in out.toString() || (event == "exit" && exits?.isEmpty() == true)
    ) {
      check(System.nanoTime() < deadline) { "no $event event in 30 s: $out" }
      Thread.sleep(10)
    }
  }

  /**
   * A stand-in for apksim's control socket: each line it reads goes to [lines], and it answers as
   * the engine does, `OK <length>` and the payload or one `ERR` line. `quit` ends the fake app.
   */
  fun fakeSocket(
    state: File,
    lines: MutableList<String>,
    times: MutableList<Long> = mutableListOf(),
  ): File {
    val socket = File(tmp.newFolder(), "control.sock")
    val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
    server.bind(UnixDomainSocketAddress.of(socket.toPath()))
    thread(isDaemon = true) {
      while (true) {
        val channel = runCatching { server.accept() }.getOrNull() ?: break
        thread(isDaemon = true) {
          val input = Channels.newInputStream(channel).bufferedReader()
          val output = Channels.newOutputStream(channel)
          fun ok(payload: ByteArray) {
            output.write("OK ${payload.size}\n".toByteArray() + payload)
            output.flush()
          }
          for (line in input.lineSequence()) {
            times += System.nanoTime()
            lines += line
            when {
              line == "windows" ->
                ok("""{"display":"0 0 1080 2400","rotation":0,"windows":[]}""".toByteArray())
              line == "dump-views" ->
                ok(
                  ("""{"windows":[{"title":"app/.Main","root":{"class":"V","bounds":[0,0,1080,2400],""" +
                      """"shown":true,"children":[{"class":"T","bounds":[100,200,300,260],""" +
                      """"shown":true,"text":"Sign in","clickable":true}]}}]}""")
                    .toByteArray(),
                )
              line == "screenshot" -> ok(PNG)
              line == "back" -> {
                output.write("ERR no resumed activity\n".toByteArray())
                output.flush()
              }
              line == "quit" -> {
                ok("bye\n".toByteArray())
                File(state, "quit").createNewFile()
              }
              else -> ok("$line handled\n".toByteArray())
            }
          }
        }
      }
    }
    return socket
  }
}

private class ApksimBridgeSession(
  val lines: List<JsonObject>,
  val logs: String,
  val calls: List<String>,
) {
  fun reply(id: Int): JsonObject = lines.single { it["id"]?.jsonPrimitive?.content == "$id" }
}

private val PNG =
  byteArrayOf(
    0x89.toByte(),
    0x50,
    0x4e,
    0x47,
    0x0d,
    0x0a,
    0x1a,
    0x0a,
    0,
    0,
    0,
    0x0d,
    0x49,
    0x48,
    0x44,
    0x52,
    0,
    0,
    0x04,
    0x38,
    0,
    0,
    0x09,
    0x60,
  )
