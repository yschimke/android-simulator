package ee.schimke.composeai.cli.simulator.desktop

import de.infix.testBalloon.framework.core.testSuite
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The label and launcher icon read from an APK. The fixtures under `launcher/` are made by aapt2
 * (`make-fixtures.sh`): an adaptive icon with a vector foreground, and an app with only bitmaps.
 */
val ApkLauncherInfoTest by testSuite {
  testFixture { ApkLauncherInfoFixture() } asContextForEach
    {
      test("the launcher activity's label wins over the application's, in the default language") {
        val info = ApkLauncherInfo.read(fixture("adaptive.apk"))
        assertEquals("com.example.launcher", info.packageName)
        assertEquals("Launcher & Co", info.label)
        assertEquals("2.5.1-beta", info.versionName)
        assertEquals(42L, info.versionCode)
        assertEquals("productivity", info.category)
        assertTrue(info.iconId != 0)
      }

      test("a literal label, and no version or category") {
        val info = ApkLauncherInfo.read(fixture("raster.apk"))
        assertEquals("com.example.raster", info.packageName)
        assertEquals("Raster App", info.label)
        assertEquals(null, info.versionName)
        assertEquals(null, info.category)
      }

      test("an adaptive icon is its background and vector foreground, masked to a circle") {
        val icon =
          ApkIcon.render(ApkLauncherInfo.read(fixture("adaptive.apk")), 216, IconShape.CIRCLE)
        assertEquals(216, icon.width)
        // The middle 72 dp of 108 fill the image: 3 px a dp. The foreground's white circle is at
        // the
        // centre, 10 dp in radius; the background's colour above it.
        assertNear(Color.WHITE, icon.at(108, 108))
        assertNear(Color(0x33, 0x66, 0xcc), icon.at(108, 108 - 15 * 3))
        // Outside the circle mask: nothing.
        assertEquals(0, icon.at(2, 2).alpha)
        // The gradient bar (y 68 to 72 dp, x 36 to 72): red at its start, green at its end.
        val barY = (70 - 18) * 3
        assertNear(Color.RED, icon.at((37 - 18) * 3, barY), tolerance = 40)
        assertNear(Color.GREEN, icon.at((71 - 18) * 3, barY), tolerance = 40)
      }

      test("on macOS the icon sits in the 824 of 1024 rounded square") {
        val icon =
          ApkIcon.render(ApkLauncherInfo.read(fixture("adaptive.apk")), 1024, IconShape.MAC)
        assertEquals(0, icon.at(60, 512).alpha)
        assertNear(Color(0x33, 0x66, 0xcc), icon.at(150, 512))
        assertNear(Color.WHITE, icon.at(512, 512))
      }

      test("only bitmaps, the densest one") {
        val icon = ApkIcon.render(ApkLauncherInfo.read(fixture("raster.apk")), 64, IconShape.CIRCLE)
        assertNear(Color.BLUE, icon.at(32, 32))
      }

      test("no icon, a monogram") {
        val icon = ApkIcon.monogram("hello", "com.example", 64, IconShape.CIRCLE)
        assertEquals(0, icon.at(1, 1).alpha)
        assertFalse(icon.at(32, 4).alpha == 0)
      }

      test("path data in the shorthand vector drawables use") {
        val path =
          PathData.parse("M10,10l5-5.5.5.5h-1V20c0,1 1,1 1,1s1,0 1,1q1,1 2,2t1,1a2,2 0 1,0 4,0z")
        val bounds = path.bounds2D
        // Ends at (23.5, 25), the arc bulging below it; the highest point is (15, 4.5).
        assertEquals(10.0, bounds.minX, 0.01)
        assertEquals(4.5, bounds.minY, 0.01)
        assertTrue(bounds.maxX >= 23.49 && bounds.maxY > 25.5, "$bounds")
      }
    }
}

private class ApkLauncherInfoFixture {
  val dir: File = Files.createTempDirectory("launcher").toFile()

  fun fixture(name: String): File =
    File(dir, name).also { out ->
      javaClass.getResourceAsStream("/launcher/$name")!!.use { input ->
        out.outputStream().use { input.copyTo(it) }
      }
    }

  fun BufferedImage.at(x: Int, y: Int): Color = Color(getRGB(x, y), true)

  fun assertNear(expected: Color, actual: Color, tolerance: Int = 12) {
    val close =
      listOf(
          expected.red - actual.red,
          expected.green - actual.green,
          expected.blue - actual.blue,
          expected.alpha - actual.alpha,
        )
        .all { kotlin.math.abs(it) <= tolerance }
    assertTrue(close, "expected about $expected, was $actual")
  }
}
