package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

val CompareCommandTest by testSuite {
  test("the simulator gets apksim's dp size and density") {
    val ready =
      Json.parseToJsonElement(
          """{"event":"ready","display":{"width":1080,"height":2400,"densityDpi":420,"widthDp":411,"heightDp":914}}""",
        )
        .jsonObject
    assertEquals("w411dp-h914dp-420dpi", CompareCommand.qualifiersFor(ready))
    val pixelsOnly =
      Json.parseToJsonElement("""{"display":{"width":480,"height":800,"densityDpi":240}}""")
        .jsonObject
    assertEquals("w320dp-h533dp-240dpi", CompareCommand.qualifiersFor(pixelsOnly))
  }

  test("texts are every text and desc in a hierarchy") {
    val hierarchy =
      Json.parseToJsonElement(
        """{"nodes":[{"text":"Inbox","children":[{"desc":"Photos"},{"text":"  "}]},
           {"cls":"View","nodes":[{"text":"Player","resourceId":"id/p"}]}]}""",
      )
    assertEquals(setOf("Inbox", "Photos", "Player"), CompareCommand.textsOf(hierarchy))
  }

  test("the pixel difference scales the second image and marks where they differ") {
    val dir = Files.createTempDirectory("compare").toFile()
    fun png(name: String, width: Int, height: Int, paint: (Int, Int) -> Color): File {
      val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
      for (y in 0 until height) for (x in 0 until width) image.setRGB(x, y, paint(x, y).rgb)
      return File(dir, name).also { ImageIO.write(image, "png", it) }
    }
    val a = png("a.png", 10, 10) { _, _ -> Color.WHITE }
    val same = png("b.png", 20, 20) { _, _ -> Color(250, 250, 250) }
    val diff = File(dir, "diff.png")
    assertEquals(0.0, CompareCommand.pixelDiff(a, same, diff))
    assertTrue(diff.isFile)
    val half = png("c.png", 10, 10) { x, _ -> if (x < 5) Color.WHITE else Color.BLACK }
    assertEquals(0.5, CompareCommand.pixelDiff(a, half, diff))
    assertEquals(Color.RED.rgb, ImageIO.read(diff).getRGB(9, 0))
  }
}
