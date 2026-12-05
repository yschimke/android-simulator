package ee.schimke.composeai.simulator.scenario

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

class StoreScreenshotsTest {

  private fun solidPng(
    width: Int,
    height: Int,
    color: Color,
    type: Int = BufferedImage.TYPE_INT_ARGB,
  ): BufferedImage =
    BufferedImage(width, height, type).apply {
      createGraphics().apply {
        this.color = color
        fillRect(0, 0, width, height)
        dispose()
      }
    }

  private class FakeStoreTransport(
    private val screen: BufferedImage,
    private val failOnCmd: String? = null,
  ) : ScenarioRunner.Transport {
    val sent = mutableListOf<JsonObject>()

    override fun awaitReady(expectedDevices: Int, timeoutMs: Long) = Unit

    override fun send(command: JsonObject, timeoutMs: Long): JsonObject {
      sent += command
      val cmd = (command["cmd"] as? JsonPrimitive)?.contentOrNull
      if (failOnCmd != null && cmd == failOnCmd) {
        return buildJsonObject {
          put("ok", false)
          put("error", "forced failure on $cmd")
        }
      }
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
    assertEquals(StoreLayout.GPP, StoreLayout.parse("agpp"))
    assertEquals(StoreLayout.GPP, StoreLayout.parse("gpp"))
    assertEquals(StoreLayout.FASTLANE, StoreLayout.parse("fastlane"))

    // Fastlane supply layout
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
      File(root, "en-US/images/xrScreenshots/01_xr.png"),
      StoreScreenshots.outputFile(
        root,
        StoreLayout.FASTLANE,
        "en-US",
        StoreDeviceClass.XR,
        "01_xr",
      ),
    )

    // Gradle Play Publisher (AGPP / com.github.triplet.play) layout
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
      File(root, "en-US/graphics/tablet-screenshots/01_home.png"),
      StoreScreenshots.outputFile(
        root,
        StoreLayout.GPP,
        "en-US",
        StoreDeviceClass.SEVEN_INCH,
        "01_home",
      ),
    )
    assertEquals(
      File(root, "en-US/graphics/large-tablet-screenshots/01_home.png"),
      StoreScreenshots.outputFile(
        root,
        StoreLayout.GPP,
        "en-US",
        StoreDeviceClass.TEN_INCH,
        "01_home",
      ),
    )
    assertEquals(
      File(root, "en-US/graphics/wear-screenshots/01_watch.png"),
      StoreScreenshots.outputFile(
        root,
        StoreLayout.GPP,
        "en-US",
        StoreDeviceClass.WEAR,
        "01_watch",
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
    assertEquals(
      File(root, "en-US/graphics/xr-screenshots/01_xr.png"),
      StoreScreenshots.outputFile(root, StoreLayout.GPP, "en-US", StoreDeviceClass.XR, "01_xr"),
    )
  }

  @Test
  fun wearScreenshotUsesCircularCropOnSolidBlackOpaqueBackground() {
    val rootDir = createTempDirectory("wear-store").toFile()
    try {
      // Bright blue ARGB watch render: corners must become pure #000000 black and alpha stripped.
      val rawWatch = solidPng(454, 454, Color(0x22, 0x88, 0xEE), BufferedImage.TYPE_INT_ARGB)
      val composed = StoreScreenshots.compose(rawWatch, StoreDeviceClass.WEAR)
      assertEquals(454, composed.width)
      assertEquals(454, composed.height)
      assertFalse(
        composed.colorModel.hasAlpha(),
        "Wear screenshot must be 24-bit RGB without alpha",
      )

      // All 4 corners outside the circular crop must be solid black (#000000).
      for ((x, y) in listOf(0 to 0, 453 to 0, 0 to 453, 453 to 453)) {
        assertEquals(Color.BLACK.rgb, composed.getRGB(x, y), "corner ($x,$y) must be #000000")
      }
      // Center pixel inside the circular crop retains the watch UI color.
      assertEquals(Color(0x22, 0x88, 0xEE).rgb, composed.getRGB(227, 227))

      val outFile =
        StoreScreenshots.outputFile(
          rootDir,
          StoreLayout.GPP,
          "en-US",
          StoreDeviceClass.WEAR,
          "01_watch",
        )
      StoreScreenshots.writePng(composed, outFile)

      val readBack = ImageIO.read(outFile)
      assertFalse(readBack.colorModel.hasAlpha(), "written PNG must have no alpha channel")
      val issues = StoreScreenshots.validateImage(outFile, StoreDeviceClass.WEAR)
      assertTrue(issues.isEmpty(), "expected zero validation issues, got: $issues")

      // Small watch capture (e.g. 300x300) is upscaled to >= 384x384 (454x454) 1:1.
      val smallWatch = solidPng(300, 300, Color(0x44, 0xCC, 0x66))
      val upscaled = StoreScreenshots.compose(smallWatch, StoreDeviceClass.WEAR)
      assertEquals(StoreDeviceClass.WEAR.targetWidth, upscaled.width)
      assertEquals(StoreDeviceClass.WEAR.targetHeight, upscaled.height)
      assertEquals(Color.BLACK.rgb, upscaled.getRGB(0, 0))
    } finally {
      rootDir.deleteRecursively()
    }
  }

  @Test
  fun validationCatchesAlphaChannelWearCornersNonSquareAndMaxCount() {
    val rootDir = createTempDirectory("store-validate").toFile()
    try {
      // 1. Alpha-channel PNG is rejected
      val alphaFile = File(rootDir, "en-US/images/phoneScreenshots/01_alpha.png")
      alphaFile.parentFile.mkdirs()
      ImageIO.write(solidPng(1080, 1920, Color.BLUE, BufferedImage.TYPE_INT_ARGB), "png", alphaFile)
      val alphaIssues = StoreScreenshots.validateImage(alphaFile, StoreDeviceClass.PHONE)
      assertTrue(alphaIssues.any { "alpha" in it.message.lowercase() })

      // 2. Wear screenshot with non-black corners is rejected
      val badWearCorners = File(rootDir, "en-US/images/wearScreenshots/01_white.png")
      badWearCorners.parentFile.mkdirs()
      ImageIO.write(
        solidPng(454, 454, Color.WHITE, BufferedImage.TYPE_INT_RGB),
        "png",
        badWearCorners,
      )
      val wearCornerIssues = StoreScreenshots.validateImage(badWearCorners, StoreDeviceClass.WEAR)
      assertTrue(wearCornerIssues.any { "black" in it.message.lowercase() })

      // 3. Wear screenshot that is non-square is rejected
      val badWearRatio = File(rootDir, "en-US/images/wearScreenshots/02_rect.png")
      ImageIO.write(
        solidPng(454, 600, Color.BLACK, BufferedImage.TYPE_INT_RGB),
        "png",
        badWearRatio,
      )
      val wearRatioIssues = StoreScreenshots.validateImage(badWearRatio, StoreDeviceClass.WEAR)
      assertTrue(wearRatioIssues.any { "1:1" in it.message })

      // 4. More than 8 screenshots in a directory fails directory validation
      val nineDir = File(rootDir, "de-DE/images/phoneScreenshots")
      nineDir.mkdirs()
      for (i in 1..9) {
        val f = File(nineDir, "0${i}_shot.png")
        StoreScreenshots.writePng(solidPng(1080, 1920, Color.DARK_GRAY), f)
      }
      val report = StoreScreenshots.validateDirectory(rootDir, StoreLayout.FASTLANE)
      assertFalse(report.ok)
      assertTrue(report.errors.any { "maximum of 8" in it.message })
    } finally {
      rootDir.deleteRecursively()
    }
  }

  @Test
  fun cleanPrunesStaleScreenshotsOnlyWhenScenarioPasses() {
    val rootDir = createTempDirectory("store-clean").toFile()
    try {
      val stale = File(rootDir, "play/listings/en-US/graphics/wear-screenshots/99_stale.png")
      stale.parentFile.mkdirs()
      StoreScreenshots.writePng(
        StoreScreenshots.compose(solidPng(454, 454, Color.GRAY), StoreDeviceClass.WEAR),
        stale,
      )
      assertTrue(stale.isFile)

      val yaml =
        """
        name: wear-clean
        store:
          layout: agpp
          clean: true
        steps:
          - storeShot: 01_watch
        """
          .trimIndent()
      val spec = ScenarioRunner.parseScenario(yaml, jsonFormat = false, defaultName = "wear-clean")

      // When scenario fails, stale file must remain untouched.
      val failReport =
        ScenarioRunner.execute(
          spec = spec,
          reportDir = File(rootDir, "fail"),
          transport = FakeStoreTransport(solidPng(454, 454, Color.CYAN), failOnCmd = "screenshot"),
          storeLocale = "en-US",
          storeDevice = "wear",
          storeOutBase = rootDir,
        )
      assertFalse(failReport.passed)
      assertTrue(stale.isFile, "stale screenshot must not be deleted on failed run")

      // When scenario passes, stale file is pruned and new 24-bit circular black-bg shot passes.
      val passReport =
        ScenarioRunner.execute(
          spec = spec,
          reportDir = File(rootDir, "pass"),
          transport = FakeStoreTransport(solidPng(454, 454, Color.CYAN)),
          storeLocale = "en-US",
          storeDevice = "wear",
          storeOutBase = rootDir,
        )
      assertTrue(passReport.passed)
      assertFalse(stale.exists(), "stale screenshot should be pruned when clean=true")
      val fresh = File(rootDir, "play/listings/en-US/graphics/wear-screenshots/01_watch.png")
      assertTrue(fresh.isFile)

      val validation =
        StoreScreenshots.validateDirectory(File(rootDir, "play/listings"), StoreLayout.GPP)
      assertTrue(validation.ok, "validation failed: ${validation.issues}")
      assertEquals(1, validation.checkedFiles)
    } finally {
      rootDir.deleteRecursively()
    }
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
          assertFalse(img.colorModel.hasAlpha(), "framed PNG must be 24-bit without alpha")
          produced += file
        }
      }
      assertEquals(12, produced.size)

      val validation = StoreScreenshots.validateDirectory(fastlaneRoot, StoreLayout.FASTLANE)
      assertTrue(validation.ok, "fastlane validation failed: ${validation.issues}")
      assertEquals(12, validation.checkedFiles)
    } finally {
      rootDir.deleteRecursively()
    }
  }
}
