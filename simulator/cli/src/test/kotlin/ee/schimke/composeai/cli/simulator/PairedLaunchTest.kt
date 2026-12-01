package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.simulator.launch.DataLayerHub
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class PairedLaunchTest {

  @Test
  fun `each simulator line carries its device`() {
    assertEquals(
      """{"device":"watch","event":"ready"}""",
      PairedLaunch.tag("""{"event":"ready"}""", "watch"),
    )
    assertEquals("""{"device":"phone"}""", PairedLaunch.tag("{}", "phone"))
    assertEquals("[phone] not json", PairedLaunch.tag("not json", "phone"))
  }

  @Test
  fun `each log line carries its device`() {
    assertEquals("[watch] D/Tile: hello", PairedLaunch.prefix("D/Tile: hello", "watch"))
    assertEquals("[phone] ", PairedLaunch.prefix("", "phone"))
  }

  @Test
  fun `a command names its device, or none`() {
    assertEquals("watch", PairedLaunch.deviceOf("""{"cmd":"info","device":"watch"}"""))
    assertEquals(
      """{"event":"launch","apps":["phone/a.b","phone/c.d","watch"]}""",
      PairedLaunch.launchEvent(listOf("phone/a.b", "phone/c.d", "watch")),
    )
    assertNull(PairedLaunch.deviceOf("""{"cmd":"info"}"""))
    assertNull(PairedLaunch.deviceOf("garbage"))
  }

  @Test
  fun `the paired simulators get the hub, their node and a watch display`() {
    val options =
      AndroidSimulatorCommand.Options(
        sdk = 35,
        qualifiers = ApkFormFactor.WEAR.qualifiers,
        fontScale = null,
        headless = true,
        control = true,
        installProviders = true,
        dataLayer = AndroidSimulatorCommand.DataLayerNode(4321, AndroidSimulatorCommand.WATCH),
      )
    val command =
      AndroidSimulatorCommand.simulatorCommand(
        java = java.io.File("java"),
        classpath = emptyList(),
        apk = java.io.File("wear.apk"),
        classes = emptyList(),
        options = options,
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assert("-Dcomposeai.simulator.datalayer.hub=4321" in command)
    assert("-Dcomposeai.simulator.datalayer.node=watch-sim" in command)
    assert("-Dcomposeai.simulator.datalayer.name=Simulated Watch" in command)
    assert("-Dcomposeai.simulator.qualifiers=w227dp-h227dp-round-watch-xhdpi" in command)
  }

  @Test
  fun `an agent data layer node has no hub`() {
    val command =
      AndroidSimulatorCommand.simulatorCommand(
        java = java.io.File("java"),
        classpath = emptyList(),
        apk = java.io.File("wear.apk"),
        classes = emptyList(),
        options =
          AndroidSimulatorCommand.Options(
            sdk = 35,
            qualifiers = ApkFormFactor.WEAR.qualifiers,
            fontScale = null,
            headless = true,
            control = true,
            installProviders = true,
            dataLayer =
              AndroidSimulatorCommand.DataLayerNode(0, AndroidSimulatorCommand.WATCH, agent = true),
          ),
        robolectricProperties = emptyMap(),
        robolectricJvmArgs = emptyList(),
      )
    assert("-Dcomposeai.simulator.datalayer.agent=true" in command)
    assert("-Dcomposeai.simulator.datalayer.node=watch-sim" in command)
    assert(command.none { it.startsWith("-Dcomposeai.simulator.datalayer.hub=") })
  }

  @Test
  fun `the hub relays a frame to the other node and says bye when one leaves`() {
    DataLayerHub().start().use { hub ->
      val phone = Socket(InetAddress.getLoopbackAddress(), hub.port)
      val watch = Socket(InetAddress.getLoopbackAddress(), hub.port)
      watch.soTimeout = TimeUnit.SECONDS.toMillis(10).toInt()
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
      while (hub.connected < 2 && System.nanoTime() < deadline) Thread.onSpinWait()
      val hello = """{"type":"hello","from":"phone-sim"}"""
      DataOutputStream(phone.getOutputStream()).apply {
        writeInt(hello.length)
        write(hello.toByteArray())
        flush()
      }
      val input = DataInputStream(watch.getInputStream())
      fun next(): String = ByteArray(input.readInt()).also { input.readFully(it) }.decodeToString()

      assertEquals(hello, next())
      phone.close()
      assertEquals("""{"type":"bye","from":"phone-sim"}""", next())
      watch.close()
    }
  }

  @Test
  fun `each app's simulator says it started, with its own pid, and that it exited`() {
    // A stand-in simulator: ready, then an answer to each command; `exit` ends it with code 7.
    val fake =
      """
      echo '{"event":"ready"}'
      while IFS= read -r line; do
        id=$(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
        case "${'$'}line" in
          *'"exit"'*) exit 7 ;;
          *) echo "{\"id\":${'$'}id,\"ok\":true,\"result\":{}}" ;;
        esac
      done
      """
        .trimIndent()
    val out = java.util.concurrent.LinkedBlockingQueue<kotlinx.serialization.json.JsonObject>()
    val emit = { line: String ->
      out.add(kotlinx.serialization.json.Json.parseToJsonElement(line).jsonObject)
      Unit
    }
    fun supervisor(device: String) =
      SimulatorSupervisor(
        device = device,
        initial = SimulatorSupervisor.Launch(java.io.File("$device.apk"), emptyList()),
        command = { listOf("bash", "-c", fake) },
        emit = emit,
        log = {},
        control = true,
      )
    val commands = java.io.PipedWriter()
    val input = java.io.PipedReader(commands)
    val launch =
      PairedLaunch(
        listOf("phone" to supervisor("phone"), "watch" to supervisor("watch")),
        control = true,
        input = input,
        output = emit,
        onDemand = mapOf("phone/od.app" to { supervisor("phone/od.app") }),
      )
    val session = java.util.concurrent.CompletableFuture.supplyAsync { launch.run() }
    fun send(line: String) {
      commands.write(line + "\n")
      commands.flush()
    }
    fun next(event: String, device: String): kotlinx.serialization.json.JsonObject {
      while (true) {
        val line = out.poll(20, TimeUnit.SECONDS) ?: error("no $event from $device")
        if (line.string("event") == event && line.string("device") == device) return line
      }
    }
    fun kotlinx.serialization.json.JsonObject.number(key: String) =
      getValue(key).jsonPrimitive.content.toLong()

    try {
      val phone = next("started", "phone").number("pid")
      val watch = next("started", "watch").number("pid")
      assert(phone != watch && phone != ProcessHandle.current().pid())
      assert(ProcessHandle.of(watch).isPresent)

      // An on-demand app starts when a command names it, and exits on its own.
      send("""{"id":1,"cmd":"info","device":"phone/od.app"}""")
      val onDemand = next("started", "phone/od.app").number("pid")
      assert(onDemand != phone && onDemand != watch)
      send("""{"id":2,"cmd":"exit","device":"phone/od.app"}""")
      assertEquals(7L, next("exited", "phone/od.app").number("code"))

      // The first of the pair to end ends the session, and says so.
      send("""{"id":3,"cmd":"exit","device":"watch"}""")
      assertEquals(7L, next("exited", "watch").number("code"))
      assertEquals(7, session.get(20, TimeUnit.SECONDS))
    } finally {
      commands.close()
      session.cancel(true)
    }
  }

  @Test
  fun `standalone wear app uses watch as its primary device`() {
    assertEquals(
      AndroidSimulatorCommand.WATCH,
      AndroidSimulatorCommand.primaryDevice(ApkFormFactor.WEAR),
    )
    assertEquals(
      AndroidSimulatorCommand.PHONE,
      AndroidSimulatorCommand.primaryDevice(ApkFormFactor.PHONE),
    )
    assertEquals(
      """{"event":"launch","apps":["watch"]}""",
      PairedLaunch.launchEvent(listOf(AndroidSimulatorCommand.primaryDevice(ApkFormFactor.WEAR))),
    )
  }

  private fun kotlinx.serialization.json.JsonObject.string(key: String) =
    (get(key) as? kotlinx.serialization.json.JsonPrimitive)?.content
}
