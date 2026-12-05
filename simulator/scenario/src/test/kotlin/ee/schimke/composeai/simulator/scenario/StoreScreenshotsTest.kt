package ee.schimke.composeai.simulator.scenario

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

class StoreScreenshotsTest {

  private fun solidPng(width: Int, height: Int, color: Color): BufferedImage =
    BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).apply {
      createGraphics().apply {
        this.color = color
        fillRect(0, 0, width, height)
        dispose()
      }
    }

  private class FakeStoreTransport(private val screen: BufferedImage) : ScenarioRunner.Transport {
    val sent = mutableListOf<JsonObject>()

    override fun awaitReady(expectedDevices: Int, timeoutMs: Long) = Unit

    override fun send(command: JsonObject, timeoutMs: Long): JsonObject {
      sent += command
      val cmd = (command["cmd"] as? JsonPrimitive)?.contentOrNull
      if (cmd == "screenshot") {
        val path = (command["path"] as JsonPrimitive).content
        File(path).apply {
          parentFile?.mkdirs()
          ImageIO.write(screen, "png", this)
        }
        return buildJsonObject {
          put("ok", true)
          put("result", buildJsonObject { put("path", path) })
        }
      }
      return buildJsonObject {
        put("ok", true)
        put("result", buildJsonObject {})
      }
    }

    override fun events(): List<JsonObject> = emptyList()

    override fun close() = Unit
  }

  @Test
  fun outputPathsMatchFastlaneAndGppLayoutsForEveryDeviceClass() {
    val root = File("/tmp/store-root")
    assertEquals(
      File(root, "de-DE/images/phoneScreenshots/01_home.png"),
      StoreScreenshots.outputFile(
        root,
        StoreLayout.FASTLANE,
        "de-DE",
        StoreDeviceClass.PHONE,
        "01_home",
      ),
    )
    assertEquals(
      File(root, "en-US/images/sevenInchScreenshots/01_home.png"),
      StoreScreenshots.outputFile(
        root,
        StoreLayout.FASTLANE,
        "en-US",
        StoreDeviceClass.SEVEN_INCH,
        "01_home",
      ),
    )
    assertEquals(
      File(root, "en-US/images/tenInchScreenshots/01_home.png"),
      StoreScreenshots.outputFile(
        root,
        StoreLayout.FASTLANE,
        "en-US",
        StoreDeviceClass.TEN_INCH,
        "01_home",
      ),
    )
    assertEquals(
      File(root, "ja-JP/images/wearScreenshots/01_watch.png"),
      StoreScreenshots.outputFile(
        root,
        StoreLayout.FASTLANE,
        "ja-JP",
        StoreDeviceClass.WEAR,
        "01_watch",
      ),
    )
    assertEquals(
      File(root, "fr-FR/graphics/phone-screenshots/01_home.png"),
      StoreScreenshots.outputFile(
        root,
        StoreLayout.GPP,
        "fr-FR",
        StoreDeviceClass.PHONE,
        "01_home",
      ),
    )
    assertEquals(
      File(root, "en-US/graphics/tv-screenshots/01_tv.png"),
      StoreScreenshots.outputFile(root, StoreLayout.GPP, "en-US", StoreDeviceClass.TV, "01_tv"),
    )
    assertEquals(
      File(root, "en-US/graphics/auto-screenshots/01_car.png"),
      StoreScreenshots.outputFile(root, StoreLayout.GPP, "en-US", StoreDeviceClass.AUTO, "01_car"),
    )
  }

  @Test
  fun threeStoreShotsAcrossFourLocalesProduceTwelveFramedFastlaneImages() {
    val rootDir = createTempDirectory("store-matrix").toFile()
    try {
      val yaml =
        """
        name: store-demo
        store:
          layout: fastlane
          frame: true
          background: "#1A1C1E"
          captions:
            en-US:
              01_home: "Welcome home"
              02_detail: "Rich details"
              03_settings: "Your way"
            de-DE:
              01_home: "Willkommen zu Hause"
              02_detail: "Alle Details"
              03_settings: "Einstellungen"
            fr-FR:
              01_home: "Bienvenue"
              02_detail: "Details"
              03_settings: "Parametres"
            ja-JP:
              01_home: "Home"
              02_detail: "Detail"
              03_settings: "Settings"
        steps:
          - storeShot: 01_home
          - storeShot: 02_detail
          - storeShot:
              name: 03_settings
        """
          .trimIndent()
      val spec = ScenarioRunner.parseScenario(yaml, jsonFormat = false, defaultName = "store-demo")
      val locales = listOf("en-US", "de-DE", "fr-FR", "ja-JP")
      val rawScreen = solidPng(411, 891, Color(0x33, 0x66, 0xCC))

      for (locale in locales) {
        val transport = FakeStoreTransport(rawScreen)
        val cellDir = File(rootDir, "phone-$locale")
        val report =
          ScenarioRunner.execute(
            spec = spec,
            reportDir = cellDir,
            transport = transport,
            storeLocale = locale,
            storeDevice = "phone",
            storeOutBase = rootDir,
          )
        assertTrue(report.passed, "cell $locale failed: ${report.steps.mapNotNull { it.error }}")
        // Demo state was applied once per cell.
        val cmds = transport.sent.mapNotNull { (it["cmd"] as? JsonPrimitive)?.contentOrNull }
        assertTrue("battery" in cmds)
        assertTrue("network" in cmds)
        assertTrue("clock" in cmds)
      }

      val fastlaneRoot = File(rootDir, "fastlane/metadata/android")
      val produced = mutableListOf<File>()
      for (locale in locales) {
        for (shot in listOf("01_home", "02_detail", "03_settings")) {
          val file = File(fastlaneRoot, "$locale/images/phoneScreenshots/$shot.png")
          assertTrue(file.isFile, "missing $file")
          val img = ImageIO.read(file)
          assertEquals(StoreDeviceClass.PHONE.targetWidth, img.width)
          assertEquals(StoreDeviceClass.PHONE.targetHeight, img.height)
          produced += file
        }
      }
      assertEquals(12, produced.size)
    } finally {
      rootDir.deleteRecursively()
    }
  }
}
