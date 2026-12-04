package ee.schimke.composeai.simulator.service

import ee.schimke.composeai.simulator.launch.AppSimulatorDeviceSetup
import ee.schimke.composeai.simulator.launch.AppSimulatorLaunch
import kotlinx.serialization.Serializable

/**
 * A display a device can start with: a phone's size (and, for a foldable, its fold) or a watch's
 * size and shape. The first of each device's is what a session runs when none is asked for, the
 * display sessions ran before there was a choice.
 */
data class SimulatorDeviceProfile(
  val id: String,
  val device: SimulatorDevice,
  val label: String,
  /** The display's size, for a page to draw its frame before it runs. */
  val widthDp: Int,
  val heightDp: Int,
  val round: Boolean = false,
  /** A preset the simulator knows ([AppSimulatorDeviceSetup.preset]); it sets the size and fold. */
  val preset: String? = null,
  /** The display as Robolectric qualifiers, where there is no preset. */
  val qualifiers: String? = null,
) {
  fun v1(): SimulatorDeviceProfileV1 =
    SimulatorDeviceProfileV1(id, device.id, label, widthDp, heightDp, round)

  companion object {
    /** Every profile, each device's default first. */
    val ALL: List<SimulatorDeviceProfile> =
      listOf(
        SimulatorDeviceProfile("phone", SimulatorDevice.PHONE, "Phone (360×640 dp)", 360, 640),
        SimulatorDeviceProfile(
          "phone-large",
          SimulatorDevice.PHONE,
          "Large phone (411×891 dp)",
          411,
          891,
          preset = "phone",
        ),
        SimulatorDeviceProfile(
          "foldable",
          SimulatorDevice.PHONE,
          "Foldable, open (673×841 dp)",
          673,
          841,
          preset = "foldable",
        ),
        SimulatorDeviceProfile(
          "foldable-folded",
          SimulatorDevice.PHONE,
          "Foldable, folded (411×891 dp)",
          411,
          891,
          preset = "foldable-folded",
        ),
        SimulatorDeviceProfile(
          "tablet",
          SimulatorDevice.PHONE,
          "Tablet (1280×800 dp)",
          1280,
          800,
          preset = "tablet",
        ),
        SimulatorDeviceProfile(
          "watch-large",
          SimulatorDevice.WATCH,
          "Large round (227 dp), like a 45 mm Pixel Watch or Galaxy Watch",
          227,
          227,
          round = true,
        ),
        SimulatorDeviceProfile(
          "watch-small",
          SimulatorDevice.WATCH,
          "Small round (192 dp), like a 41 mm Pixel Watch",
          192,
          192,
          round = true,
          qualifiers = "w192dp-h192dp-round-watch-xhdpi",
        ),
        SimulatorDeviceProfile(
          "watch-square",
          SimulatorDevice.WATCH,
          "Square (180 dp)",
          180,
          180,
          qualifiers = "w180dp-h180dp-notround-watch-xhdpi",
        ),
      )

    fun of(id: String?): SimulatorDeviceProfile? = ALL.firstOrNull { it.id == id }

    fun forDevice(device: SimulatorDevice): List<SimulatorDeviceProfile> = ALL.filter {
      it.device == device
    }

    fun default(device: SimulatorDevice): SimulatorDeviceProfile = forDevice(device).first()
  }
}

/**
 * How one device of a session starts: its display ([SimulatorDeviceProfile.id]) and API level. Null
 * keeps the device's default profile and the runtime's default level.
 */
data class SimulatorDeviceSetup(val profile: String? = null, val sdk: Int? = null) {
  /** As the launcher takes it; null when nothing differs from the defaults. */
  internal fun launcherSetup(): AppSimulatorDeviceSetup? {
    val p = SimulatorDeviceProfile.of(profile)
    if (p?.preset == null && p?.qualifiers == null && sdk == null) return null
    return AppSimulatorDeviceSetup(sdk = sdk, qualifiers = p?.qualifiers, preset = p?.preset)
  }

  companion object {
    /** The API levels a device may ask for at all; the runtime offers those it has. */
    val SDK_RANGE: IntRange = AppSimulatorLaunch.MIN_SDK..AppSimulatorLaunch.DEFAULT_SDK
  }
}

@Serializable
data class SimulatorDeviceProfileV1(
  val id: String,
  val device: String,
  val label: String,
  val widthDp: Int,
  val heightDp: Int,
  val round: Boolean = false,
)
