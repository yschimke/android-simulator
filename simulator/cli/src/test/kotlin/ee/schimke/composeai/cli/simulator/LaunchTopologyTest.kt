package ee.schimke.composeai.cli.simulator

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LaunchTopologyTest {

  private fun app(device: String, name: String) =
    LaunchTopology.App(device, File("/apks/$name.apk"))

  @Test
  fun `an app spec is a device and an apk`() {
    val parsed = LaunchTopology.parse("watch:/tmp/w.apk")
    assertEquals("watch", parsed.device)
    assertEquals(File("/tmp/w.apk"), parsed.apk)
    assertTrue(parsed.named)
    assertFailsWith<IllegalArgumentException> { LaunchTopology.parse("/tmp/w.apk") }
    assertFailsWith<IllegalArgumentException> { LaunchTopology.parse("Phone:/tmp/w.apk") }
  }

  @Test
  fun `watch names are watches`() {
    assertTrue(LaunchTopology.isWatch("watch"))
    assertTrue(LaunchTopology.isWatch("watch-2"))
    assertFalse(LaunchTopology.isWatch("phone"))
    assertFalse(LaunchTopology.isWatch("watchtower"))
  }

  @Test
  fun `device names hint at their form factor`() {
    assertEquals(ApkFormFactor.WEAR, LaunchTopology.formFactorHint("watch"))
    assertEquals(ApkFormFactor.WEAR, LaunchTopology.formFactorHint("watch-2"))
    assertEquals(ApkFormFactor.TV, LaunchTopology.formFactorHint("tv"))
    assertEquals(ApkFormFactor.TV, LaunchTopology.formFactorHint("tv-living-room"))
    assertEquals(ApkFormFactor.GLIMMER, LaunchTopology.formFactorHint("glasses"))
    assertEquals(ApkFormFactor.GLIMMER, LaunchTopology.formFactorHint("glimmer-1"))
    assertEquals(ApkFormFactor.XR, LaunchTopology.formFactorHint("xr"))
    assertEquals(ApkFormFactor.QUEST, LaunchTopology.formFactorHint("quest"))
    assertEquals(ApkFormFactor.CAR, LaunchTopology.formFactorHint("car"))
    assertEquals(ApkFormFactor.PHONE, LaunchTopology.formFactorHint("phone-2"))
    assertEquals(null, LaunchTopology.formFactorHint("tablet"))
    assertEquals(null, LaunchTopology.formFactorHint("livingroom"))
  }

  @Test
  fun `a pair keeps its phone and watch names`() {
    val apps = listOf(app("phone", "a"), app("watch", "w"))
    val (names, aliases) = LaunchTopology.names(apps) { it.nameWithoutExtension }
    assertEquals(listOf("phone", "watch"), names)
    assertEquals(mapOf("a" to "phone", "w" to "watch"), aliases)
  }

  @Test
  fun `apps sharing a device are named by package, the device naming the first`() {
    val apps = listOf(app("phone", "a"), app("phone", "b"), app("watch", "a"), app("watch", "c"))
    val (names, aliases) = LaunchTopology.names(apps) { it.nameWithoutExtension }
    assertEquals(listOf("phone/a", "phone/b", "watch/a", "watch/c"), names)
    assertEquals("phone/a", aliases["phone"])
    assertEquals("watch/a", aliases["watch"])
    // b and c are on one device each, so their package alone names them; a is on both.
    assertEquals("phone/b", aliases["b"])
    assertEquals("watch/c", aliases["c"])
    assertFalse("a" in aliases)
    assertTrue(LaunchTopology.isFirstOnDevice(apps, apps[2]))
    assertFalse(LaunchTopology.isFirstOnDevice(apps, apps[3]))
    assertEquals(listOf(apps[0]), LaunchTopology.deviceMates(apps, apps[1]))
    assertEquals(listOf("phone", "watch"), LaunchTopology.devices(apps))
  }

  @Test
  fun `an app's other processes follow it, lazy, named by process`() {
    val apps =
      LaunchTopology.withProcesses(listOf(app("phone", "a"), app("phone", "b"))) {
        if (it.nameWithoutExtension == "a") listOf("a", "a:remote", "a.sync") else listOf("b")
      }
    assertEquals(
      listOf(
        app("phone", "a"),
        LaunchTopology.App("phone", File("/apks/a.apk"), lazy = true, process = "a:remote"),
        LaunchTopology.App("phone", File("/apks/a.apk"), lazy = true, process = "a.sync"),
        app("phone", "b"),
      ),
      apps,
    )
    val (names, aliases) = LaunchTopology.names(apps) { it.nameWithoutExtension }
    assertEquals(listOf("phone/a", "phone/a:remote", "phone/a.sync", "phone/b"), names)
    assertEquals("phone/a", aliases["phone"])
    assertEquals("phone/a:remote", aliases["a:remote"])
    // A's processes are its own, not other apps of the device; they are b's other app, a, alone.
    assertEquals(listOf(apps[3]), LaunchTopology.deviceMates(apps, apps[1]))
    assertEquals(listOf(apps[0]), LaunchTopology.deviceMates(apps, apps[3]))
    assertEquals(apps.subList(0, 3), LaunchTopology.processesOf(apps, apps[2]))
  }

  @Test
  fun `one package twice on a device is refused`() {
    assertFailsWith<IllegalArgumentException> {
      LaunchTopology.names(listOf(app("phone", "a"), app("phone", "a"))) { it.nameWithoutExtension }
    }
  }

  @Test
  fun `a device's name follows the app on its screen`() {
    val apps = listOf(app("phone", "a"), app("phone", "b"), app("watch", "w"))
    val (names, aliases) = LaunchTopology.names(apps) { it.nameWithoutExtension }
    val screens = LaunchTopology.Screens(apps, names, aliases)
    assertEquals("phone/a", screens.aliases["phone"])
    screens.follow("""{"device":"phone/b","package":"b","onScreen":true,"event":"foreground"}""")
    assertEquals("phone/b", screens.aliases["phone"])
    // The app leaving the screen moves nothing; the one coming forward does.
    screens.follow("""{"device":"phone/a","package":"a","onScreen":false,"event":"foreground"}""")
    assertEquals("phone/b", screens.aliases["phone"])
    // An app alone on its device is its device already.
    screens.follow("""{"device":"watch","package":"w","onScreen":true,"event":"foreground"}""")
    assertFalse("watch" in screens.aliases)
    screens.follow("""{"device":"phone/a","id":3,"ok":true,"result":{"onScreen":true}}""")
    assertEquals("phone/b", screens.aliases["phone"])
  }

  @Test
  fun `a backend runs a device other than the first on apksim`() {
    val apps = listOf(app("phone", "a"), app("watch", "w"))
    assertEquals(
      mapOf("watch" to LaunchTopology.APKSIM),
      LaunchTopology.backends(listOf("watch=apksim"), apps),
    )
    assertEquals(emptyMap(), LaunchTopology.backends(emptyList(), apps))
    for (bad in listOf("watch", "watch=emulator", "tv=apksim", "phone=apksim")) {
      assertFailsWith<IllegalArgumentException>(bad) { LaunchTopology.backends(listOf(bad), apps) }
    }
  }

  @Test
  fun `an apksim device runs exactly one app, started at launch`() {
    val two = listOf(app("phone", "a"), app("watch", "w"), app("watch", "x"))
    assertFailsWith<IllegalArgumentException> {
      LaunchTopology.backends(listOf("watch=apksim"), two)
    }
    val lazy = listOf(app("phone", "a"), app("watch", "w").copy(lazy = true))
    assertFailsWith<IllegalArgumentException> {
      LaunchTopology.backends(listOf("watch=apksim"), lazy)
    }
  }

  @Test
  fun `apksim runs phones, watches, tvs and cars, and refuses the rest`() {
    assertEquals("phone", LaunchTopology.apksimProfile(ApkFormFactor.PHONE))
    assertEquals("wear", LaunchTopology.apksimProfile(ApkFormFactor.WEAR))
    assertEquals("tv", LaunchTopology.apksimProfile(ApkFormFactor.TV))
    assertEquals("auto", LaunchTopology.apksimProfile(ApkFormFactor.CAR))
    for (form in listOf(ApkFormFactor.XR, ApkFormFactor.GLIMMER, ApkFormFactor.QUEST)) {
      assertFailsWith<IllegalArgumentException> { LaunchTopology.apksimProfile(form) }
    }
  }
}
