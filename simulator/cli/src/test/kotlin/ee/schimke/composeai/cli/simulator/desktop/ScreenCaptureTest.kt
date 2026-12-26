package ee.schimke.composeai.cli.simulator.desktop

import de.infix.testBalloon.framework.core.testSuite
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import java.time.LocalDateTime
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The desktop window's screenshots and recordings. */
val ScreenCaptureTest by testSuite {
  testFixture { ScreenCaptureFixture() } asContextForEach
    {
      test("names files for the app and the time, and never over an earlier one") {
        val at = LocalDateTime.of(2026, 12, 2, 10, 11, 12)
        assertEquals(
          "Now in Android-20261202-101112.png",
          ScreenCapture.fileName("Now in Android", "png", at),
        )
        assertEquals("a_b-20261202-101112.gif", ScreenCapture.fileName("a/b", "gif", at))
        assertEquals("screen-20261202-101112.png", ScreenCapture.fileName("  ", "png", at))
        File(root, "x.png").writeText("")
        assertEquals("x-2.png", ScreenCapture.unique(root, "x.png").name)
      }

      test("saves the pictures and videos folders in the host's own") {
        File(root, "Pictures").mkdirs()
        File(root, "Movies").mkdirs()
        assertEquals(File(root, "Pictures/Android Simulator"), ScreenCapture.picturesDir(root))
        assertEquals(File(root, "Movies/Android Simulator"), ScreenCapture.videosDir(root))
        val bare = Files.createTempDirectory("bare").toFile()
        assertEquals(File(bare, "Android Simulator"), ScreenCapture.videosDir(bare))
      }

      test("a screenshot is the frame at its own pixels") {
        val file = ScreenCapture.savePng(image(30, 50, Color.RED), File(root, "shots"), "App")
        val read = ImageIO.read(file)
        assertEquals(30, read.width)
        assertEquals(50, read.height)
        assertEquals(Color.RED.rgb, read.getRGB(10, 10))
      }

      test("a GIF recording keeps its first size and letterboxes a rotated frame") {
        val recording =
          ScreenRecording.start(
            File(root, "videos"),
            "App",
            image(40, 80, Color.BLUE),
            ScreenRecording.Format.GIF,
          )
        Thread.sleep(250)
        recording.frame(image(80, 40, Color.GREEN))
        Thread.sleep(250)
        val file = recording.stop()
        assertTrue(file.name.endsWith(".gif"))
        val reader = ImageIO.getImageReadersByFormatName("gif").next()
        ImageIO.createImageInputStream(file).use { input ->
          reader.input = input
          assertEquals(2, reader.getNumImages(true))
          val second = reader.read(1)
          assertEquals(40, second.width)
          assertEquals(80, second.height)
          // Letterboxed: black above and below the landscape frame.
          assertEquals(Color.BLACK.rgb, second.getRGB(20, 2))
          assertEquals(Color.GREEN.rgb, second.getRGB(20, 40))
        }
      }

      test("an MP4 recording goes through ffmpeg where the host has it") {
        // Hosts without ffmpeg and libx264 record GIFs, tested above.
        if (ScreenRecording.format() != ScreenRecording.Format.MP4) return@test
        val recording = ScreenRecording.start(File(root, "mp4"), "App", image(41, 81, Color.BLUE))
        Thread.sleep(300)
        recording.frame(image(41, 81, Color.RED))
        Thread.sleep(300)
        val file = recording.stop()
        assertTrue(file.name.endsWith(".mp4"))
        assertTrue(file.length() > 0)
        // An MP4's first box is `ftyp`.
        assertEquals("ftyp", String(file.readBytes().copyOfRange(4, 8)))
      }
    }
}

private class ScreenCaptureFixture {
  val root: File = Files.createTempDirectory("capture").toFile()

  fun image(width: Int, height: Int, color: Color) =
    BufferedImage(width, height, BufferedImage.TYPE_INT_RGB).also {
      val g = it.createGraphics()
      g.color = color
      g.fillRect(0, 0, width, height)
      g.dispose()
    }
}
