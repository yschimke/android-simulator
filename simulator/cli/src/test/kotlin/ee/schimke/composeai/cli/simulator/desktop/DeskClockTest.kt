package ee.schimke.composeai.cli.simulator.desktop

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.cli.simulator.ManifestSignals
import java.awt.Dimension
import java.awt.image.BufferedImage
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `android-simulator open`, the desk clock's launch, and the screensaver conventions. */
val DeskClockTest by testSuite {
  testFixture { DeskClockFixture() } asContextForEach
    {
      test("a watch face service is a face, with the APK's own complication sources") {
        val face =
          DeskClock.of(
            ManifestSignals(
              packageName = "com.example.face",
              components = listOf(activity, source, faceService),
            ),
            wff = false,
          )!!
        assertEquals(DeskClock.Kind.SERVICE, face.kind)
        assertEquals("com.example.face.FaceService", face.service)
        assertEquals(listOf("com.example.face.Taps"), face.complicationSources)
      }

      test("a wallpaper that is not a watch face, or an app, is not a face") {
        val wallpaper = faceService.copy(categories = emptyList())
        assertNull(DeskClock.of(ManifestSignals(components = listOf(wallpaper, activity)), false))
        assertNull(DeskClock.of(ManifestSignals(components = listOf(activity)), false))
      }

      test("a watch face format apk is a face whatever its manifest's services") {
        val face = DeskClock.of(ManifestSignals(packageName = "com.example.wff"), wff = true)!!
        assertEquals(DeskClock.Kind.WFF, face.kind)
        assertNull(face.service)
      }

      test("the launch sets a service face as its own apk's watch face, a wff apk is the launch") {
        val apk = File("/apks/face.apk")
        val service =
          DeskClock.Face(DeskClock.Kind.SERVICE, "com.example.face", "com.example.face.FaceService")
        assertEquals(
          listOf(
            "/apks/face.apk",
            "--watchface",
            "com.example.face.FaceService",
            "--form-factor",
            "wear",
            "--no-theme-from-watchface",
          ),
          DeskClock.launchArgs(apk, service),
        )
        assertEquals(
          listOf("/apks/face.apk", "--form-factor", "wear", "--no-theme-from-watchface"),
          DeskClock.launchArgs(apk, DeskClock.Face(DeskClock.Kind.WFF, "com.example.wff")),
        )
      }

      test("the watch is drawn at the window's own resolution") {
        // 240 points on a 1x screen: 240 px across a 227 dp watch.
        assertEquals("w227dp-h227dp-round-watch-169dpi", DeskClock.qualifiers(240, 1.0))
        // 227 points on a 2x screen is xhdpi exactly: Android Studio's large round watch.
        assertEquals("w227dp-h227dp-round-watch-xhdpi", DeskClock.qualifiers(227, 2.0))
        assertEquals(160, DeskClock.size("small"))
        assertEquals(DeskClock.MAX_SIZE, DeskClock.size("5000"))
        assertNull(DeskClock.size("enormous"))
      }

      test("open runs an app as a desktop app and a face as a desk clock, options after") {
        assertEquals(
          listOf("--desktop", "/apks/thing.apk", "--links", "open"),
          (plan(null, null, "--links", "open") as OpenCommand.Plan.Launch).args,
        )
        val clock = plan(face, null, "--size", "large") as OpenCommand.Plan.Launch
        assertEquals(
          DeskClock.launchArgs(apk, face) + listOf("--desk-clock", "--size", "large"),
          clock.args,
        )
      }

      test("open answers each screensaver request") {
        val show = plan(face, Screensaver.Request.Show) as OpenCommand.Plan.Launch
        assertTrue("--screensaver" in show.args)
        assertEquals(OpenCommand.Plan.Done(null), plan(face, Screensaver.Request.Preview("123")))
        assertIs<OpenCommand.Plan.Done>(plan(face, Screensaver.Request.Configure))
        // An app is no screensaver.
        assertIs<OpenCommand.Plan.Done>(plan(null, Screensaver.Request.Show))
        val x = plan(face, Screensaver.Request.XWindow("0x1e00007")) as OpenCommand.Plan.Launch
        val args = x.args
        assertEquals("0x1e00007", args[args.indexOf("--still-window") + 1])
        assertEquals("1000x500", args[args.indexOf("--still-canvas") + 1])
        // Four fifths of the window's shorter side.
        assertEquals("400", args[args.indexOf("--still-size") + 1])
        assertTrue("--still-awake" in args)
        // Each launch its own still: several instances (a monitor each) must not share one.
        val one =
          OpenCommand.plan(apk, face, Screensaver.Request.XWindow("1"), emptyList(), { null }) {
            File("/tmp/a.png")
          } as OpenCommand.Plan.Launch
        assertEquals("/tmp/a.png", one.args[one.args.indexOf("--still") + 1])
      }

      test("windows scr arguments in either case and form, the handle after a colon or a space") {
        val none = emptyMap<String, String>()
        assertEquals(
          Screensaver.Request.Show to listOf("face.apk"),
          Screensaver.parse(listOf("/S", "face.apk"), none),
        )
        assertEquals(
          Screensaver.Request.Preview("1234") to emptyList<String>(),
          Screensaver.parse(listOf("/p", "1234"), none),
        )
        assertEquals(
          Screensaver.Request.Preview("99") to emptyList<String>(),
          Screensaver.parse(listOf("/p:99"), none),
        )
        assertEquals(
          Screensaver.Request.Configure to emptyList<String>(),
          Screensaver.parse(listOf("/c:42"), none),
        )
        // `-s` is a screensaver's only as a .scr; a .scr with nothing is its settings.
        assertNull(Screensaver.parse(listOf("-s"), none))
        assertEquals(
          Screensaver.Request.Show,
          Screensaver.parse(listOf("-s"), none, scr = true)!!.first,
        )
        assertEquals(
          Screensaver.Request.Configure,
          Screensaver.parse(emptyList(), none, scr = true)!!.first,
        )
        // A path is not a switch.
        assertNull(Screensaver.parse(listOf("/home/me/face.apk"), none))
      }

      test("xscreensaver's window by flag or environment") {
        assertEquals(
          Screensaver.Request.XWindow("0x400007") to listOf("face.apk"),
          Screensaver.parse(listOf("face.apk", "-window-id", "0x400007"), emptyMap()),
        )
        assertEquals(
          Screensaver.Request.XWindow("root"),
          Screensaver.parse(listOf("-root"), emptyMap())!!.first,
        )
        assertEquals(
          Screensaver.Request.XWindow("0x99"),
          Screensaver.parse(listOf("face.apk"), mapOf("XSCREENSAVER_WINDOW" to "0x99"))!!.first,
        )
        assertEquals(Dimension(640, 480), Screensaver.size("640x480"))
        assertNull(Screensaver.size("640"))
      }

      test("logind's locked hint") {
        assertEquals(true, HostIdle.parseLockedHint("yes\n", 0))
        assertEquals(false, HostIdle.parseLockedHint("no\n", 0))
        assertNull(HostIdle.parseLockedHint("", 1))
      }

      test("a still is a disc on transparency, or the face on a black canvas") {
        val square = BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB)
        square.createGraphics().apply {
          color = java.awt.Color.RED
          fillRect(0, 0, 100, 100)
          dispose()
        }
        val disc = StillWriter.still(square, 50, round = true)
        assertEquals(0, disc.getRGB(0, 0) ushr 24)
        assertEquals(0xFFFF0000.toInt(), disc.getRGB(25, 25))
        assertEquals(0xFF, StillWriter.still(square, 50, round = false).getRGB(0, 0) ushr 24)
        val canvas = StillWriter.centred(disc, Dimension(200, 100))
        assertEquals(0xFF000000.toInt(), canvas.getRGB(10, 50))
        assertEquals(0xFFFF0000.toInt(), canvas.getRGB(100, 50))
      }

      test("a wff face needs the runtime or the compiler, and says so") {
        val problem = OpenCommand.wffRunnerProblem(runtime = null, compiler = emptyList())!!
        assertTrue("Wear OS emulator" in problem && "dwf-runtime install" in problem)
        assertNull(
          OpenCommand.wffRunnerProblem(File("/cache/DeclarativeWatchFaceRuntime.apk"), emptyList()),
        )
        assertNull(OpenCommand.wffRunnerProblem(null, listOf(File("/lib-rcjvm/rcjvm.jar"))))
      }
    }
}

private class DeskClockFixture {
  val faceService =
    ManifestSignals.Component(
      "service",
      "com.example.face.FaceService",
      actions = listOf(DeskClock.WALLPAPER_ACTION),
      categories = listOf(DeskClock.WATCH_FACE_CATEGORY),
    )

  val source =
    ManifestSignals.Component(
      "service",
      "com.example.face.Taps",
      actions = listOf(DeskClock.COMPLICATION_ACTION),
    )

  val activity =
    ManifestSignals.Component(
      "activity",
      "com.example.face.Main",
      actions = listOf("android.intent.action.MAIN"),
    )

  // ---- open ------------------------------------------------------------------------------------
  val apk = File("/apks/thing.apk")

  val face = DeskClock.Face(DeskClock.Kind.SERVICE, "com.example.face", "com.example.face.F")

  fun plan(face: DeskClock.Face?, request: Screensaver.Request?, vararg options: String) =
    OpenCommand.plan(apk, face, request, options.toList(), xWindowSize = { Dimension(1000, 500) })
}
