package ee.schimke.simulator.device

import ee.schimke.composeai.simulator.SimulatorHooks
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.json.JSONObject
import org.junit.runner.Description
import org.junit.runners.model.Statement

class SimulatorDeviceTest {
  private val description = Description.createTestDescription("a.B", "c")

  @BeforeTest
  fun reset() {
    SimulatorHooks.reset()
    System.clearProperty("composeai.simulator.browser")
  }

  @AfterTest
  fun clear() {
    System.clearProperty("composeai.simulator.browser")
  }

  private fun SimulatorDevice.run(body: () -> Unit) =
    apply(
        object : Statement() {
          override fun evaluate() = body()
        },
        description,
      )
      .evaluate()

  @Test
  fun `finds the simulator's hook by name`() {
    assertTrue(SimulatorDevice.isAvailable)
  }

  @Test
  fun `attach sends the usb command and returns the device's name`() {
    val device = SimulatorDevice()
    var name = ""
    device.run {
      name =
        device.usb.attach(
          vendorId = 0x0781,
          productId = 0x5581,
          product = "Ultra Fit",
          storage = "ULTRA",
        )
    }
    assertEquals("/dev/bus/usb/001/002", name)
    val attach = SimulatorHooks.commands.first()
    assertEquals("usb", attach.getString("cmd"))
    assertEquals("attach", attach.getString("op"))
    assertEquals(0x0781, attach.getInt("vendorId"))
    assertEquals("Ultra Fit", attach.getString("product"))
    assertEquals("ULTRA", attach.getJSONObject("storage").getString("label"))
  }

  @Test
  fun `what a test plugged in is unplugged after it`() {
    val device = SimulatorDevice()
    device.run { device.usb.attach(1, 2) }
    val last = SimulatorHooks.commands.last()
    assertEquals("detach", last.getString("op"))
    assertEquals("/dev/bus/usb/001/002", last.getString("device"))
  }

  @Test
  fun `a device the test unplugged itself is left alone`() {
    val device = SimulatorDevice()
    device.run {
      val name = device.usb.attach(1, 2)
      device.usb.detach(name)
    }
    assertEquals(1, SimulatorHooks.commands.count { it.optString("op") == "detach" })
  }

  @Test
  fun `bluetooth devices are removed after the test`() {
    val device = SimulatorDevice()
    device.run { device.bluetooth.connect("A4:C1:38:00:5A:02", "Pool Phones", profiles = listOf()) }
    val connect = SimulatorHooks.commands.first()
    assertEquals("connect", connect.getString("op"))
    assertEquals(0, connect.getJSONArray("profiles").length())
    // Unbonded first: `remove` alone leaves the device in getBondedDevices() for the next test.
    val cleanup = SimulatorHooks.commands.drop(1)
    assertEquals(listOf("unbond", "remove"), cleanup.map { it.getString("op") })
    cleanup.forEach { assertEquals("A4:C1:38:00:5A:02", it.getString("address")) }
  }

  @Test
  fun `an advertised peripheral is removed, not unbonded`() {
    val device = SimulatorDevice()
    device.run { device.bluetooth.advertise("C0:FF:EE:00:00:01") }
    assertEquals(listOf("advertise", "remove"), SimulatorHooks.commands.map { it.getString("op") })
  }

  @Test
  fun `a failed command throws the simulator's error`() {
    val failure = assertFailsWith<SimulatorCommandException> { SimulatorDevice().command("fail") }
    assertEquals("fail", failure.command)
    assertTrue("IllegalArgumentException" in failure.error)
  }

  @Test
  fun `command passes the other fields`() {
    SimulatorDevice().command("network", JSONObject().put("mode", "offline"))
    assertEquals("offline", SimulatorHooks.commands.single().getString("mode"))
  }

  @Test
  fun `the browser mode is the simulator's, none by default`() {
    assertEquals("none", SimulatorDevice().browserMode)
    System.setProperty("composeai.simulator.browser", "device")
    assertEquals("device", SimulatorDevice().browserMode)
  }

  @Test
  fun `a test needing another browser mode fails, naming the flag`() {
    var ran = false
    val failure =
      assertFailsWith<AssertionError> { SimulatorDevice(browser = "device").run { ran = true } }
    assertTrue("--browser device" in failure.message.orEmpty(), failure.message)
    assertTrue(!ran)
    System.setProperty("composeai.simulator.browser", "device")
    SimulatorDevice(browser = "device").run { ran = true }
    assertTrue(ran)
  }
}
