package ee.schimke.composeai.simulator.launch

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder

/** [FlutterEngines.resolve]: a Flutter debug APK's engine, from a provisioned directory. */
class FlutterEnginesTest {
  @get:Rule val tmp = TemporaryFolder()

  private val revision = "243fd893673d44defeb76ee3f6d310a5f386b419"
  private val other = "0e5d8d1be81b22f5529a41cf4810dd89b63527ba"

  private fun apk(name: String, debug: Boolean = true, flutter: Boolean = true): File =
    tmp.newFile(name).also { file ->
      ZipOutputStream(file.outputStream()).use { zip ->
        if (debug) {
          zip.putNextEntry(ZipEntry(FlutterEngines.KERNEL))
          zip.closeEntry()
        }
        if (flutter) {
          zip.putNextEntry(ZipEntry("lib/x86_64/libflutter.so"))
          zip.write("\u0000$other\u0000$revision\u0000".toByteArray(Charsets.US_ASCII))
          zip.closeEntry()
        }
        zip.putNextEntry(ZipEntry("classes.dex"))
        zip.closeEntry()
      }
    }

  private fun home(): File =
    tmp.newFolder("home").also {
      File(it, "lib-flutter/libflutter.so").apply { parentFile.mkdirs() }.writeText("shim")
    }

  private fun provisioned(
    vararg files: String = arrayOf("libflutter_engine.so", "icudtl.dat", ".complete"),
  ): File =
    tmp.newFolder("host-natives").also { root ->
      val dir = File(root, "flutter/$revision").apply { mkdirs() }
      for (name in files) File(dir, name).writeText(name)
    }

  @Test
  fun `a Flutter debug APK gets the shim and its revision's engine`() {
    val home = home()
    val root = provisioned()

    val resolution = FlutterEngines.resolve(apk("app.apk"), root, home) { error(it) }

    // The engine's directory as well as the shim's: a jail mounts exactly these.
    assertEquals(
      listOf(File(home, "lib-flutter"), File(root, "flutter/$revision")),
      resolution.dirs,
    )
    assertEquals(
      mapOf(FlutterEngines.PROPERTY to File(root, "flutter/$revision").absolutePath),
      resolution.properties,
    )
    assertEquals(setOf("libflutter.so"), resolution.served)
  }

  @Test
  fun `other APKs, release builds and missing engines get nothing`() {
    val home = home()
    val logs = mutableListOf<String>()
    val log: (String) -> Unit = { logs += it }

    val root = provisioned()
    assertEquals(
      HostNatives.Resolution.NONE,
      FlutterEngines.resolve(apk("plain.apk", flutter = false), root, home, log),
    )
    assertEquals(
      HostNatives.Resolution.NONE,
      FlutterEngines.resolve(apk("release.apk", debug = false), root, home, log),
    )
    assertTrue(logs.isEmpty())

    // An unfinished engine (no .complete) is not one.
    root.deleteRecursively()
    val unfinished = provisioned("libflutter_engine.so", "icudtl.dat")
    assertEquals(
      HostNatives.Resolution.NONE,
      FlutterEngines.resolve(apk("app.apk"), unfinished, home, log),
    )
    assertTrue(logs.single().contains(revision))

    logs.clear()
    assertEquals(
      HostNatives.Resolution.NONE,
      FlutterEngines.resolve(apk("app2.apk"), unfinished, null, log),
    )
    assertTrue(logs.single().contains("no host Flutter shim"))
  }
}
