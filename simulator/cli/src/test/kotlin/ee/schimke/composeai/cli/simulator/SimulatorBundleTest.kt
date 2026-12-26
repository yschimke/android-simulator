package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Prebuilt bundles: their dex-free APK, `bundle.json`, and when a simulator refuses one. */
val SimulatorBundleTest by testSuite {
  testFixture { SimulatorBundleFixture() } asContextForEach
    {
      test("an apk without code keeps everything but the dex") {
        val out = File(dir, "stripped.apk")

        SplitApks.withoutCode(apkWithCode(), out)

        val names = ZipFile(out).use { zip -> zip.entries().asSequence().map { it.name }.toList() }
        assertEquals(
          listOf("AndroidManifest.xml", "lib/x86_64/libnative.so", "assets/data.txt"),
          names,
        )
      }

      test("an apk without code keeps its signing block") {
        val out = File(dir, "stripped.apk")

        SplitApks.withoutCode(signedBase, out)

        assertTrue(String(out.readBytes(), Charsets.ISO_8859_1).contains("APK Sig Block 42"))
        ZipFile(out).use { zip -> assertNotNull(zip.getEntry("resources.arsc")) }
      }

      test("a written bundle reads back and owns its apk") {
        val bundle =
          SimulatorBundle.write(File(dir, "app.simapp"), apkWithCode(), classesJar(), manifest())

        assertEquals(manifest(), SimulatorBundle.read(bundle.dir).manifest)
        assertEquals(bundle.dir, SimulatorBundle.ownerOf(bundle.apk)?.dir)
        assertNull(SimulatorBundle.ownerOf(apkWithCode()))
        assertEquals(listOf("app.simapp"), dir.list()!!.filter { it.startsWith("app.simapp") })
        ZipFile(bundle.apk).use { zip -> assertNull(zip.getEntry("classes.dex")) }
      }

      test("a bundle leaves another directory of its staging name alone") {
        val other = File(dir, "app.simapp.partial").also { it.mkdirs() }
        File(other, "notes.txt").writeText("mine")

        SimulatorBundle.write(File(dir, "app.simapp"), apkWithCode(), classesJar(), manifest())

        assertEquals("mine", File(other, "notes.txt").readText())
      }

      test("a bundle is not written over something else") {
        val other = File(dir, "taken.simapp").also { it.mkdirs() }
        File(other, "notes.txt").writeText("mine")

        assertFailsWith<IllegalArgumentException> {
          SimulatorBundle.write(other, apkWithCode(), classesJar(), manifest())
        }
        assertEquals("mine", File(other, "notes.txt").readText())
      }

      test("a bundle runs only where its stamps match") {
        val bundle =
          SimulatorBundle.write(File(dir, "app.simapp"), apkWithCode(), classesJar(), manifest())

        assertNull(bundle.mismatch("conv", "reloc"))
        val converter = assertNotNull(bundle.mismatch("other", "reloc"))
        assertTrue("another simulator's converter" in converter, converter)
        assertTrue("android-simulator bundle code.apk -o app.simapp" in converter, converter)
        assertNotNull(bundle.mismatch("conv", "other"))
      }

      test("a bundle of another format is refused") {
        val bundle =
          SimulatorBundle.write(File(dir, "app.simapp"), apkWithCode(), classesJar(), manifest())
        val json = File(bundle.dir, SimulatorBundle.BUNDLE_JSON)
        json.writeText(json.readText().replace("\"format\": 1", "\"format\": 99"))

        val error = assertFailsWith<IllegalArgumentException> { SimulatorBundle.read(bundle.dir) }
        assertTrue("format 99" in error.message.orEmpty(), error.message)
      }

      test("a bundles form factor is the one recorded from its dex") {
        val recorded = "formFactor=glimmer\tprojectedActivity=com.example.Glasses\twff=false"
        val bundle =
          SimulatorBundle.write(
            File(dir, "app.simapp"),
            apkWithCode(),
            classesJar(),
            manifest(recorded),
          )

        val detected = ApkFormFactor.inspect(bundle.apk)

        assertEquals(ApkFormFactor.GLIMMER, detected.formFactor)
        assertEquals("com.example.Glasses", detected.projectedActivity)
      }

      test("the bundle verb names its output") {
        assertEquals(
          listOf("app.apk", "--sdk", "35", "--bundle-out", "out.simapp"),
          AndroidSimulatorCommand.bundleCommandLine(
            listOf("app.apk", "-o", "out.simapp", "--sdk", "35"),
          ),
        )
        assertEquals(
          listOf("/apks/app-debug.apk", "--bundle-out", "app-debug.simapp"),
          AndroidSimulatorCommand.bundleCommandLine(listOf("/apks/app-debug.apk")),
        )
      }

      test("system apps are the bundles this simulator runs") {
        val lib = File(dir, "lib-apps").also { it.mkdirs() }
        SimulatorBundle.write(File(lib, "clock.simapp"), apkWithCode(), classesJar(), manifest())
        SimulatorBundle.write(
          File(lib, "old.simapp"),
          apkWithCode(),
          classesJar(),
          manifest().copy(packageName = "com.example.old", converter = "older"),
        )
        File(lib, "broken.simapp").mkdirs()
        File(lib, "broken.simapp/bundle.json").writeText("{}")
        File(lib, "notes").mkdirs()
        val warnings = mutableListOf<String>()

        val usable = SystemAppBundles.usable(lib, "conv", "reloc") { warnings += it }

        assertEquals(listOf("com.example"), usable.map { it.manifest.packageName })
        assertEquals(2, warnings.size, warnings.joinToString("\n"))
        assertTrue(
          warnings.any { "old.simapp" in it && "another simulator" in it },
          warnings.toString(),
        )
        assertTrue(warnings.any { "broken.simapp" in it }, warnings.toString())
        assertEquals(emptyList(), SystemAppBundles.usable(null, "conv", "reloc") {})
      }
    }
}

private class SimulatorBundleFixture {
  val dir: File = Files.createTempDirectory("bundle").toFile()

  /** The split fixtures' signed base APK, which has a v2 Signing Block and no dex. */
  val signedBase: File by lazy {
    File(dir, "base.apk").also { out ->
      javaClass.getResourceAsStream("/splits/base.apk")!!.use { input ->
        out.outputStream().use { input.copyTo(it) }
      }
    }
  }

  fun apkWithCode(): File =
    File(dir, "code.apk").also { file ->
      ZipOutputStream(file.outputStream()).use { zip ->
        for ((name, bytes) in
          listOf(
            "AndroidManifest.xml" to byteArrayOf(1, 2, 3),
            "classes.dex" to byteArrayOf(4),
            "classes2.dex" to byteArrayOf(5),
            "lib/x86_64/libnative.so" to byteArrayOf(6),
            "assets/data.txt" to "data".toByteArray(),
          )) {
          zip.putNextEntry(ZipEntry(name))
          zip.write(bytes)
          zip.closeEntry()
        }
      }
    }

  fun manifest(formFactor: String = "formFactor=phone\twff=false\tpushClient=false") =
    SimulatorBundle.Manifest(
      packageName = "com.example",
      source = "code.apk",
      sourceSha256 = "00",
      converter = "conv",
      platform = "android-36",
      relocation = "reloc",
      formFactor = formFactor,
    )

  fun classesJar(): File =
    File(dir, "classes.jar").also { it.writeBytes(byteArrayOf(0x50, 0x4b, 5, 6)) }
}
