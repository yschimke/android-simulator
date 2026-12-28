package ee.schimke.composeai.simulator.launch

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [ApkPackage] reads what an APK says about itself, and no more of the host's memory for it. */
val ApkPackageTest by testSuite {
  testFixture { ApkPackageFixture() } closeWith
    {
      cleanUp()
    } asContextForEach
    {
      test("a manifest's package and processes") {
        val apk =
          BinaryManifests.apk(
            File(dir, "a.apk"),
            BinaryManifests.manifest("com.example", listOf(":remote", "com.other")),
          )
        assertEquals("com.example", ApkPackage.name(apk))
        assertEquals(
          listOf("com.example", "com.example:remote", "com.other"),
          ApkPackage.processes(apk),
        )
      }

      test("a Watch Face Format face declares the format or carries its xml, and runs no code") {
        val format = listOf("com.google.wear.watchface.format.version")
        val xml = "res/raw/watchface.xml" to ByteArray(1)
        val dex = "classes.dex" to ByteArray(1)
        fun apk(
          name: String,
          strings: List<String>,
          vararg entries: Pair<String, ByteArray>,
          hasCode: Boolean? = null,
        ) =
          BinaryManifests.apk(
            File(dir, name),
            BinaryManifests.manifest("com.example.face", extraStrings = strings, hasCode = hasCode),
            mapOf(*entries),
          )
        assertTrue(ApkPackage.isWatchFaceFormat(apk("release.apk", format, xml)))
        assertTrue(ApkPackage.isWatchFaceFormat(apk("declared.apk", format)))
        assertTrue(ApkPackage.isWatchFaceFormat(apk("xml-only.apk", emptyList(), xml)))
        assertTrue(
          ApkPackage.isWatchFaceFormat(apk("debug.apk", format, dex, hasCode = false)),
          "a debug build's dex is never run",
        )
        assertTrue(
          ApkPackage.isWatchFaceFormat(
            apk("debug-xml.apk", emptyList(), xml, dex, hasCode = false),
          ),
        )
        assertFalse(ApkPackage.isWatchFaceFormat(apk("app.apk", emptyList(), dex)))
        assertFalse(
          ApkPackage.isWatchFaceFormat(apk("code.apk", format, xml, dex)),
          "an app with code runs as itself, whatever format it names",
        )
        assertFalse(
          ApkPackage.isWatchFaceFormat(apk("code-true.apk", format, xml, dex, hasCode = true)),
        )
        assertFalse(ApkPackage.isWatchFaceFormat(File(dir, "missing.apk")))
      }

      test("complication sources and wear widgets are read from the manifest") {
        fun apk(name: String, vararg strings: String) =
          BinaryManifests.apk(
            File(dir, name),
            BinaryManifests.manifest("com.example.watch", extraStrings = strings.toList()),
          )
        assertTrue(
          ApkPackage.hasWearSurfaces(
            apk(
              "complication.apk",
              "android.support.wearable.complications.ACTION_COMPLICATION_UPDATE_REQUEST",
            ),
          ),
        )
        assertTrue(
          ApkPackage.hasWearSurfaces(
            apk("widget.apk", "androidx.glance.wear.action.BIND_WIDGET_PROVIDER"),
          ),
        )
        assertFalse(
          ApkPackage.hasWearSurfaces(
            apk("tile.apk", "androidx.wear.tiles.action.BIND_TILE_PROVIDER"),
          ),
        )
        assertFalse(ApkPackage.hasWearSurfaces(File(dir, "missing.apk")))
      }

      test("projected glasses activities are resolved from the manifest") {
        val relative =
          BinaryManifests.apk(
            File(dir, "relative.apk"),
            BinaryManifests.manifest(
              "com.example.glasses",
              activities = listOf(".MainActivity" to null, ".GlassesActivity" to "xr_projected"),
            ),
          )
        assertEquals("com.example.glasses.GlassesActivity", ApkPackage.projectedActivity(relative))

        val fullCategory =
          BinaryManifests.apk(
            File(dir, "full.apk"),
            BinaryManifests.manifest(
              "com.example.glasses",
              activities =
                listOf("com.other.Projected" to "android.hardware.display.category.XR_PROJECTED"),
            ),
          )
        assertEquals("com.other.Projected", ApkPackage.projectedActivity(fullCategory))

        val plain =
          BinaryManifests.apk(
            File(dir, "plain.apk"),
            BinaryManifests.manifest(
              "com.example.phone",
              activities = listOf(".MainActivity" to null),
            ),
          )
        assertEquals(null, ApkPackage.projectedActivity(plain))
        assertEquals(null, ApkPackage.projectedActivity(File(dir, "missing.apk")))
      }

      test("a manifest that expands past the cap is refused, not read") {
        // A few kilobytes of deflate, megabytes once read (audit H5).
        val bomb = BinaryManifests.manifest("com.bomb") + ByteArray(ApkPackage.MAX_MANIFEST_BYTES)
        val apk = BinaryManifests.apk(File(dir, "bomb.apk"), bomb)
        assertTrue(apk.length() < 64 * 1024, "${apk.length()}")
        assertFailsWith<ApkPackage.ManifestTooLarge> { ApkPackage.name(apk) }
        assertFailsWith<ApkPackage.ManifestTooLarge> { ApkPackage.processes(apk) }
      }

      test(
        "a string pool whose every index names one long string costs no more than the manifest",
      ) {
        // A million indices at one 30,000-byte string: decoded eagerly, 60 GB of UTF-16.
        val manifest = BinaryManifests.aliasedPool(count = 1_000_000, length = 30_000)
        assertEquals(emptyList(), ApkPackage.processes(manifest))
        assertEquals(null, ApkPackage.name(manifest))
      }

      test("a string pool counting more strings than its chunk holds is read as none") {
        val manifest = BinaryManifests.aliasedPool(count = 4, length = 4)
        // The count says four; rewrite it to a billion, past what the chunk's size can hold.
        java.nio.ByteBuffer.wrap(manifest)
          .order(java.nio.ByteOrder.LITTLE_ENDIAN)
          .putInt(8 + 8, 1_000_000_000)
        assertEquals(emptyList(), ApkPackage.processes(manifest))
      }
    }
}

private class ApkPackageFixture {
  val dir = Files.createTempDirectory("apk-package").toFile()

  fun cleanUp() {
    dir.deleteRecursively()
  }
}

/** The launcher, not the APK, decides how many JVMs an app may run (audit H4). */
val AppProcessLimitTest by testSuite {
  testFixture { AppProcessLimitFixture() } closeWith
    {
      cleanUp()
    } asContextForEach
    {
      test("an app declaring more processes than a launch allows is refused") {
        val many =
          BinaryManifests.apk(
            File(dir, "many.apk"),
            BinaryManifests.manifest("com.many", (1..200).map { ":p$it" }),
          )
        val refused =
          assertFailsWith<IllegalArgumentException> {
            AppSimulatorLauncher.otherProcesses(many, AppSimulatorLaunch.DEFAULT_MAX_PROCESSES)
          }
        assertTrue("201 processes" in refused.message!!, refused.message)
        val two =
          BinaryManifests.apk(
            File(dir, "two.apk"),
            BinaryManifests.manifest("com.two", listOf(":r")),
          )
        assertEquals(listOf("com.two:r"), AppSimulatorLauncher.otherProcesses(two, 4))
      }
    }
}

private class AppProcessLimitFixture {
  val dir = Files.createTempDirectory("app-processes").toFile()

  fun cleanUp() {
    dir.deleteRecursively()
  }
}
