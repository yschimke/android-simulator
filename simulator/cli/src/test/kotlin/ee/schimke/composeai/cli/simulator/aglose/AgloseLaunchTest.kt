package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.ApkFormFactor
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class AgloseLaunchTest {
  private fun of(
    vararg args: String,
    env: String? = null,
    unavailable: String? = null,
    form: ApkFormFactor = ApkFormFactor.PHONE,
    watchScreens: Boolean = true,
  ) =
    AgloseLaunch.of(
      args.toList(),
      env = { if (it == AgloseLaunch.ENV) env else null },
      unavailable = { unavailable },
      formFactorOf = { form },
      watchScreens = { watchScreens },
    )

  private fun bridge(vararg args: String, form: ApkFormFactor = ApkFormFactor.PHONE) =
    assertIs<AgloseLaunch.Aglose>(of(*args, "--backend", "aglose", form = form)).bridgeArgs

  @Test
  fun `a launch that names no backend stays in the simulator`() {
    assertEquals(AgloseLaunch.Simulator(), of("a.apk", "--sdk", "36"))
    assertEquals(
      AgloseLaunch.Simulator(),
      of("a.apk", "--pair", "w.apk", "--backend", "watch=apksim"),
    )
  }

  @Test
  fun `a control launch gets no window unless asked for one, and any other does`() {
    assertEquals(
      listOf("a.apk", "--fresh", "--keep-alive"),
      bridge("a.apk", "--control", "stdio"),
    )
    assertEquals(
      listOf("a.apk", "--fresh", "--window", "--keep-alive"),
      bridge("a.apk", "--control=stdio", "--window", "--hide-agent"),
    )
    assertEquals(listOf("a.apk", "--fresh", "--window", "--no-control"), bridge("a.apk"))
    assertEquals(listOf("a.apk", "--fresh", "--no-control"), bridge("--headless", "a.apk"))
  }

  @Test
  fun `the display's options become apksim's`() {
    val control = arrayOf("a.apk", "--control", "stdio")
    assertEquals(
      listOf("a.apk", "--fresh") +
        listOf("--device", "360x640@1.5", "--locale", "en-GB", "--appearance", "dark") +
        listOf("--font-scale", "1.3", "--keep-alive"),
      bridge(
        *control,
        "--qualifiers",
        "en-rGB-w360dp-h640dp-port-night-hdpi",
        "--font-scale=1.3",
      ),
    )
    assertEquals(
      listOf("a.apk", "--fresh", "--processes", "one", "--keep-alive"),
      bridge(*control, "--one-process"),
    )
    assertEquals(
      listOf("a.apk", "--fresh", "--device", "800x600@1.3125", "--keep-alive"),
      bridge(*control, "--qualifiers", "w800dp-h600dp-land-210dpi", "--sdk", "37"),
    )
    assertEquals(
      listOf("a.apk", "--fresh", "--device", "wear", "--keep-alive"),
      bridge(*control, form = ApkFormFactor.WEAR),
    )
    assertEquals(
      listOf("a.apk", "--fresh", "--device", "tv", "--keep-alive"),
      bridge(*control, "--form-factor", "tv"),
    )
  }

  @Test
  fun `a watch has its own screens around the app, where the build has them`() {
    val args = arrayOf("a.apk", "--control", "stdio", "--launcher")
    assertEquals(
      listOf("a.apk", "--fresh", "--device", "wear", "--launcher", "--keep-alive"),
      bridge(*args, form = ApkFormFactor.WEAR),
    )
    fun refused(form: ApkFormFactor, watchScreens: Boolean) =
      of(*args, "--backend", "aglose", form = form, watchScreens = watchScreens).let {
        assertIs<AgloseLaunch.Refused>(it).message
      }
    assertContains(refused(ApkFormFactor.PHONE, true), "only on a watch")
    assertContains(refused(ApkFormFactor.WEAR, false), "no --launcher")
  }

  @Test
  fun `the flag refuses what apksim cannot do, by name`() {
    fun refused(vararg args: String, form: ApkFormFactor = ApkFormFactor.PHONE) =
      assertIs<AgloseLaunch.Refused>(of(*args, "--backend", "aglose", form = form)).message
    assertContains(refused("a.apk", "--pair", "w.apk"), "--pair")
    assertContains(refused("a.apk", "--sdk", "36"), "API 37, not 36")
    assertContains(refused("a.apk", "b.apk"), "one APK")
    assertContains(refused("--project", "."), "--project")
    assertContains(refused("a.simapp"), "a.simapp")
    assertContains(refused("a.apk", form = ApkFormFactor.XR), "xr")
    assertContains(refused("a.apk", "--qualifiers", "w360dp"), "width and height")
    assertContains(refused("a.apk", "--qualifiers", "w360dp-h640dp-land"), "orientation")
    assertContains(refused("a.apk", "--qualifiers", "w360dp-h640dp-round"), "`round`")
    assertContains(
      assertIs<AgloseLaunch.Refused>(of("a.apk", "--backend", "apksim")).message,
      "unknown backend apksim",
    )
  }

  @Test
  fun `the variable picks apksim for the launches it can run`() {
    assertIs<AgloseLaunch.Aglose>(of("a.apk", env = "aglose"))
    assertContains(
      assertIs<AgloseLaunch.Simulator>(of("a.apk", "--sdk", "36", env = "aglose")).note!!,
      "API 37",
    )
    assertContains(
      assertIs<AgloseLaunch.Simulator>(of("a.apk", env = "aglose", unavailable = "no build"))
        .note!!,
      "no build",
    )
    // A command that needs this simulator names it.
    val named = of("--backend", "robolectric", "a.apk", env = "aglose")
    assertNull(assertIs<AgloseLaunch.Simulator>(named).note)
    assertIs<AgloseLaunch.Refused>(of("a.apk", env = "emulator"))
  }
}
