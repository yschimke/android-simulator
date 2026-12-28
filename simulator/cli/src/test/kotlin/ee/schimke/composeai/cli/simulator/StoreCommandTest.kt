package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.scenario.StoreDeviceClass
import ee.schimke.composeai.simulator.scenario.StoreLayout
import ee.schimke.composeai.simulator.scenario.StoreScreenshots
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val StoreCommandTest by testSuite {
  test("init scaffolds fastlane multi form factor and action") {
    val dir = createTempDirectory("store-init-fastlane").toFile()
    try {
      val cmd = StoreCommand(listOf("init"))
      val exit =
        cmd.init(listOf("--layout", "fastlane", "--form-factors", "phone,tablet,wear", dir.path))
      assertEquals(0, exit)

      val manifestFile = File(dir, "store/screenshots.yaml")
      val phoneScenario = File(dir, "store/phone.yaml")
      val wearScenario = File(dir, "store/wear.yaml")
      val actionFile = File(dir, "fastlane/actions/android_simulator_screenshots.rb")

      assertTrue(manifestFile.isFile)
      assertTrue(phoneScenario.isFile)
      assertTrue(wearScenario.isFile)
      assertTrue(actionFile.isFile)

      val manifest = StoreCommand.parseManifestOrSingle(manifestFile)
      assertEquals(StoreLayout.FASTLANE, manifest.layout)
      assertEquals(2, manifest.targets.size)
      assertEquals("phone", manifest.targets[0].name)
      assertEquals("wear", manifest.targets[1].name)
      assertEquals("wear", manifest.targets[1].formFactor)

      val actionText = actionFile.readText()
      assertTrue("AndroidSimulatorScreenshotsAction" in actionText)
      assertTrue("\"store\", \"update\", \"--layout\", \"fastlane\"" in actionText)
    } finally {
      dir.deleteRecursively()
    }
  }

  test("init scaffolds agpp gradle tasks and correct play listings path") {
    val dir = createTempDirectory("store-init-agpp").toFile()
    try {
      val cmd = StoreCommand(listOf("init"))
      val exit =
        cmd.init(
          listOf(
            "--layout",
            "agpp",
            "--module",
            "app",
            "--variant",
            "release",
            "--form-factors",
            "phone,wear",
            dir.path,
          ),
        )
      assertEquals(0, exit)

      val manifestFile = File(dir, "store/screenshots.yaml")
      val gradleFile = File(dir, "store/play-screenshots.gradle.kts")
      assertTrue(manifestFile.isFile)
      assertTrue(gradleFile.isFile)

      val manifest = StoreCommand.parseManifestOrSingle(manifestFile)
      assertEquals(StoreLayout.GPP, manifest.layout)
      assertEquals(
        File(dir, "app/src/release/play/listings").canonicalFile,
        manifest.outDir?.canonicalFile,
      )

      val gradleText = gradleFile.readText()
      assertTrue("updatePlayScreenshots" in gradleText)
      assertTrue("validatePlayScreenshots" in gradleText)
      assertTrue("app/src/release/play/listings" in gradleText)
    } finally {
      dir.deleteRecursively()
    }
  }

  test("update runs each target with overrides and validates output") {
    val dir = createTempDirectory("store-update").toFile()
    try {
      val phoneYaml =
        File(dir, "store/phone.yaml").apply {
          parentFile.mkdirs()
          writeText("name: phone\nsteps:\n  - storeShot: 01_home\n")
        }
      val wearYaml =
        File(dir, "store/wear.yaml").apply {
          writeText("name: wear\nsteps:\n  - storeShot: 01_watch\n")
        }
      val manifestFile =
        File(dir, "store/screenshots.yaml").apply {
          writeText(
            """
            layout: agpp
            out: ../app/src/main/play/listings
            clean: true
            targets:
              - name: phone
                apk: ../app.apk
                scenario: phone.yaml
              - name: wear
                apk: ../wear.apk
                formFactor: wear
                scenario: wear.yaml
            """
              .trimIndent(),
          )
        }

      val invocations = mutableListOf<List<String>>()
      val cmd =
        StoreCommand(
          args = emptyList(),
          runSimulator = { cliArgs ->
            invocations += cliArgs
            val outRoot = File(cliArgs.flagValue("--store-out")!!)
            val isWear = cliArgs.flagValue("--form-factor") == "wear"
            if (isWear) {
              val wearImg =
                StoreScreenshots.compose(solidRgb(454, 454, Color.CYAN), StoreDeviceClass.WEAR)
              StoreScreenshots.writePng(
                wearImg,
                StoreScreenshots.outputFile(
                  outRoot,
                  StoreLayout.GPP,
                  "en-US",
                  StoreDeviceClass.WEAR,
                  "01_watch",
                ),
              )
            } else {
              val phoneImg =
                StoreScreenshots.compose(solidRgb(411, 891, Color.BLUE), StoreDeviceClass.PHONE)
              StoreScreenshots.writePng(
                phoneImg,
                StoreScreenshots.outputFile(
                  outRoot,
                  StoreLayout.GPP,
                  "en-US",
                  StoreDeviceClass.PHONE,
                  "01_home",
                ),
              )
              StoreScreenshots.writePng(
                phoneImg,
                StoreScreenshots.outputFile(
                  outRoot,
                  StoreLayout.GPP,
                  "en-US",
                  StoreDeviceClass.PHONE,
                  "02_detail",
                ),
              )
            }
            0
          },
        )

      val exit = cmd.update(listOf(manifestFile.path))
      assertEquals(0, exit)
      assertEquals(2, invocations.size)
      assertEquals(
        phoneYaml.canonicalPath,
        File(invocations[0].flagValue("--scenario")!!).canonicalPath,
      )
      assertEquals("gpp", invocations[0].flagValue("--store-layout"))
      assertTrue("--store-clean" in invocations[0])
      assertEquals(
        wearYaml.canonicalPath,
        File(invocations[1].flagValue("--scenario")!!).canonicalPath,
      )
      assertEquals("wear", invocations[1].flagValue("--form-factor"))

      // Validate subcommand also passes on the generated AGPP tree.
      val playDir = File(dir, "app/src/main/play/listings")
      assertEquals(0, cmd.validate(listOf(playDir.path)))

      // Corrupt a Wear screenshot with white corners -> validate fails with exit 2.
      val badWear = File(playDir, "en-US/graphics/wear-screenshots/01_watch.png")
      ImageIO.write(solidRgb(454, 454, Color.WHITE), "png", badWear)
      assertEquals(2, cmd.validate(listOf("--json", playDir.path)))
    } finally {
      dir.deleteRecursively()
    }
  }

  test("resolve java executable prefers java home over launcher") {
    val dir = java.nio.file.Files.createTempDirectory("store-java-home").toFile()
    try {
      val bin = File(dir, "bin").apply { mkdirs() }
      val unixJava = File(bin, "java").apply { writeText("") }
      val winJava = File(bin, "java.exe").apply { writeText("") }
      assertEquals(unixJava.absolutePath, StoreCommand.resolveJavaExecutable(dir.path, "Linux"))
      assertEquals(winJava.absolutePath, StoreCommand.resolveJavaExecutable(dir.path, "Windows 11"))
    } finally {
      dir.deleteRecursively()
    }
  }
}

private fun solidRgb(w: Int, h: Int, color: Color): BufferedImage =
  BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).apply {
    createGraphics().apply {
      this.color = color
      fillRect(0, 0, w, h)
      dispose()
    }
  }
