package ee.schimke.composeai.cli.simulator

import com.google.common.truth.Truth.assertThat
import de.infix.testBalloon.framework.core.testSuite
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertThrows
import org.junit.rules.TemporaryFolder

val AdbBridgeTest by testSuite {
  testFixture { AdbBridgeFixture() } closeWith
    {
      tmp.delete()
    } asContextForEach
    {
      test("ready reports the device, the app and what this backend can do") {
        val session = session()
        assertThat(session.exit).isEqualTo(0)
        val ready = session.lines.single()
        assertThat(ready.text("event")).isEqualTo("ready")
        assertThat(ready.text("backend")).isEqualTo("adb")
        assertThat(ready.text("engine")).isEqualTo("Android 13, Fake")
        assertThat(ready.text("activity")).isEqualTo("com.example/.Main")
        // Turned on its side, as `ROTATION_90` says.
        assertThat(ready.text("width")).isEqualTo("2400")
        assertThat(ready["display"]!!.jsonObject.text("rotation")).isEqualTo("90")
        assertThat(ready["startup"]!!.jsonObject.text("launchMs")).isEqualTo("239")
        val commands =
          ready["capabilities"]!!.jsonObject["commands"]!!.jsonArray.map {
            it.jsonPrimitive.content
          }
        assertThat(commands).containsAtLeast("screenshot", "tap", "touch", "uimode", "adb")
        assertThat(session.calls).contains("shell 'am' 'force-stop' 'com.example'")
        assertThat(session.calls.none { it.startsWith("uninstall") || "'clear'" in it }).isTrue()
      }

      test("an older Android is offered fewer commands, and refuses the others") {
        val state = tmp.newFolder().apply { File(this, "sdk").writeText("28") }
        val session =
          session("""{"id":1,"cmd":"touch","action":"down","x":1,"y":2}""", state = state)
        val commands = session.lines.first()["capabilities"]!!.jsonObject["commands"]!!.jsonArray
        assertThat(commands.map { it.jsonPrimitive.content }).containsNoneOf("touch", "uimode")
        assertThat(session.error(1)).contains("needs API 30")
      }

      test("it waits for a device that is still booting") {
        val state = tmp.newFolder().apply { File(this, "boots").writeText("no\n") }
        val session = session(state = state)
        assertThat(session.exit).isEqualTo(0)
        assertThat(session.logs).contains("waiting for S to boot")
      }

      test("an APK the device refuses ends the launch with the reason") {
        val state = tmp.newFolder().apply { File(this, "bad-apk").createNewFile() }
        val session = session(state = state, uninstall = true)
        assertThat(session.exit).isEqualTo(ApksimBridge.EXIT_NOT_STARTED)
        assertThat(session.lines).isEmpty()
        assertThat(session.logs).contains("INSTALL_FAILED_NO_MATCHING_ABIS")
        assertThat(session.calls.none { it.startsWith("uninstall") }).isTrue()
      }

      test("uninstall removes only an app that this launch installed") {
        assertThat(session(uninstall = true).calls).contains("uninstall com.example")
        val had = tmp.newFolder().apply { File(this, "had").createNewFile() }
        assertThat(session(state = had, uninstall = true).calls)
          .doesNotContain("uninstall com.example")
      }

      test("the screenshot and the tree come from the device, and a tap finds its node") {
        val png = File(tmp.root, "shot.png")
        val session =
          session(
            """{"id":1,"cmd":"screenshot","path":"${png.path}"}""",
            """{"id":2,"cmd":"tap","text":"Sign in"}""",
            """{"id":3,"cmd":"tap","text":"Nope"}""",
            """{"id":4,"cmd":"hierarchy"}""",
          )
        assertThat(session.result(1).text("height")).isEqualTo("2400")
        assertThat(png.length()).isEqualTo(24)
        assertThat(session.calls).contains("shell 'input' 'tap' '200' '230'")
        assertThat(session.error(3)).contains("no node matches")
        assertThat(session.result(4)["nodes"]!!.jsonArray).hasSize(3)
      }

      test("text is quoted for the device, and replace clears both sides of the cursor") {
        val session =
          session(
            """{"id":1,"cmd":"text","text":"it's 5%s\n"}""",
            """{"id":2,"cmd":"text","text":"x","replace":true}""",
            """{"id":3,"cmd":"text","text":"é"}""",
          )
        assertThat(session.calls)
          .containsAtLeast(
            "shell 'input' 'text' 'it'\\''s%s5%'",
            "shell 'input' 'text' 's'",
            "shell 'input' 'keyevent' 'KEYCODE_ENTER'",
          )
          .inOrder()
        assertThat(session.calls)
          .contains(
            "shell 'input' 'keyevent'" +
              " 'KEYCODE_DEL'".repeat(3) +
              " 'KEYCODE_FORWARD_DEL'".repeat(3),
          )
        assertThat(session.error(3)).contains("ASCII only")
      }

      test("the settings changed are put back as they were") {
        val session =
          session(
            """{"id":1,"cmd":"rotate","value":"landscape"}""",
            """{"id":2,"cmd":"rotate","value":"0"}""",
            """{"id":3,"cmd":"resize","widthDp":400,"heightDp":800}""",
            """{"id":4,"cmd":"uimode","night":"yes"}""",
          )
        assertThat(session.calls).contains("shell 'wm' 'size' '800x1600'")
        val end = session.calls.takeLast(5)
        assertThat(end)
          .containsExactly(
            "shell 'am' 'force-stop' 'com.example'",
            "shell 'settings' 'put' 'system' 'accelerometer_rotation' '1'",
            "shell 'settings' 'delete' 'system' 'user_rotation'",
            "shell 'wm' 'size' 'reset'",
            "shell 'cmd' 'uimode' 'night' 'auto'",
          )
          .inOrder()
      }

      test("an app in a window is given the screen, below what the device keeps free") {
        val state = tmp.newFolder().apply { File(this, "windowed").createNewFile() }
        val session =
          session("""{"id":1,"cmd":"resize","widthDp":400,"heightDp":800}""", state = state)
        val resizes = session.calls.filter { "'task' 'resize'" in it }
        // At the start, and again when the screen changes under it.
        val fitted =
          listOf(
            "shell 'am' 'task' 'resize' '7' '0' '0' '1080' '2300'",
            "shell 'am' 'task' 'resize' '7' '0' '63' '1080' '2300'",
          )
        assertThat(resizes).containsExactlyElementsIn(fitted + fitted).inOrder()
        assertThat("${session.lines.first()["capabilities"]}").contains("shows apps in windows")

        val fullscreen = session()
        assertThat(fullscreen.calls.none { "'task' 'resize'" in it }).isTrue()
        assertThat("${fullscreen.lines.first()["capabilities"]}").doesNotContain("windows")
      }

      test("landscape is wide on a screen that is wide to begin with") {
        val state =
          tmp.newFolder().apply { File(this, "size").writeText("Physical size: 2560x1411") }
        val session =
          session(
            """{"id":1,"cmd":"rotate","value":"portrait"}""",
            """{"id":2,"cmd":"rotate","value":"landscape"}""",
            state = state,
          )
        assertThat(session.calls.filter { "'put' 'system' 'user_rotation'" in it })
          .containsExactly(
            "shell 'settings' 'put' 'system' 'user_rotation' '1'",
            "shell 'settings' 'put' 'system' 'user_rotation' '0'",
          )
          .inOrder()
      }

      test("the log has the app's lines and nobody else's") {
        val session = session("""{"id":1,"cmd":"wait","ms":300}""", """{"id":2,"cmd":"logcat"}""")
        val lines = session.result(2)["lines"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertThat(lines)
          .containsExactly(
            "12-24 13:10:28.000  2141  2141 I App: hello",
            "12-24 13:10:28.001  2141  2141 E App: by number",
          )
          .inOrder()
        assertThat(session.logs).contains("hello")
        assertThat(session.calls).contains("logcat -v threadtime -v uid -T 12-24 13:10:00.000")
      }

      test("what am or this backend cannot do is an error that says so") {
        val session =
          session(
            """{"id":1,"cmd":"startActivity","component":"com.example/.Missing"}""",
            """{"id":2,"cmd":"location","latitude":1}""",
            """{"id":3,"cmd":"tap","x":1,"y":1,"display":2}""",
            """{"id":4,"cmd":"tap","x":1,"y":1,"wibble":2}""",
            """{"id":5,"cmd":"permissions","grant":["CAMERA"]}""",
            """{"id":6,"cmd":"adb","args":["shell","id"]}""",
            """{"id":7,"cmd":"quit"}""",
            """{"id":8,"cmd":"ping"}""",
          )
        assertThat(session.error(1)).contains("does not exist")
        assertThat(session.error(2)).contains("unknown command: location")
        assertThat(session.error(3)).contains("display")
        assertThat(session.error(4)).contains("wibble")
        assertThat(session.calls)
          .contains("shell 'pm' 'grant' 'com.example' 'android.permission.CAMERA'")
        assertThat(session.result(5)["permissions"]!!.jsonObject.text("android.permission.CAMERA"))
          .isEqualTo("granted")
        assertThat(session.calls).contains("shell id")
        assertThat(session.lines.none { it["id"]?.jsonPrimitive?.content == "8" }).isTrue()
      }

      test("the device is the one named, or the only one") {
        val state = tmp.newFolder()
        val adb = fakeAdb(state).path
        fun devices(vararg lines: String) =
          File(state, "devices").writeText("List of devices attached\n" + lines.joinToString("\n"))
        fun find(asked: String? = null, env: String? = null) =
          AdbDevice.find(asked, adb) { env }.serial

        devices("a\tdevice", "b\toffline")
        assertThat(find()).isEqualTo("a")
        assertThat(find(env = "c")).isEqualTo("c")
        assertThat(find("d", "c")).isEqualTo("d")
        devices("a\tdevice", "b\tdevice")
        assertThat(assertThrows(IllegalStateException::class.java) { find() })
          .hasMessageThat()
          .contains("--serial: a, b")
        devices("a\tunauthorized")
        assertThat(assertThrows(IllegalStateException::class.java) { find() })
          .hasMessageThat()
          .contains("a is unauthorized")
        devices()
        assertThat(assertThrows(IllegalStateException::class.java) { find() })
          .hasMessageThat()
          .contains("no device")
      }

      test("a launch takes this backend's options and refuses the simulator's by name") {
        val apk = tmp.newFile("a.apk").path
        val args = listOf(apk, "--backend", "adb", "--serial=S", "--fresh", "--control", "stdio")
        assertThat(AdbLaunch.asked(args)).isTrue()
        assertThat(AdbLaunch.asked(listOf(apk, "--backend", "watch=adb"))).isFalse()
        assertThat(AdbLaunch.parse(args)).isEqualTo(AdbLaunch(File(apk), "S", true, false))
        val refused =
          assertThrows(IllegalArgumentException::class.java) {
            AdbLaunch.parse(args + "--firebase")
          }
        assertThat(refused).hasMessageThat().contains("--firebase")
        assertThat(AdbLaunch.misplaced(listOf(apk, "--serial=S"))).contains("--backend adb only")
        assertThat(AdbLaunch.misplaced(listOf(apk, "--headless"))).isNull()
      }

      test("a full log counts only the lines it has dropped") {
        val log = ApksimLog(capacity = 2)
        listOf("a", "b").forEach(log::append)
        assertThat(log.dump(JsonObject(emptyMap())).text("next")).isEqualTo("2")
        log.append("c")
        val dump = log.dump(JsonObject(emptyMap()))
        assertThat(dump.text("next")).isEqualTo("3")
        assertThat(dump["lines"]!!.jsonArray.map { it.jsonPrimitive.content })
          .containsExactly("b", "c")
          .inOrder()
      }
    }
}

private class AdbBridgeFixture {
  val tmp = TemporaryFolder().apply { create() }

  /**
   * A stand-in for `adb` and the device behind it, answering as Android 13 on Waydroid did. Files
   * in [state] change it: `sdk`, `had` (the app is there already), `boots` (polls before it is up).
   */
  fun fakeAdb(state: File): File =
    File(tmp.newFolder(), "adb").apply {
      writeText(
        """
        #!/usr/bin/env bash
        state='${state.path}'
        [ "$1" = -s ] && shift 2
        echo "$*" >> "${'$'}state/calls"
        case "$*" in
          devices) cat "${'$'}state/devices" ;;
          install*) if [ -f "${'$'}state/bad-apk" ]; then echo "Failure [INSTALL_FAILED_NO_MATCHING_ABIS]"; else echo Success; fi ;;
          uninstall*) echo Success ;;
          "exec-out screencap -p") printf '\x89PNG\r\n\x1a\n\x00\x00\x00\x0dIHDR\x00\x00\x04\x38\x00\x00\x09\x60' ;;
          logcat*)
            echo "--------- beginning of main"
            echo "12-24 13:10:27.649  1000   630  1756 D System: not the app's"
            echo "12-24 13:10:28.000 u0_a126  2141  2141 I App: hello"
            echo "12-24 13:10:28.001 10126  2141  2141 E App: by number"
            touch "${'$'}state/logged"
            exec sleep 30 ;;
          *"'sys.boot_completed'")
            if [ -s "${'$'}state/boots" ]; then sed -i 1d "${'$'}state/boots"; else echo 1; fi ;;
          *"'ro.build.version.sdk'") cat "${'$'}state/sdk" 2>/dev/null || echo 33 ;;
          *"'ro.build.version.release'") echo 13 ;;
          *"'ro.product.model'") echo Fake ;;
          *"'ro.product.cpu.abilist'") echo x86_64,x86 ;;
          *"'pm' 'path'"*) [ -f "${'$'}state/had" ] && echo package:/data/app/base.apk ;;
          *"'pm' 'clear'"*) echo Success ;;
          *resolve-activity*) echo "priority=0"; echo com.example/.Main ;;
          *"'dumpsys' 'package'"*)
            echo "    userId=10126"
            echo "      android.permission.CAMERA: granted=true, flags=[ USER_SET ]" ;;
          *"'date'"*) echo "12-24 13:10:00.000" ;;
          *"'am'"*Missing*) echo "Error type 3"; echo "Error: Activity class does not exist." >&2 ;;
          *"'am' 'start'"*)
            # The log is followed before the app starts, so its lines are there by now.
            for _ in {1..100}; do [ -f "${'$'}state/logged" ] && break; sleep 0.05; done
            echo "Status: ok"; echo "TotalTime: 239" ;;
          *"uiautomator dump"*)
            echo "<?xml version='1.0'?><hierarchy rotation=\"0\"><node text=\"\" class=\"android.widget.FrameLayout\" bounds=\"[0,0][1080,2400]\"><node text=\"Sign in\" class=\"android.widget.Button\" resource-id=\"com.example:id/go\" clickable=\"true\" bounds=\"[100,200][300,260]\"/><node text=\"abc\" class=\"android.widget.EditText\" focused=\"true\" bounds=\"[0,300][300,360]\"/></node></hierarchy>" ;;
          *"wm size; echo"*)
            printf 'Physical size: 1080x2400\n-- next --\nPhysical density: 420\n-- next --\nNight mode: no\n-- next --\nmCurrentRotation=ROTATION_90\n' ;;
          *"'wm' 'density'") echo "Physical density: 320" ;;
          *"'wm' 'size'") cat "${'$'}state/size" 2>/dev/null || echo "Physical size: 1080x2400" ;;
          *"window displays"*mCurrentRotation*) echo mCurrentRotation=ROTATION_90 ;;
          *"am stack list"|*"'am' 'stack' 'list'")
            case "$*" in *"echo --"*) printf 'app=1080x2300\n-- next --\n' ;; esac
            if [ -f "${'$'}state/windowed" ]; then
              echo "RootTask id=1 bounds=[0,0][1080,2400] displayId=0 userId=0"
              echo " configuration={mWindowingMode=fullscreen mDisplayWindowingMode=freeform}"
              echo "  taskId=1: com.launcher/com.launcher.Home bounds=[0,0][1080,2400] userId=0"
              echo "RootTask id=7 bounds=[0,63][1080,2363] displayId=0 userId=0"
              echo " configuration={mWindowingMode=freeform mDisplayWindowingMode=freeform}"
              echo "  taskId=7: com.example/com.example.Main bounds=[0,63][1080,2363] userId=0"
              echo "  taskId=8: com.other/com.other.Main bounds=[5,5][100,100] userId=0"
            fi ;;
          *"'uimode' 'night'") echo "Night mode: auto" ;;
          *"'get' 'system' 'user_rotation'") echo null ;;
          *"'get' 'system' 'accelerometer_rotation'") echo 1 ;;
        esac
        exit 0
        """
          .trimIndent(),
      )
      setExecutable(true)
    }

  fun session(
    vararg requests: String,
    state: File = tmp.newFolder(),
    fresh: Boolean = false,
    uninstall: Boolean = false,
  ): Session {
    val out = ByteArrayOutputStream()
    val err = ByteArrayOutputStream()
    val bridge =
      AdbBridge(
        apk = File(tmp.newFolder(), "app.apk").apply { createNewFile() },
        device = AdbDevice("S", fakeAdb(state).path),
        fresh = fresh,
        uninstall = uninstall,
        packageName = "com.example",
        out = PrintStream(out, true),
        err = PrintStream(err, true),
      )
    val exit = bridge.run(requests.joinToString("\n").reader().buffered())
    return Session(
      exit,
      out.toString().lines().filter(String::isNotBlank).map {
        Json.parseToJsonElement(it).jsonObject
      },
      err.toString(),
      File(state, "calls").readLines(),
    )
  }

  fun JsonObject.text(key: String) = this[key]!!.jsonPrimitive.content
}

private class Session(
  val exit: Int,
  val lines: List<JsonObject>,
  val logs: String,
  val calls: List<String>,
) {
  fun reply(id: Int): JsonObject = lines.single { it["id"]?.jsonPrimitive?.content == "$id" }

  fun result(id: Int): JsonObject = reply(id)["result"]!!.jsonObject

  fun error(id: Int): String = reply(id)["error"]!!.jsonPrimitive.content
}
