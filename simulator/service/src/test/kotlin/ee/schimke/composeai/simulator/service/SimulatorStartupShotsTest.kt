package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val SimulatorStartupShotsTest by testSuite {
  testFixture { SimulatorStartupShotsFixture() } closeWith
    {
      dir.toFile().deleteRecursively()
    } asContextForEach
    {
      test("keeps a scaled shot per device, replaced by another version or when stale") {
        val shots = shots()
        assertTrue(shots.wants("demo", "v1", SimulatorDevice.PHONE))
        shots.store("demo", "v1", frame(SimulatorDevice.PHONE, 540, 1200))
        val png = assertNotNull(shots.png("demo", SimulatorDevice.PHONE))
        val image = ImageIO.read(png.inputStream())
        assertEquals(100, image.height, "scaled down to the index's size")
        assertEquals(45, image.width)
        assertNull(shots.png("demo", SimulatorDevice.WATCH))
        assertEquals(mapOf("phone" to now.get()), shots.taken("demo"))

        assertFalse(shots.wants("demo", "v1", SimulatorDevice.PHONE), "the first shot stands")
        assertTrue(shots.wants("demo", "v2", SimulatorDevice.PHONE), "a new release replaces it")
        assertTrue(shots.wants("demo", "v1", SimulatorDevice.WATCH))
        now.addAndGet(TimeUnit.DAYS.toMillis(8))
        assertTrue(shots.wants("demo", "v1", SimulatorDevice.PHONE), "a stale one is replaced")

        // Read back from disk by a fresh instance, as after a restart.
        assertEquals(setOf("phone"), shots().taken("demo").keys)
      }

      test("keeps one shot per display, the default under the device's name") {
        val shots = shots()
        val tablet = SimulatorDeviceProfile.of("tablet")!!
        val phone = SimulatorDeviceProfile.default(SimulatorDevice.PHONE)
        shots.store("demo", "v1", frame(SimulatorDevice.PHONE, 540, 1200))
        assertTrue(
          shots.wants("demo", "v1", SimulatorDevice.PHONE, tablet),
          "a tablet is not a phone",
        )
        shots.store("demo", "v1", frame(SimulatorDevice.PHONE, 1600, 1000), tablet)
        assertFalse(shots.wants("demo", "v1", SimulatorDevice.PHONE, tablet))

        val landscape =
          ImageIO.read(
            assertNotNull(shots.png("demo", SimulatorDevice.PHONE, tablet)).inputStream(),
          )
        assertTrue(landscape.width > landscape.height, "the tablet's own shot")
        val portrait =
          ImageIO.read(assertNotNull(shots.png("demo", SimulatorDevice.PHONE, phone)).inputStream())
        assertTrue(portrait.height > portrait.width, "the phone's is untouched")
        assertTrue(
          File(dir.toFile(), "shots/demo/phone.png").isFile,
          "the default keeps its old name",
        )
        assertTrue(File(dir.toFile(), "shots/demo/tablet.png").isFile)
        assertEquals(setOf("phone"), shots.taken("demo").keys, "the index shows the default's")

        // A display sized to a visitor's screen, or another device's, is never kept.
        val fitted = SimulatorDeviceProfile.of("fit-412x915-420")!!
        assertFalse(shots.wants("demo", "v1", SimulatorDevice.PHONE, fitted))
        assertFalse(shots.wants("demo", "v1", SimulatorDevice.WATCH, tablet))
      }

      test("a phone shot kept before the large phone was the default is retaken, not shown") {
        val root = File(dir.toFile(), "shots")
        shots(root).store("demo", "v1", frame(SimulatorDevice.PHONE, 360, 640))
        shots(root).store("demo", "v1", frame(SimulatorDevice.WATCH, 227, 227))
        // As written before shots recorded their display: no profile.
        for (name in listOf("phone", "watch")) {
          val meta = File(root, "demo/$name.json")
          meta.writeText(meta.readText().replace(Regex(""","profile":"[^"]*""""), ""))
        }
        val shots = shots(root)
        assertNull(shots.png("demo", SimulatorDevice.PHONE), "the small phone's, not the default's")
        assertTrue(shots.wants("demo", "v1", SimulatorDevice.PHONE))
        assertEquals(setOf("watch"), shots.taken("demo").keys, "the watch's default never changed")
        assertFalse(shots.wants("demo", "v1", SimulatorDevice.WATCH))

        shots.store("demo", "v1", frame(SimulatorDevice.PHONE, 411, 891))
        assertNotNull(shots.png("demo", SimulatorDevice.PHONE))
        assertFalse(shots.wants("demo", "v1", SimulatorDevice.PHONE))
      }

      test("a shot's name is a device's default display or a profile") {
        val watch = SimulatorDeviceProfile.default(SimulatorDevice.WATCH)
        assertEquals(SimulatorDevice.WATCH to watch, SimulatorStartupShots.named("watch"))
        assertEquals("watch", SimulatorStartupShots.name(SimulatorDevice.WATCH, watch))
        val small = SimulatorDeviceProfile.of("watch-small")!!
        assertEquals(SimulatorDevice.WATCH to small, SimulatorStartupShots.named("watch-small"))
        assertEquals("watch-small", SimulatorStartupShots.name(SimulatorDevice.WATCH, small))
        assertNull(SimulatorStartupShots.named("fit-412x915-420"))
        assertNull(SimulatorStartupShots.named("../x"))
      }

      test("names nothing outside an app id") {
        val shots = shots()
        assertFalse(shots.wants("../x", null, SimulatorDevice.PHONE))
        assertNull(shots.png("../x", SimulatorDevice.PHONE))
      }
    }
}

private class SimulatorStartupShotsFixture {
  val dir: Path = createTempDirectory()

  val now = AtomicLong(1_000_000)

  fun shots(root: File = File(dir.toFile(), "shots")) =
    SimulatorStartupShots(root, maxHeightPx = 100, clock = now::get, onLog = {})

  fun frame(device: SimulatorDevice, width: Int, height: Int): SimulatorSessions.Frame {
    val png =
      ByteArrayOutputStream().use {
        ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", it)
        it.toByteArray()
      }
    return SimulatorSessions.Frame(
      device = device,
      seq = 1,
      pngBase64 = Base64.getEncoder().encodeToString(png),
      widthPx = width,
      heightPx = height,
      digest = "d",
      takenAtMillis = now.get(),
    )
  }
}
