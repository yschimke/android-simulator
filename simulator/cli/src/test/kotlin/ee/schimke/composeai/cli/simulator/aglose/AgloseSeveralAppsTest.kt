package ee.schimke.composeai.cli.simulator.aglose

import de.infix.testBalloon.framework.core.testSuite
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** [AgloseBridge] with several apps on the device ([AgloseOtherApps], [AgloseSharedDevice]). */
val AgloseSeveralAppsTest by testSuite {
  testFixture { AgloseSeveralAppsFixture() } asContextForEach
    {
      test(
        "a command goes to the app its device names, started first, and else to the one in front",
      ) {
        sent.clear()
        reply("""{"cmd":"back"}""")
        reply("""{"cmd":"back","device":"phone"}""")
        assertEquals(setOf("device"), sent.map { it.first }.toSet())
        sent.clear()
        reply("""{"cmd":"back","device":"phone/com.wallet"}""")
        assertEquals("device" to "start wallet", sent.first())
        assertEquals(setOf("wallet"), sent.drop(1).map { it.first }.toSet())
        sent.clear()
        reply("""{"cmd":"back"}""")
        assertEquals(setOf("device"), sent.map { it.first }.toSet())
        assertContains(
          "${reply("""{"cmd":"back","device":"phone/com.none"}""")}",
          "no app com.none",
        )
      }

      test("foreground opens an app, and info says which is on screen and what else there is") {
        val shown = reply("""{"cmd":"foreground","package":"com.wallet"}""")
        assertContains("$shown", """{"package":"com.wallet","onScreen":true}""")
        assertContains(sent, "device" to "open wallet")
        val info = "${reply("""{"cmd":"info","device":"com.wallet"}""")}"
        assertContains(info, """"onScreen":false,"otherApps":["com.shop"]""")
        assertContains("${reply("""{"cmd":"foreground"}""")}", "`package`")
      }

      test("the events say which app is on screen once it is up") {
        assertEquals(listOf("com.shop true"), events())
        changed(state("app front=wallet", "shop:background:7:0,wallet:starting:0:0"))
        changed(state("app front=wallet", "shop:background:7:0,wallet:starting:0:0"))
        assertEquals(listOf("com.wallet starting"), events())
        changed(state("app front=wallet", "shop:background:7:0,wallet:running:8:0"))
        assertEquals(listOf("com.shop false", "com.wallet true"), events())
        changed(state("home front=-", "shop:background:7:0,wallet:background:8:0"))
        assertEquals(listOf("com.wallet false"), events())
      }

      test("what would reach every app is refused when it names one") {
        fun error(request: String) = reply(request).string("error").orEmpty()
        assertContains(error("""{"cmd":"clearData","device":"phone/com.wallet"}"""), "at once")
        assertContains(error("""{"cmd":"snapshot","save":"x"}"""), "several apps")
        assertContains(error("""{"cmd":"forceStop"}"""), "several apps")
        assertContains(
          error("""{"cmd":"startActivity","action":"a","forceStop":true}"""),
          "forceStop",
        )
        assertFailsWith<IllegalArgumentException> {
          AgloseOtherApps(listOf("a", "a"), {}) { FakeApp(null) }
        }
      }

      test("each app's exchanges and toasts are read by its own numbers") {
        val up = "shop:background:7:0,wallet:running:8:0"
        state = state("app front=wallet", up)
        changed(state)
        assertContains(sent, "wallet" to "events on")
        sent.clear()
        reply("""{"cmd":"http","record":true}""")
        reply("""{"cmd":"http","record":true,"device":"phone/com.shop"}""")
        assertEquals(
          listOf("wallet", "shop"),
          sent.filter { it.second.startsWith("network exchanges") }.map { it.first }.distinct(),
        )
      }

      test("an http event says whose it is, as each app's are numbered from one") {
        val up = "shop:background:7:0,wallet:running:8:0"
        state = state("app front=wallet", up)
        changed(state)
        reply("""{"cmd":"http","record":true}""")
        exchanges = """[{"id":3,"method":"GET","url":"u","status":200}]"""
        output.reset()
        reply("""{"cmd":"http","device":"phone/com.wallet"}""")
        val event = output.toString().lines().first { "\"http\"" in it }
        assertContains(event, """"id":1""")
        assertContains(event, """"device":"phone/com.wallet"""")
      }

      test("a restart that names the first app goes on with the new device") {
        val answer = reply("""{"cmd":"restart","device":"phone/com.shop"}""")
        assertEquals(true, answer.boolean("ok"), "$answer")
        val last = sent.last().first
        assertEquals("device", last, "asked of the device that ended: $sent")
      }

      test("the client's command for one app starts a device with all of them") {
        val own = listOf("--control", "auto", "--control-token-file", "/t/token", "/shop.apk")
        val process =
          AgloseSharedDevice(listOf(File("/wallet.apk")))
            .process(listOf("/apksim", "--headless", "--device", "tablet") + own, File("/t"))
        assertEquals(
          listOf("/apksim", "os", "--headless", "--open") +
            own +
            listOf("/wallet.apk", "--", "--headless", "--device", "tablet"),
          process.command(),
        )
      }

      test("an app's info is read from its own line") {
        val info =
          AgloseSharedDevice.info(
            "kind=phone width=822 height=1782 density=2.0 rotation=0 round=false night=true " +
              "fontScale=1.3 locales=en-GB,fr api=37 package=com.shop activity=none behind=home name=a b",
          )
        assertEquals("com.shop", info.packageName)
        assertEquals(null, info.activity)
        assertEquals(1.3, info.fontScale)
        assertEquals("en-GB", info.locale)
      }
    }
}

private class AgloseSeveralAppsFixture {
  /** The device, and each of its apps by [name]; [sent] has whose each command was. */
  inner class FakeApp(private val name: String?) : AgloseApp {
    override fun command(line: String): String {
      sent += (name ?: "device") to line
      return when {
        line.startsWith("info") -> "behind=none"
        line == "network exchanges 0" -> exchanges
        line.startsWith("network exchanges") -> "[]"
        line.startsWith("network detail") -> "{}"
        else -> "ok"
      }
    }

    override fun shell(command: List<String>) = command("shell")

    override fun info() =
      AgloseApp.Info(
        packageName =
          PACKAGES[state.indexOfFirst { if (name == null) it.front else it.name == name }],
        activity = "Main",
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

    override fun frames() = throw UnsupportedOperationException()

    override val pid = 1L
    override val exit = CompletableFuture<AgloseApp.Exit>()

    override fun close() {}

    override val installed =
      object : AgloseInstalled {
        override fun state() = state

        override fun app(name: String) = FakeApp(name)

        override fun follow(listener: (List<AgloseInstalled.State>) -> Unit) {
          changed = listener
          listener(state)
        }
      }
  }

  /** The network's own thread asks too. */
  val sent = CopyOnWriteArrayList<Pair<String, String>>()

  var exchanges = "[]"

  var changed: (List<AgloseInstalled.State>) -> Unit = {}

  var state = state("app front=shop", "shop:running:7:0,wallet:stopped:0:0")

  val output = ByteArrayOutputStream()

  val bridge =
    AgloseBridge(
        launch = { _, _, _ -> FakeApp(null) },
        out = PrintStream(output),
        packages = PACKAGES,
      )
      .also { it.start(fresh = true) }

  fun state(mode: String, apps: String) =
    AgloseInstalled.parse("mode=$mode apps=$apps shade=closed")

  fun reply(request: String): JsonObject = bridge.reply(Json.parseToJsonElement(request).jsonObject)

  /** `PACKAGE shown`, or `PACKAGE starting`, of the events since the last call. */
  fun events(): List<String> {
    val lines = output.toString().lines().filter(String::isNotBlank)
    output.reset()
    return lines
      .map { Json.parseToJsonElement(it).jsonObject }
      .mapNotNull {
        when (it.string("event")) {
          "foreground" -> "${it.string("package")} ${it.boolean("onScreen")}"
          "appStarting" -> "${it.string("package")} starting"
          else -> null
        }
      }
  }
}

private val PACKAGES = listOf("com.shop", "com.wallet")
