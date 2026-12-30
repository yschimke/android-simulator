package ee.schimke.composeai.simulator.launch

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.launch.sandbox.Bubblewrap
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

val AppSimulatorAgloseTest by testSuite {
  testFixture { AppSimulatorAgloseFixture() } closeWith
    {
      cleanUp()
    } asContextForEach
    {
      test("it needs an installed apksim, a jail and the command") {
        val apksim = File(root, "apksim-build").also(File::mkdirs)
        assertEquals("no apksim is installed for it", reason(host(null)))
        assertTrue("needs a sandbox" in reason(host(apksim, sandboxed = false))!!)
        assertTrue("no command" in reason(host(apksim))!!)
        File(root, "lib").mkdirs()
        File(root, "lib/cli.jar").writeText("")
        assertTrue("has no apksim" in reason(host(apksim))!!)
        File(apksim, "apksim").apply { writeText("") }.setExecutable(true)
        assertNull(reason(host(apksim)))
      }

      test("the launch is told the device, and the display of one that can have any") {
        assertEquals(listOf("--form-factor", "phone"), options(AppSimulatorDevice.PHONE, null))
        assertEquals(
          listOf("--form-factor", "phone", "--device", "tablet"),
          options(AppSimulatorDevice.PHONE, AppSimulatorDeviceSetup(preset = "tablet")),
        )
        val display = AppSimulatorDeviceSetup(qualifiers = "w192dp-h192dp-round-watch-xhdpi")
        assertEquals(
          listOf("--form-factor", "wear", "--qualifiers", "w192dp-h192dp-round-watch-xhdpi"),
          options(AppSimulatorDevice.WATCH, display),
        )
        assertEquals(listOf("--form-factor", "car"), options(AppSimulatorDevice.CAR, display))
      }

      test("a phone has a home screen when the build has one") {
        val apksim = File(root, "with-home").also(File::mkdirs)
        assertEquals(false, AppSimulatorAglose.hasHomeScreen(host(apksim)))
        val script = File(apksim, "apksim").apply { writeText("--launcher) wearHome ;;") }
        assertEquals(false, AppSimulatorAglose.hasHomeScreen(host(apksim)))
        script.writeText("--launcher) EXTRA+=(\"-Dapksim.home=true\") ;;")
        assertTrue(AppSimulatorAglose.hasHomeScreen(host(apksim)))
        val command = command(AppSimulatorDevice.PHONE, null, systemUi = true)
        assertTrue("--launcher" in command)
        assertTrue("--launcher" !in command(AppSimulatorDevice.PHONE, null))
      }

      test("the app is on the session's network, through the jail's proxy") {
        fun network(kind: String?) = options(AppSimulatorDevice.CAR, null, network = kind).drop(2)
        assertEquals(emptyList(), network(null))
        assertEquals(listOf("--network", "offline"), network("offline"))
        assertEquals(listOf("--network", "cellular"), network("cellular"))
        assertEquals(listOf("--network", "wifi"), network("vpn"), "one apksim does not start on")
        val property = "-D${SimulatorJvm.PROPERTY_PROXY_SOCKET}=/work/proxy.sock"
        assertTrue(property in command(AppSimulatorDevice.CAR, null, "wifi", "/work/proxy.sock"))
        val none = command(AppSimulatorDevice.CAR, null, "wifi", null)
        assertTrue(none.none { SimulatorJvm.PROPERTY_PROXY_SOCKET in it })
      }

      test("a session may be paused for as long as it takes") {
        val command = command(AppSimulatorDevice.PHONE, null)
        assertEquals("0", command[command.indexOf("--anr-timeout") + 1])
      }

      test("a device's state is there from the start") {
        val command = command(AppSimulatorDevice.PHONE, null, state = File("/work/home/state.json"))
        assertEquals("/work/home/state.json", command[command.indexOf("--state") + 1])
        assertTrue("--state" !in command(AppSimulatorDevice.PHONE, null))
      }

      test("what it lacks to set a device up is known before there is one") {
        fun lacks(command: String, vararg arguments: String) =
          AppSimulatorAglose.lacks(command, JsonObject(arguments.associateWith { JsonNull }))
        assertNull(lacks("battery", "level", "plugged"))
        assertNull(lacks("genai", "status", "rules"))
        // The app's own model server is not reached from here.
        assertEquals("`endpoint` in `genai`", lacks("genai", "status", "endpoint"))
        assertEquals("`gps`", lacks("gps", "op"))
        fun bluetooth(op: String) =
          AppSimulatorAglose.lacks("bluetooth", JsonObject(mapOf("op" to JsonPrimitive(op))))
        assertNull(bluetooth("connect"))
        assertEquals("`advertise` in `bluetooth`", bluetooth("advertise"), "a BLE peripheral")
        fun network(vararg arguments: Pair<String, JsonPrimitive>) =
          AppSimulatorAglose.lacks("network", JsonObject(mapOf(*arguments)))
        assertNull(network("mode" to JsonPrimitive("cellular"), "kbps" to JsonPrimitive(100)))
        assertEquals("`vpn` in `network`", network("mode" to JsonPrimitive("vpn")))
        assertEquals(
          "`kbps` of an offline `network`",
          network("mode" to JsonPrimitive("offline"), "kbps" to JsonPrimitive(100)),
        )
      }

      test("a watch face without code is given the runtime that draws it") {
        val runtime = File("/opt/dwf/runtime.apk")
        val command = command(AppSimulatorDevice.WATCH, null, dwfRuntime = runtime)
        assertEquals(runtime.path, command[command.indexOf("--dwf-runtime") + 1])
        assertTrue("--dwf-runtime" !in command(AppSimulatorDevice.WATCH, null))
      }

      test("a phone and its watch meet on a socket of the session's") {
        val shared = File("/work/s")
        val phone = AppSimulatorAglose.peer(AppSimulatorDevice.PHONE, shared)
        assertEquals("listen:/work/s/dl.sock", phone)
        assertEquals(
          "connect:/work/s/dl.sock",
          AppSimulatorAglose.peer(AppSimulatorDevice.WATCH, shared),
        )
        val command = command(AppSimulatorDevice.PHONE, null, peer = phone)
        assertEquals(phone, command[command.indexOf("--peer") + 1])
        assertTrue("--peer" !in command(AppSimulatorDevice.PHONE, null))
        fun watch(network: String?) =
          AppSimulatorAglose.network(
            AppSimulatorLaunch(
              mapOf(
                AppSimulatorDevice.PHONE to File(root, "p.apk"),
                AppSimulatorDevice.WATCH to File(root, "w.apk"),
              ),
              network = network,
            ),
            AppSimulatorDevice.WATCH,
          )
        assertEquals("wifi", watch("cellular"), "through its phone")
        assertEquals("offline", watch("offline"))
        assertNull(watch(null))
      }

      test("one app on one device it can be, or a phone and a watch") {
        val phone = AppSimulatorDevice.PHONE to File(root, "p.apk")
        val watch = AppSimulatorDevice.WATCH to File(root, "w.apk")
        val quest = AppSimulatorDevice.QUEST to File(root, "q.apk")
        assertFailsWith<IllegalArgumentException> {
          AppSimulatorAglose.start(
            AppSimulatorLaunch(mapOf(phone, AppSimulatorDevice.TV to File(root, "t.apk"))),
            host(root),
          )
        }
        assertFailsWith<IllegalStateException> {
          AppSimulatorAglose.start(AppSimulatorLaunch(mapOf(phone, watch)), host(null))
        }
        assertFailsWith<IllegalArgumentException> {
          AppSimulatorAglose.start(AppSimulatorLaunch(mapOf(quest)), host(root))
        }
        assertFailsWith<IllegalStateException> {
          AppSimulatorAglose.start(AppSimulatorLaunch(mapOf(phone)), host(null))
        }
      }
    }
}

private class AppSimulatorAgloseFixture {
  val root = File.createTempFile("aglose", "").apply { delete() }.also(File::mkdirs)

  fun cleanUp() {
    root.deleteRecursively()
  }

  fun host(apksim: File?, sandboxed: Boolean = true): AppSimulatorHost {
    val sandbox = if (sandboxed) AppSimulatorSandbox(Bubblewrap(), File(root, "work")) else null
    return AppSimulatorHost(home = root, sandbox = sandbox).apply { agloseApksim = apksim }
  }

  fun reason(host: AppSimulatorHost) = AppSimulatorAglose.unavailableReason(host)

  fun command(
    device: AppSimulatorDevice,
    setup: AppSimulatorDeviceSetup?,
    network: String? = null,
    proxySocket: String? = null,
    systemUi: Boolean = false,
    state: File? = null,
    peer: String? = null,
    dwfRuntime: File? = null,
  ): List<String> =
    AppSimulatorAglose.command(
      java = File("/jdk/bin/java"),
      cliJars = listOf(File("/home/lib/a.jar"), File("/home/lib/b.jar")),
      launcher = File("/apksim/apksim"),
      apk = File("/apks/a.apk"),
      device = device,
      setup = setup,
      home = File("/work/home"),
      tmp = File("/work/tmp"),
      network = network,
      systemUi = systemUi,
      proxySocket = proxySocket,
      state = state,
      peer = peer,
      dwfRuntime = dwfRuntime,
    )

  fun options(
    device: AppSimulatorDevice,
    setup: AppSimulatorDeviceSetup?,
    network: String? = null,
  ): List<String> {
    val command = command(device, setup, network)
    assertEquals("/usr/bin/env", command.first())
    assertTrue("ANDROID_SIMULATOR_AGLOSE_APKSIM=/apksim/apksim" in command)
    assertTrue("-Duser.home=/work/home" in command)
    assertEquals(
      listOf("/apks/a.apk", "--backend", "aglose", "--control", "stdio"),
      command.drop(command.indexOf(AppSimulatorAdb.MAIN_CLASS) + 1).take(5),
    )
    return command.drop(command.indexOf("--form-factor"))
  }
}
