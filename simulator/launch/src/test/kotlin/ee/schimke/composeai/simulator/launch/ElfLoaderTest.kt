package ee.schimke.composeai.simulator.launch

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val ElfLoaderTest by testSuite {
  testFixture { ElfLoaderFixture() } closeWith
    {
      clean()
    } asContextForEach
    {
      test("a mac takes it unless told not to") {
        assertEquals("libelfloader.dylib", loader(null, "macos-arm64")?.name)
        assertNull(loader("off", "macos-arm64"))
        assertEquals(emptyList(), logs)
      }

      test("linux takes it unless told not to") {
        assertEquals("libelfloader.so", loader(null, "linux-x86_64")?.name)
        assertEquals("libelfloader.so", loader("", "linux-x86_64")?.name)
        assertEquals("libelfloader.so", loader("on", "linux-x86_64")?.name)
        assertNull(loader("off", "linux-x86_64"))
        assertEquals(emptyList(), logs)
      }

      test("named stand ins are for every library unless the loader is asked for") {
        val sidecar = sidecar()
        val app = apk("lib/x86_64/liba.so")
        fun loader(vararg env: Pair<String, String>, platform: String = "linux-x86_64") =
          ElfLoader.loaderFor(app, env.toMap()::get, { sidecar }, logs::add, platform)
        assertNull(loader(BionicLibraries.ENV to "/stand-ins"))
        assertNotNull(loader(BionicLibraries.ENV to "off"))
        assertNotNull(loader(BionicLibraries.ENV to "/stand-ins", ElfLoader.ENV to "on"))
        assertNotNull(loader(BionicLibraries.ENV to "/stand-ins", platform = "macos-arm64"))
        assertEquals(emptyList(), logs)
      }

      test("a host without one says so when asked") {
        assertNull(loader(null, "windows-x86_64"))
        assertEquals(emptyList(), logs)
        assertNull(loader("on", "windows-x86_64"))
        assertTrue(logs.single().contains("windows-x86_64"), logs.toString())
      }

      test("a directory names another build") {
        val built = File(root, "built").apply { mkdirs() }
        assertNull(loader(built.path, "linux-x86_64"))
        assertTrue(logs.single().contains("has no libelfloader.so"), logs.toString())
        File(built, "libelfloader.so").writeText("mine")
        assertEquals("mine", loader(built.path, "linux-x86_64")?.readText())
      }

      test("a react native app on a mac does without unless asked") {
        val app = apk("lib/arm64-v8a/libreactnative.so", "lib/arm64-v8a/liba.so")
        assertNull(loader(null, "macos-arm64", app))
        assertNotNull(loader("on", "macos-arm64", app))
        assertEquals(emptyList(), logs)
      }

      test("a react native app on linux runs all its libraries in it") {
        sidecar()
        val host = AppSimulatorHost(home = root, cacheDir = File(root, "cache/composeai/apks"))
        val other = apk("lib/x86_64/liba.so", name = "other.apk")
        val app = apk("lib/x86_64/libreactnative.so", "lib/x86_64/liba.so")
        fun natives(apk: File, setting: String?) =
          AppSimulatorLauncher.elfReactNatives(
            host,
            apk,
            { setting.takeIf { _ -> it == ElfLoader.ENV } },
            logs::add,
            "linux-x86_64",
          )
        assertNull(natives(app, "off"))
        assertNull(natives(other, null))
        val dir = assertNotNull(natives(app, null)).dirs.single()
        assertTrue(File(dir, "lib/libreactnative.so").isFile)
        assertTrue(File(dir, "lib/liba.so").isFile)
        assertEquals(emptyList(), logs)
      }

      test("readies this hosts libraries once and with the loader") {
        val app =
          apk(
            "lib/arm64-v8a/liba.so",
            "lib/arm64-v8a/libhosted.so",
            "lib/arm64-v8a/libflutter.so",
            "lib/arm64-v8a/notes.txt",
            "lib/x86_64/liba.so",
          )
        val loader = File(sidecar(), "macos-arm64/libelfloader.dylib")
        fun ready() =
          ElfLoader.prepare(
            app,
            loader,
            File(root, "cache"),
            logs::add,
            "macos-arm64",
            skip = setOf("libhosted.so"),
            exclude = setOf("libflutter.so"),
          )
        val dir = assertNotNull(ready())
        // One a host build stands in for is there for the APK's libraries that link it.
        assertEquals(
          listOf(".extracted", "liba.so", "libhosted.so"),
          File(dir, "lib").list()!!.sorted(),
        )
        assertEquals("lib/arm64-v8a/liba.so", File(dir, "lib/liba.so").readText())
        assertEquals(loader.readText(), File(dir, "runtime/libelfloader.dylib").readText())
        val made = File(dir, "lib/liba.so").lastModified()
        assertEquals(dir, ready())
        assertEquals(made, File(dir, "lib/liba.so").lastModified())
        loader.writeText("rebuilt")
        assertNotEquals(dir, ready())
        assertEquals(emptyList(), logs)
      }

      test("readies nothing without a library to run") {
        val cache = File(root, "cache")
        val loader = File(sidecar(), "macos-arm64/libelfloader.dylib")
        fun ready(app: File) =
          ElfLoader.prepare(
            app,
            loader,
            cache,
            logs::add,
            "macos-arm64",
            skip = setOf("libhosted.so"),
          )
        assertNull(ready(apk("classes.dex")))
        assertNull(ready(apk("lib/arm64-v8a/libhosted.so")))
        assertEquals(emptyList(), logs)
        assertNull(ready(apk("lib/armeabi-v7a/liba.so", "lib/x86_64/liba.so")))
        assertTrue(logs.single().contains("only armeabi-v7a, x86_64"), logs.toString())
      }

      test("a session runs the libraries that no host build serves") {
        sidecar()
        val cache = File(root, "cache/composeai/apks")
        val host = AppSimulatorHost(home = root, cacheDir = cache)
        val app = apk("lib/x86_64/liba.so", "lib/x86_64/libhosted.so")
        fun natives(setting: String?) =
          AppSimulatorLauncher.elfNatives(
            host,
            app,
            setOf("libhosted.so"),
            emptySet(),
            { setting.takeIf { _ -> it == ElfLoader.ENV } },
            logs::add,
            "linux-x86_64",
          )
        assertNull(natives("off"))
        val natives = assertNotNull(natives(null))
        val dir = natives.dirs.single()
        assertEquals(mapOf(ElfLoader.PROPERTY to dir.path), natives.properties)
        assertTrue(File(dir, "lib/liba.so").isFile)
        assertEquals(emptyList(), dir.listFiles { f -> f.name.endsWith(".so") }!!.toList())
        assertEquals(emptyList(), logs)
      }

      test("a report counts out what needs graphics or audio") {
        val dir = File(root, "readied")
        fixture.copyRecursively(File(dir, "lib"))
        File(dir, "lib/libtext.so").writeText("not a library")
        assertEquals(
          setOf(
            "libelfborrows.so",
            "libelfcalledback.so", // these four the loader refuses as the app loads one
            "libelfcallsback.so",
            "libelfcirclea.so",
            "libelfcircleb.so",
            "libelfcxx.so",
            "libelfcxxabi.so",
            "libelffixture.so",
            "libelffixturedep.so",
            "libelflibc.so",
            "libelfonloadfails.so", // only running it says that it fails
            "libelfonloadthrows.so", // likewise
            "libelfopened.so",
          ),
          ElfLoader.served(dir),
        )
        // The stand-ins for the platform's serve those two.
        File(dir, "platform").mkdir()
        assertTrue(
          ElfLoader.served(dir).containsAll(setOf("libelfunserved.so", "libelfneedsunserved.so")),
        )
      }

      test("linux has the stand ins for the platforms graphics and audio") {
        val loader = File(sidecar(), "linux-x86_64/libelfloader.so")
        val standIns = File(root, "lib-bionic").apply { mkdirs() }
        for (name in listOf("libEGL.so", "libaaudio.so", "libc.so")) File(standIns, name)
          .writeText(name)
        val app = apk("lib/x86_64/liba.so")
        fun ready(standIns: File?) =
          assertNotNull(
            ElfLoader.prepare(
              app,
              loader,
              File(root, "cache"),
              logs::add,
              "linux-x86_64",
              standIns = standIns,
            ),
          )
        val without = ready(null)
        assertEquals(mapOf(ElfLoader.PROPERTY to without.path), ElfLoader.properties(without))
        val dir = ready(standIns)
        val platform = File(dir, "platform")
        // The C library is the loader's own.
        assertEquals(listOf("libEGL.so", "libaaudio.so"), platform.list()!!.sorted())
        assertEquals(
          mapOf(ElfLoader.PROPERTY to dir.path, BionicLibraries.PROPERTY to platform.path),
          ElfLoader.properties(dir),
        )
      }

      test("jna runs in the loader on linux") {
        val sidecar = sidecar()
        val app = apk("lib/x86_64/libjnidispatch.so", "lib/arm64-v8a/libjnidispatch.so")
        fun runs(apk: File, setting: String, platform: String) =
          ElfLoader.runsJna(
            apk,
            { setting.takeIf { _ -> it == ElfLoader.ENV } },
            { sidecar },
            platform,
          )
        assertTrue(runs(app, "on", "linux-x86_64"))
        assertEquals(false, runs(app, "off", "linux-x86_64"))
        assertEquals(false, runs(app, "on", "macos-arm64"))
        assertEquals(false, runs(apk("lib/x86_64/liba.so", name = "b.apk"), "on", "linux-x86_64"))
        val loader = File(sidecar, "linux-x86_64/libelfloader.so")
        val dir =
          assertNotNull(
            ElfLoader.prepare(app, loader, File(root, "cache"), logs::add, "linux-x86_64"),
          )
        assertEquals(
          mapOf(
            ElfLoader.PROPERTY to dir.path,
            "jna.nosys" to "false",
            "jna.library.path" to File(dir, "lib").path,
          ),
          ElfLoader.properties(dir),
        )
      }
    }
}

private class ElfLoaderFixture {
  val root = createTempDirectory("elf-loader").toFile()

  val logs = mutableListOf<String>()

  /** `:simulator-host`'s Android libraries, as its ElfLibrariesTest runs them. */
  val fixture = File("../host/src/test/resources/elf-fixture/arm64-v8a")

  fun clean() {
    root.deleteRecursively()
  }

  fun apk(vararg entries: String, name: String = "app.apk"): File {
    val apk = File(root, name)
    ZipOutputStream(apk.outputStream()).use { zip ->
      for (entry in entries) {
        zip.putNextEntry(ZipEntry(entry))
        zip.write(entry.toByteArray())
      }
    }
    return apk
  }

  fun sidecar(): File {
    for (path in listOf("macos-arm64/libelfloader.dylib", "linux-x86_64/libelfloader.so")) {
      File(root, "lib-elfloader/$path").apply { parentFile.mkdirs() }.writeText(path)
    }
    return File(root, "lib-elfloader")
  }

  fun loader(setting: String?, platform: String?, apk: File = apk("lib/x86_64/liba.so")) =
    ElfLoader.loaderFor(
      apk,
      { if (it == ElfLoader.ENV) setting else null },
      ::sidecar,
      logs::add,
      platform,
    )
}
