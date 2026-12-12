package ee.schimke.composeai.simulator.service

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SimulatorDeviceProfileTest {
  @Test
  fun `a fitted profile is a phone display of the page's own screen`() {
    val p = SimulatorDeviceProfile.of("fit-412x915-420")!!
    assertEquals(SimulatorDevice.PHONE, p.device)
    assertEquals(412 to 915, p.widthDp to p.heightDp)
    assertEquals("w412dp-h915dp-port-420dpi", p.qualifiers)
    assertEquals("w412dp-h915dp-port-420dpi", p.setup().qualifiers)
  }

  @Test
  fun `a fitted profile names a bucket density by its name, and a landscape screen as such`() {
    assertEquals(
      "w915dp-h412dp-land-xxhdpi",
      SimulatorDeviceProfile.of("fit-915x412-480")!!.qualifiers,
    )
  }

  @Test
  fun `a fitted profile out of range, or malformed, is none`() {
    assertNull(SimulatorDeviceProfile.of("fit-200x915-420"))
    assertNull(SimulatorDeviceProfile.of("fit-412x915-700"))
    assertNull(SimulatorDeviceProfile.of("fit-412x915"))
    assertNull(SimulatorDeviceProfile.of("fit-412x915-420-x"))
  }

  @Test
  fun `every device form factor has a default profile and launcher mapping`() {
    for (device in SimulatorDevice.entries) {
      val profile = SimulatorDeviceProfile.default(device)
      assertEquals(device, profile.device)
      assertEquals(device, device.launcherDevice().serverDevice())
    }
  }

  @Test
  fun `a phone that names no display runs the large phone`() {
    assertEquals("phone-large", SimulatorDeviceProfile.default(SimulatorDevice.PHONE).id)
    assertEquals("phone", SimulatorDeviceSetup().launcherSetup(SimulatorDevice.PHONE)?.preset)
    // The watch's default is the launcher's own display: nothing to pass.
    assertEquals(null, SimulatorDeviceSetup().launcherSetup(SimulatorDevice.WATCH))
  }

  @Test
  fun `the small phone is asked for by name, and phone still means it`() {
    val small = SimulatorDeviceSetup(profile = "phone").launcherSetup(SimulatorDevice.PHONE)
    assertEquals("w360dp-h640dp-hdpi", small?.qualifiers)
    assertEquals("phone-small", SimulatorDeviceProfile.of("phone")?.id)
    // Its startup shot never takes the default's name.
    assertEquals(
      "phone-small",
      SimulatorStartupShots.name(SimulatorDevice.PHONE, SimulatorDeviceProfile.of("phone-small")!!),
    )
    assertEquals(
      "phone",
      SimulatorStartupShots.name(SimulatorDevice.PHONE, SimulatorDeviceProfile.of("phone-large")!!),
    )
  }

  private fun SimulatorDeviceProfile.setup() = SimulatorDeviceSetup(profile = id).launcherSetup()!!
}
