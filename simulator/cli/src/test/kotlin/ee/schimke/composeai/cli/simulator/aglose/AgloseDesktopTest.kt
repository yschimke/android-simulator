package ee.schimke.composeai.cli.simulator.aglose

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.cli.simulator.ApkFormFactor
import ee.schimke.composeai.cli.simulator.desktop.DesktopProfile
import ee.schimke.composeai.simulator.launch.AppDataArchive
import java.io.File
import java.nio.file.Files
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.rules.TemporaryFolder

val AgloseDesktopTest by testSuite {
  testFixture { AgloseDesktopFixture() } closeWith
    {
      tmp.delete()
    } asContextForEach
    {
      test("only --desktop on aglose is this shell's, and never a desk clock") {
        assertEquals(AgloseDesktop.Launch.Other, of(apk, "--backend", "aglose"))
        assertEquals(AgloseDesktop.Launch.Other, of(apk, "--desktop", byDefault = false))
        assertEquals(
          AgloseDesktop.Launch.Other,
          of(apk, "--desktop", "--backend", "robolectric", env = "aglose"),
        )
        assertEquals(
          AgloseDesktop.Launch.Other,
          of(apk, "--desktop", "--desk-clock", "--backend", "aglose"),
        )
        assertIs<AgloseDesktop.Launch.Desktop>(of(apk, "--desktop", env = "aglose"))
      }

      test("a launch that names no backend is apksim's, but for what would be lost there") {
        assertIs<AgloseDesktop.Launch.Desktop>(of(apk, "--desktop"))
        assertEquals(AgloseDesktop.Launch.Other, of(apk, "--desktop", env = "robolectric"))
        assertEquals(AgloseDesktop.Launch.Other, of(apk, "--desktop", "--desk-clock"))
        fun stays(why: String, launch: AgloseDesktop.Launch) =
          assertContains(assertIs<AgloseDesktop.Launch.Simulator>(launch).note, why)
        stays("wear", of(apk, "--desktop", form = ApkFormFactor.WEAR))

        stays("API 37, not 36", of(apk, "--desktop", "--sdk", "36"))
        stays("API 37, not 36", of(apk, "--desktop", "--sdk", "36", env = "aglose"))
        assertIs<AgloseDesktop.Launch.Refused>(
          of(apk, "--desktop", "--sdk", "36", "--backend", "aglose"),
        )

        stays("next launch", of(apk, "--desktop", missing = true, install = { error("waited") }))
        stays("no network", of(apk, "--desktop", install = { "no network" }))
        assertIs<AgloseDesktop.Launch.Desktop>(
          of(apk, "--desktop", "--control", "stdio", missing = true),
        )

        val kept = profile("apps/com.example.app")
        File(kept.snapshot, "data").mkdirs()
        File(kept.snapshot, "keystore.json").writeText("""{"key":{}}""")
        stays("encrypted", of(apk, "--desktop"))
        assertIs<AgloseDesktop.Launch.Desktop>(of(apk, "--desktop", "--no-profile"))
        // It has started there before, by name.
        AgloseDesktopData.of(kept).snapshot.mkdirs()
        assertIs<AgloseDesktop.Launch.Desktop>(of(apk, "--desktop"))
      }

      test("a launch with --prop never falls back to Robolectric, which would leave it out") {
        val launch = arrayOf(apk, "--desktop", "--prop", "ro.build.type=user")
        fun refused(why: String, made: AgloseDesktop.Launch) =
          assertContains(assertIs<AgloseDesktop.Launch.Refused>(made).message, why)
        refused("display", of(*launch, display = false))
        refused("display", of(*launch, env = "aglose", display = false))
        refused("wear", of(*launch, form = ApkFormFactor.WEAR))
        refused("no network", of(*launch, install = { "no network" }))
        refused("display", of(apk, "--desktop", "--relaunch", display = false))
        // It waits for the build, where another launch starts in the simulator meanwhile.
        var waited = false
        val made =
          of(
            *launch,
            missing = true,
            install = {
              waited = true
              null
            },
          )
        assertContains(
          assertIs<AgloseDesktop.Launch.Desktop>(made).options.bridgeArgs.zipWithNext(),
          "--prop" to "ro.build.type=user",
        )
        assertTrue(waited)
      }

      test("the bridge gets the window's size and this screen's density, and none of ours") {
        val options =
          desktop("--links", "open", "--allow-host=Example.com", "--font-scale", "1.3", "--control")
        assertEquals(apk, options.bridgeArgs.first())
        val bridge = options.bridgeArgs.zipWithNext()
        assertContains(bridge, "--device" to "412x732@1.0")
        assertContains(bridge, "--font-scale" to "1.3")
        assertContains(options.bridgeArgs, "--relaunch")
        assertFalse("--keep-alive" in options.bridgeArgs)
        for (ours in listOf("--desktop", "--links", "--allow-host", "--control")) {
          assertFalse(options.bridgeArgs.any { it.startsWith(ours) }, ours)
        }
        assertEquals("open", options.links)
        assertEquals(setOf("example.com"), options.allowHosts)
        assertEquals("auto", options.sandbox)
        assertTrue(options.control)
      }

      test("the shell plays the sound, and the bridge in the sandbox only hands it over") {
        val host = desktop()
        assertTrue(host.sound)
        assertContains(host.bridgeArgs.zipWithNext(), "--audio" to "shell")
        val mute = desktop("--audio", "mute")
        assertFalse(mute.sound)
        assertEquals(1, mute.bridgeArgs.count { it == "--audio" })
        val none = desktop("--audio=none")
        assertFalse(none.sound)
        assertContains(none.bridgeArgs.zipWithNext(), "--audio" to "none")
        val refused = of(apk, "--desktop", "--audio", "loud", "--backend", "aglose")
        assertContains(assertIs<AgloseDesktop.Launch.Refused>(refused).message, "not loud")
      }

      test("qualifiers keep a size of their own and get one otherwise") {
        val night = desktop("--qualifiers", "+night").bridgeArgs
        assertContains(night.zipWithNext(), "--device" to "412x732@1.0")
        assertContains(night.joinToString(" "), "dark")
        val sized = desktop("--qualifiers", "w600dp-h800dp-160dpi").bridgeArgs
        assertContains(sized.zipWithNext(), "--device" to "600x800@1.0")
      }

      test("the data is in the app's profile, one of the person's, or nowhere") {
        assertEquals(File(tmp.root, "apps/com.example.app"), desktop().profile?.dir)
        val named = File(tmp.root, "mine")
        assertEquals(named, desktop("--profile", named.path).profile?.dir)
        assertNull(desktop("--no-profile").profile)
      }

      test("what the window cannot do is refused by name, and the variable falls back") {
        for ((args, why) in
          listOf(
            listOf("--adb") to "--adb",
            listOf("--device=foldable") to "--device=foldable".substringBefore('='),
            listOf("--links", "never") to "--links is",
            listOf("--sandbox-network", "some") to "--sandbox-network is",
            listOf("--sandbox", "box") to "--sandbox is",
            listOf("--allow-host-ports", "80,http") to "not http",
            listOf("--no-sandbox", "--allow-host", "a.com") to "needs the sandbox",
            listOf("--host-approval", "agent") to "add --control stdio",
          )) {
          val launch = arrayOf(apk, "--desktop", *args.toTypedArray())
          val refused = of(*launch, "--backend", "aglose")
          assertContains(assertIs<AgloseDesktop.Launch.Refused>(refused).message, why)
          val stays = assertIs<AgloseDesktop.Launch.Simulator>(of(*launch, env = "aglose"))
          assertContains(stays.note, why)
        }
      }

      test("a watch app, no display and an app of a simulator server stay in the simulator") {
        val launch = arrayOf(apk, "--desktop")
        assertIs<AgloseDesktop.Launch.Simulator>(
          of(*launch, env = "aglose", form = ApkFormFactor.WEAR),
        )
        assertIs<AgloseDesktop.Launch.Simulator>(of(*launch, env = "aglose", display = false))
        File(tmp.root, "apps/com.example.app").mkdirs()
        File(tmp.root, "apps/com.example.app/origin.json").writeText("{}")
        val served = assertIs<AgloseDesktop.Launch.Simulator>(of(*launch, env = "aglose"))
        assertContains(served.note, "simulator server")
        assertIs<AgloseDesktop.Launch.Desktop>(of(*launch, "--no-profile", env = "aglose"))
      }

      test("the bridge is not sent the fields that it refuses") {
        assertEquals(
          """{"cmd":"key","key":"A"}""",
          AgloseDesktop.forBridge("""{"cmd":"key","key":"A","settleMs":0}"""),
        )
        assertEquals(
          """{"cmd":"clipboard","text":"a"}""",
          AgloseDesktop.forBridge("""{"cmd":"clipboard","text":"a","label":"b"}"""),
        )
        val scroll = """{"cmd":"scroll","settleMs":0}"""
        assertEquals(scroll, AgloseDesktop.forBridge(scroll))
        assertEquals("not JSON", AgloseDesktop.forBridge("not JSON"))
      }

      test("apksim starts once from a copy of the simulator's data") {
        val from = profile("app")
        File(from.snapshot, "data/shared_prefs").mkdirs()
        File(from.snapshot, "data/shared_prefs/a.xml").writeText("one")
        File(from.snapshot, "external/Download").mkdirs()
        File(from.snapshot, "external/Download/a.txt").writeText("two")
        val secret = tmp.newFile("secret").apply { writeText("the host's") }
        Files.createSymbolicLink(File(from.snapshot, "data/link").toPath(), secret.toPath())
        val to = AgloseDesktopData.of(from)

        assertNotNull(AgloseDesktopData.adopt(from, to, "com.example.app"))
        assertEquals("one", File(to.snapshot, "data/shared_prefs/a.xml").readText())
        assertEquals("two", File(to.snapshot, "device/sdcard/Download/a.txt").readText())
        assertContains(File(to.snapshot, AgloseSnapshots.ABOUT).readText(), "com.example.app")
        assertTrue(Files.isSymbolicLink(File(to.snapshot, "data/link").toPath()))
        assertTrue(File(from.snapshot, "data/shared_prefs/a.xml").isFile)

        File(from.snapshot, "data/shared_prefs/a.xml").writeText("later")
        assertNull(AgloseDesktopData.adopt(from, to, "com.example.app"))
        assertEquals("one", File(to.snapshot, "data/shared_prefs/a.xml").readText())
      }

      test("data that the simulator's keys encrypted is not taken over") {
        val from = profile("app")
        File(from.snapshot, "data").mkdirs()
        val keys = File(from.snapshot, "keystore.json").apply { writeText("""{"key":{}}""") }
        val to = AgloseDesktopData.of(from)
        assertContains(assertNotNull(AgloseDesktopData.adopt(from, to, "a.b")), "encrypted")
        assertFalse(to.hasSnapshot())
        keys.writeText("{}")
        assertNotNull(AgloseDesktopData.adopt(from, to, "a.b"))
        assertTrue(to.hasSnapshot())
      }

      test("data handed over goes to the engine that reads it") {
        val simulators = profile("handed")
        val apksims = AgloseDesktopData.of(simulators)
        fun archive(vararg names: String): ByteArray {
          val dir = tmp.newFolder()
          names.forEach { File(dir, it).apply { parentFile.mkdirs() }.writeText("{}") }
          return AppDataArchive.zip(dir)
        }
        simulators.dir.mkdirs()
        simulators.originFile.writeText("{}")

        val theirs = archive(AppDataArchive.APKSIM_ABOUT, "data/shared_prefs/a.xml")
        assertEquals(apksims.dir, AgloseDesktopData.handedOver(simulators, theirs).dir)
        assertTrue(File(apksims.snapshot, "data/shared_prefs/a.xml").isFile)
        assertFalse(simulators.hasSnapshot())
        assertFalse(simulators.originFile.exists())

        apksims.originFile.writeText("{}")
        val ours = archive("data/shared_prefs/b.xml")
        assertEquals(simulators.dir, AgloseDesktopData.handedOver(simulators, ours).dir)
        assertTrue(File(simulators.snapshot, "data/shared_prefs/b.xml").isFile)
        assertFalse(File(apksims.snapshot, "data/shared_prefs/b.xml").exists())
        assertFalse(apksims.originFile.exists())
      }

      test("nothing is said when there is nothing to copy") {
        val from = profile("new")
        assertNull(AgloseDesktopData.adopt(from, AgloseDesktopData.of(from), "a.b"))
      }
    }
}

private class AgloseDesktopFixture {
  val tmp = TemporaryFolder().apply { create() }
  val apk: String = tmp.newFile("app.apk").path

  fun profile(name: String) = DesktopProfile(File(tmp.root, name))

  fun desktop(vararg args: String): AgloseDesktop.Options {
    // `--control` alone is short for the one thing it takes.
    val given = args.flatMap { if (it == "--control") listOf(it, "stdio") else listOf(it) }
    val launch = of(apk, "--desktop", *given.toTypedArray(), "--backend", "aglose")
    return assertIs<AgloseDesktop.Launch.Desktop>(launch, "$launch").options
  }

  fun of(
    vararg args: String,
    env: String? = null,
    display: Boolean = true,
    form: ApkFormFactor = ApkFormFactor.PHONE,
    byDefault: Boolean = true,
    missing: Boolean = false,
    install: () -> String? = { null },
  ): AgloseDesktop.Launch {
    val variable = { name: String -> if (name == AgloseLaunch.ENV) env else null }
    return AgloseDesktop.of(
      args.toList(),
      env = variable,
      hostScale = { 1.0 },
      hasDisplay = { display },
      formFactorOf = { form },
      packageOf = { "com.example.app" },
      defaultProfile = { DesktopProfile(File(tmp.root, "apps/$it")) },
      launch = {
        AgloseLaunch.of(
          it,
          env = variable,
          unavailable = { null },
          formFactorOf = { form },
          isFormatFace = { false },
          faceRuntime = { null },
          watchScreens = { true },
          watchFaces = { true },
          traitsOf = { AgloseLaunch.Traits() },
          glasses = { true },
          stopsClock = { true },
          cutouts = { true },
          plugins = { true },
          snapshot = { name, _ -> error("no snapshot by the name $name") },
          startsFromData = { true },
          severalApps = { true },
          build = { error("a build") },
          install = { null },
          byDefault = { byDefault },
        )
      },
      byDefault = { byDefault },
      fetchLater = { missing },
      install = install,
    )
  }
}
