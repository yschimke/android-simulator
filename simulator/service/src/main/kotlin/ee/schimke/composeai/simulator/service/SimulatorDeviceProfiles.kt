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
        // The large phone leads: a phone session runs it unless another display is asked for.
        SimulatorDeviceProfile(
          "phone-large",
          SimulatorDevice.PHONE,
          "Large phone (411×891 dp)",
          411,
          891,
          preset = "phone",
        ),
        SimulatorDeviceProfile(
          "phone-small",
          SimulatorDevice.PHONE,
          "Small phone (360×640 dp)",
          360,
          640,
          qualifiers = "w360dp-h640dp-hdpi",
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
        SimulatorDeviceProfile("tv", SimulatorDevice.TV, "Android TV 1080p (960×540 dp)", 960, 540),
        SimulatorDeviceProfile(
          "glimmer",
          SimulatorDevice.GLIMMER,
          "AI Glasses (450×394 dp)",
          450,
          394,
        ),
        SimulatorDeviceProfile("xr", SimulatorDevice.XR, "Android XR (1024×640 dp)", 1024, 640),
        SimulatorDeviceProfile(
          "quest",
          SimulatorDevice.QUEST,
          "Meta Quest (1024×640 dp)",
          1024,
          640,
        ),
        SimulatorDeviceProfile(
          "car",
          SimulatorDevice.CAR,
          "Android Automotive (1024×768 dp)",
          1024,
          768,
        ),
      )

    /**
     * One of [ALL], or a phone display sized to a page's own screen ([fitted]): what a phone
     * browser asks for to run the app full screen at its own size.
     */
    fun of(id: String?): SimulatorDeviceProfile? =
      ALL.firstOrNull { it.id == (ALIASES[id] ?: id) } ?: id?.let(::fitted)

    /**
     * Former ids: `phone` was the small phone while it was the default. It is `phone-small` now, so
     * the default's startup shot, kept under the device's id `phone`, never shares a name with it.
     */
    private val ALIASES = mapOf("phone" to "phone-small")

    /** `fit-412x915-420`: a phone display [FIT_DP] wide and high, in dp, at [FIT_DPI] dpi. */
    private val FIT = Regex("fit-(\\d{3,4})x(\\d{3,4})-(\\d{3})")
    val FIT_DP: IntRange = 240..1600
    val FIT_DPI: IntRange = 120..640

    /** The display `fit-WxH-DPI` names, or null when it is not one or out of range. */
    fun fitted(id: String): SimulatorDeviceProfile? {
      val (w, h, dpi) =
        FIT.matchEntire(id)?.destructured?.toList()?.map(String::toInt) ?: return null
      if (w !in FIT_DP || h !in FIT_DP || dpi !in FIT_DPI) return null
      val orientation = if (h >= w) "port" else "land"
      return SimulatorDeviceProfile(
        id,
        SimulatorDevice.PHONE,
        "This screen (${w}×$h dp)",
        w,
        h,
        qualifiers = "w${w}dp-h${h}dp-$orientation-${densityQualifier(dpi)}",
      )
    }

    /** [dpi] as a density qualifier: its bucket's name where it is one, else `NNNdpi`. */
    private fun densityQualifier(dpi: Int): String =
      mapOf(
        120 to "ldpi",
        160 to "mdpi",
        240 to "hdpi",
        320 to "xhdpi",
        480 to "xxhdpi",
        640 to "xxxhdpi",
      )[dpi] ?: "${dpi}dpi"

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
    return setupFor(p)
  }

  /**
   * As the launcher takes it for [device], with no profile read as the device's default
   * ([SimulatorDeviceProfile.default]): the launcher's own display is the small phone, so a phone
   * that asks for nothing still gets the large one.
   */
  internal fun launcherSetup(device: SimulatorDevice): AppSimulatorDeviceSetup? =
    setupFor(SimulatorDeviceProfile.of(profile) ?: SimulatorDeviceProfile.default(device))

  private fun setupFor(p: SimulatorDeviceProfile?): AppSimulatorDeviceSetup? {
    if (p?.preset == null && p?.qualifiers == null && sdk == null) return null
    return AppSimulatorDeviceSetup(sdk = sdk, qualifiers = p?.qualifiers, preset = p?.preset)
  }

  companion object {
    /** The API levels a device may ask for at all; the runtime offers those it has. */
    val SDK_RANGE: IntRange = AppSimulatorLaunch.MIN_SDK..AppSimulatorLaunch.MAX_SDK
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
