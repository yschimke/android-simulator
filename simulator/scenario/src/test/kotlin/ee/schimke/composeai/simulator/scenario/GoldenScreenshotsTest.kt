package ee.schimke.composeai.simulator.scenario

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class GoldenScreenshotsTest {

  private fun image(color: Color, w: Int = 20, h: Int = 10, block: (BufferedImage) -> Unit = {}) =
    BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB).also { img ->
      val g = img.createGraphics()
      g.color = color
      g.fillRect(0, 0, w, h)
      g.dispose()
      block(img)
    }

  private fun tempDir(): File = Files.createTempDirectory("goldens-test-").toFile()

  @Test
  fun `parses the short and long forms`() {
    assertEquals(
      GoldenScreenshots.Options("home"),
      GoldenScreenshots.Options.parse(JsonPrimitive("home"), null),
    )
    val long =
      GoldenScreenshots.Options.parse(
        ScenarioRunner.parseYamlObject(
          """
          tolerance: 8
          maxDiffRatio: 0.01
          maxDiffPixels: 3
          mask: [{ x: 0, y: 0, width: 5, height: 2 }]
          """
            .trimIndent(),
        ),
        fallbackName = "from-snapshot",
      )
    assertEquals("from-snapshot", long.name)
    assertEquals(8, long.tolerance)
    assertEquals(0.01, long.maxDiffRatio)
    assertEquals(3, long.maxDiffPixels)
    assertEquals(listOf(GoldenScreenshots.Mask(0, 0, 5, 2)), long.masks)
    assertFailsWith<IllegalArgumentException> {
      GoldenScreenshots.Options.parse(JsonPrimitive("../escape"), null)
    }
    assertFailsWith<IllegalArgumentException> {
      GoldenScreenshots.Options.parse(buildJsonObject { put("tolerance", 300) }, "x")
    }
  }

  @Test
  fun `tolerance, allowance and masks decide a match`() {
    val golden = image(Color(100, 100, 100))
    val near = image(Color(104, 100, 100))
    assertFalse(
      GoldenScreenshots.withinAllowance(
        GoldenScreenshots.compare(near, golden, GoldenScreenshots.Options("a")),
        GoldenScreenshots.Options("a"),
      ),
    )
    val tolerant = GoldenScreenshots.Options("a", tolerance = 4)
    assertTrue(
      GoldenScreenshots.withinAllowance(
        GoldenScreenshots.compare(near, golden, tolerant),
        tolerant,
      ),
    )

    // Two pixels changed out of 200: 1% allowed passes, a count of 1 alone does not.
    val spotted =
      image(Color(100, 100, 100)) {
        it.setRGB(0, 0, -1)
        it.setRGB(19, 9, -1)
      }
    val comparison = GoldenScreenshots.compare(spotted, golden, GoldenScreenshots.Options("a"))
    assertEquals(2, comparison.diffPixels)
    assertEquals(255 - 100, comparison.maxChannelDelta)
    assertTrue(
      GoldenScreenshots.withinAllowance(
        comparison,
        GoldenScreenshots.Options("a", maxDiffRatio = 0.01),
      ),
    )
    assertFalse(
      GoldenScreenshots.withinAllowance(
        comparison,
        GoldenScreenshots.Options("a", maxDiffPixels = 1),
      ),
    )

    val masked =
      GoldenScreenshots.Options(
        "a",
        masks = listOf(GoldenScreenshots.Mask(0, 0, 1, 1), GoldenScreenshots.Mask(19, 9, 1, 1)),
      )
    val maskedComparison = GoldenScreenshots.compare(spotted, golden, masked)
    assertEquals(0, maskedComparison.diffPixels)
    assertEquals(198, maskedComparison.comparedPixels)

    val resized = GoldenScreenshots.compare(image(Color.GRAY, w = 21), golden, tolerant)
    assertFalse(resized.sameSize)
    assertFalse(GoldenScreenshots.withinAllowance(resized, tolerant))
  }

  @Test
  fun `records a missing golden and fails, updates on request, and writes a diff on mismatch`() {
    val dir = tempDir()
    val report = tempDir()
    try {
      val context =
        GoldenScreenshots.Context(File(dir, "goldens"), update = false, reportDir = report)
      val options = GoldenScreenshots.Options("home")
      val first = GoldenScreenshots.check(image(Color.RED), options, context)
      assertFalse(first.passed)
      assertEquals("recorded", first.actual)
      assertTrue(File(dir, "goldens/home.png").isFile)

      assertTrue(GoldenScreenshots.check(image(Color.RED), options, context).passed)

      val mismatch = GoldenScreenshots.check(image(Color.BLUE), options, context)
      assertFalse(mismatch.passed)
      val diff = assertNotNull(mismatch.diffFile)
      assertTrue(diff.isFile)
      assertEquals(0xFFFF00FF.toInt(), ImageIO.read(diff).getRGB(3, 3))
      assertTrue(File(report, "goldens/home.golden.png").isFile)

      val updated = GoldenScreenshots.check(image(Color.BLUE), options, context.copy(update = true))
      assertTrue(updated.passed)
      assertTrue(GoldenScreenshots.check(image(Color.BLUE), options, context).passed)

      val noDir = GoldenScreenshots.check(image(Color.BLUE), options, context.copy(dir = null))
      assertFalse(noDir.passed)
    } finally {
      dir.deleteRecursively()
      report.deleteRecursively()
    }
  }

  @Test
  fun `a scenario step's frame matchesGolden, by snapshot name, in the scenario's goldens dir`() {
    val dir = tempDir()
    try {
      val file = File(dir, "home-flow.yaml")
      file.writeText(
        """
        name: home-flow
        steps:
          - snapshot: home
            expect:
              frame.matchesGolden: { tolerance: 2 }
          - expect:
              frame: { matchesGolden: other }
        """
          .trimIndent(),
      )
      val spec = ScenarioRunner.parseScenarioFile(file)
      assertEquals(File(dir, "goldens/home-flow").canonicalFile, spec.goldenDir?.canonicalFile)

      var color = Color.GREEN
      val transport =
        object : ScenarioRunner.Transport {
          override fun awaitReady(expectedDevices: Int, timeoutMs: Long) {}

          override fun send(command: JsonObject, timeoutMs: Long): JsonObject {
            if (command["cmd"]?.jsonPrimitive?.contentOrNull == "screenshot") {
              val out = File(command.getValue("path").jsonPrimitive.content)
              out.parentFile.mkdirs()
              ImageIO.write(image(color), "png", out)
            }
            return buildJsonObject { put("ok", true) }
          }

          override fun events(): List<JsonObject> = emptyList()

          override fun close() {}
        }

      // First run: no goldens, so both are recorded and the run fails.
      val first = ScenarioRunner.execute(spec, File(dir, "r1"), transport)
      assertFalse(first.passed)
      assertTrue(File(dir, "goldens/home-flow/home.png").isFile)
      assertTrue(File(dir, "goldens/home-flow/other.png").isFile)

      assertTrue(ScenarioRunner.execute(spec, File(dir, "r2"), transport).passed)

      color = Color.MAGENTA
      val changed = ScenarioRunner.execute(spec, File(dir, "r3"), transport)
      assertFalse(changed.passed)
      val assertion =
        changed.toJson()["steps"]!!.jsonArray[0].jsonObject["assertions"]!!.jsonArray[0].jsonObject
      assertEquals("frame.matchesGolden", assertion["key"]?.jsonPrimitive?.contentOrNull)
      assertTrue(File(dir, "r3/goldens/home.diff.png").isFile)

      assertTrue(
        ScenarioRunner.execute(spec, File(dir, "r4"), transport, updateGoldens = true).passed,
      )
      assertTrue(ScenarioRunner.execute(spec, File(dir, "r5"), transport).passed)

      // A matrix cell keeps its own goldens.
      ScenarioRunner.execute(spec, File(dir, "r6"), transport, goldenCell = "phone-dark")
      assertTrue(File(dir, "goldens/home-flow/phone-dark/home.png").isFile)

      // A document from a caller whose files are not read has no golden directory.
      val hosted = ScenarioRunner.parseScenario(file.readText(), jsonFormat = false, files = false)
      assertEquals(null, hosted.goldenDir)
    } finally {
      dir.deleteRecursively()
    }
  }
}
