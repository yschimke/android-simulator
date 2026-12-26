package ee.schimke.composeai.cli.simulator.desktop

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `android-simulator open --register`: the "Open with" entries, written under a scratch home. */
val FileAssociationsTest by testSuite {
  testFixture { FileAssociationsFixture() } asContextForEach
    {
      test("linux - an open-with entry for the apk type, its glob, and unregister removes both") {
        val associations = associations(DesktopOs.LINUX, mapOf("JAVA_HOME" to "/opt/jdk"))
        val record = associations.register(command, makeDefault = true)
        val entry = File(home, ".local/share/applications/android-simulator-open.desktop")
        assertEquals(
          """
      [Desktop Entry]
      Type=Application
      Version=1.5
      Name=Android Simulator
      GenericName=Android app runner
      Comment=Open an Android app in a window, or a watch face as a desk clock
      Exec=env JAVA_HOME=/opt/jdk ${command.absolutePath} open %f
      Icon=application-vnd.android.package-archive
      Terminal=false
      NoDisplay=true
      MimeType=application/vnd.android.package-archive;
      Categories=Utility;

      """
            .trimIndent(),
          entry.readText(),
        )
        assertTrue(
          File(home, ".local/share/mime/packages/android-simulator-apk.xml")
            .readText()
            .contains("*.apk"),
        )
        assertTrue(
          listOf("xdg-mime", "default", FileAssociations.DESKTOP_ID, FileAssociations.MIME_TYPE) in
            tools,
        )
        val handoff = File(home, ".local/share/applications/${FileAssociations.HANDOFF_DESKTOP_ID}")
        assertTrue(handoff.readText().contains("open %u"))
        assertTrue(handoff.readText().contains("MimeType=x-scheme-handler/android-simulator;"))
        assertTrue(
          listOf(
            "xdg-mime",
            "default",
            FileAssociations.HANDOFF_DESKTOP_ID,
            FileAssociations.HANDOFF_MIME,
          ) in tools,
        )
        assertTrue(record.isDefault)
        assertEquals(record, associations.record())
        associations.unregister()
        assertFalse(entry.exists())
        assertFalse(handoff.exists())
        assertNull(associations.record())
      }

      test("the entry passes desktop-file-validate when it is installed") {
        val validate =
          listOf("/usr/bin/desktop-file-validate", "/usr/local/bin/desktop-file-validate")
            .map(::File)
            .firstOrNull { it.canExecute() } ?: return@test
        associations(DesktopOs.LINUX).register(command, makeDefault = false)
        val entry = File(home, ".local/share/applications/android-simulator-open.desktop")
        val process = ProcessBuilder(validate.path, entry.path).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), output)
      }

      test("macos - a bundle that offers to open apks and passes the finder's file on") {
        associations(DesktopOs.MAC).register(command, makeDefault = false)
        val bundle = File(home, "Applications/Android Simulator.app")
        val plist = File(bundle, "Contents/Info.plist").readText()
        assertTrue("<string>com.android.package-archive</string>" in plist)
        assertTrue("<string>Alternate</string>" in plist)
        assertTrue("<string>apk</string>" in plist)
        val launcher = File(bundle, "Contents/MacOS/${DesktopEntries.MAC_EXECUTABLE}")
        assertTrue(launcher.canExecute())
        assertTrue(launcher.readText().contains("exec '${command.absolutePath}' open \"\$@\""))
        assertTrue(tools.any { it.last() == bundle.absolutePath && "-f" in it })
      }

      test("windows - a progid listed in open-with, and unregister deletes exactly it") {
        val associations =
          associations(DesktopOs.WINDOWS, mapOf("APPDATA" to File(root, "roaming").path))
        associations.register(command, makeDefault = false)
        val launcher = File(root, "roaming/android-simulator/open.cmd")
        assertTrue(launcher.readText().contains("open %*"))
        assertTrue(
          listOf(
            "reg",
            "add",
            "HKCU\\Software\\Classes\\AndroidSimulator.apk\\shell\\open\\command",
            "/ve",
            "/d",
            "\"${launcher.absolutePath}\" \"%1\"",
            "/f",
          ) in tools,
        )
        assertTrue(tools.none { it.size > 3 && it[2] == "HKCU\\Software\\Classes\\.apk" })
        assertTrue(
          listOf(
            "reg",
            "add",
            "HKCU\\Software\\Classes\\android-simulator",
            "/v",
            "URL Protocol",
            "/d",
            "",
            "/f",
          ) in tools,
        )
        tools.clear()
        associations.unregister()
        assertEquals(
          listOf(
            listOf(
              "reg",
              "delete",
              "HKCU\\Software\\Classes\\.apk\\OpenWithProgids",
              "/v",
              "AndroidSimulator.apk",
              "/f",
            ),
            listOf("reg", "delete", "HKCU\\Software\\Classes\\AndroidSimulator.apk", "/f"),
            listOf("reg", "delete", "HKCU\\Software\\Classes\\android-simulator", "/f"),
          ),
          tools,
        )
        assertFalse(launcher.exists())
      }
    }
}

private class FileAssociationsFixture {
  val root: File = Files.createTempDirectory("associations").toFile()

  val home = File(root, "home").also { it.mkdirs() }

  val command = File(root, "dist/bin/android-simulator")

  val tools = mutableListOf<List<String>>()

  fun associations(os: DesktopOs, env: Map<String, String> = emptyMap()) =
    FileAssociations(
      os = os,
      home = home,
      env = env,
      runTool = {
        tools += it
        0
      },
    )
}
