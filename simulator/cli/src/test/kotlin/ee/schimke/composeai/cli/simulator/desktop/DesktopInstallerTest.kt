package ee.schimke.composeai.cli.simulator.desktop

import de.infix.testBalloon.framework.core.testSuite
import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `android-simulator desktop install`'s launcher entries, written under a scratch home. */
val DesktopInstallerTest by testSuite {
  testFixture { DesktopInstallerFixture() } asContextForEach
    {
      test("linux - a desktop entry, hicolor icons, and the APK beside the profile") {
        val installer = installer(DesktopOs.LINUX, mapOf("ANDROID_HOME" to "/opt/sdk"))
        val record = install(installer, args = listOf("--links", "open"))
        val pkg = "com.example.launcher"
        val profile = File(home, ".local/share/android-simulator/apps/$pkg")
        val desktop = File(home, ".local/share/applications/android-simulator-$pkg.desktop")
        assertEquals(desktop.absolutePath, record.launcher)
        assertEquals(File(profile, "app.apk").absolutePath, record.apk)
        assertTrue(File(record.apk).isFile)
        val apk = File(profile, "app.apk").absolutePath
        assertEquals(
          """
      [Desktop Entry]
      Type=Application
      Version=1.5
      Name=Launcher & Co
      Comment=Launcher & Co, an Android app run by android-simulator
      Exec=env ANDROID_HOME=/opt/sdk ${command.absolutePath} --desktop "$apk" --links open
      Icon=android-simulator-$pkg
      Terminal=false
      Categories=Office;
      StartupWMClass=android-simulator-$pkg
      X-AndroidSimulator-Package=$pkg
      X-AndroidSimulator-Version=2.5.1-beta

      """
            .trimIndent(),
          desktop.readText(),
        )
        for (size in IconFiles.HICOLOR_SIZES) {
          val png =
            File(home, ".local/share/icons/hicolor/${size}x$size/apps/android-simulator-$pkg.png")
          assertEquals(size, ImageIO.read(png).width, "$png")
        }
        assertEquals(DesktopLaunch.wmClass(pkg), "android-simulator-$pkg")
        assertTrue(tools.any { it.first() == "update-desktop-database" })
        assertEquals(listOf(record.packageName), installer.list().map { it.packageName })
      }

      test("linux - uninstall removes what install wrote and keeps the data, purge takes it too") {
        val installer = installer(DesktopOs.LINUX)
        val record = install(installer)
        val profile = installer.profileOf(record.packageName).dir
        File(profile, "data/data").mkdirs()
        File(profile, "data/data/prefs.xml").writeText("kept")
        val outside = record.files.map(::File)
        assertTrue(outside.all { it.isFile })

        assertEquals(
          record.launcher,
          installer.uninstall(record.packageName, purge = false)?.launcher,
        )
        assertTrue(outside.none { it.exists() })
        assertFalse(File(profile, "app.apk").exists())
        assertFalse(File(profile, DesktopInstaller.RECORD).exists())
        assertEquals("kept", File(profile, "data/data/prefs.xml").readText())
        assertTrue(installer.list().isEmpty())
        assertNull(installer.uninstall(record.packageName, purge = false))

        installer.uninstall(record.packageName, purge = true)
        assertFalse(profile.exists())
      }

      test("linux - reinstalling keeps the data") {
        val installer = installer(DesktopOs.LINUX)
        val first = install(installer)
        val data =
          File(installer.profileOf(first.packageName).dir, "data/x").also {
            it.parentFile.mkdirs()
            it.writeText("1")
          }
        install(installer)
        assertEquals("1", data.readText())
      }

      test("cmd tokens are always quoted, so metacharacters in a path stay literal") {
        assertEquals(
          "\"C:\\Tools&Apps (x86)\\bin\"",
          DesktopEntries.cmdArg("C:\\Tools&Apps (x86)\\bin"),
        )
        assertEquals("\"100%%\"", DesktopEntries.cmdArg("100%"))
        assertEquals("\"say \"\"hi\"\"\"", DesktopEntries.cmdArg("say \"hi\""))
      }

      test("a windows launcher runs an installer's exe as it is, and a start script as its bat") {
        fun entry(command: String) =
          DesktopInstaller.Entry(
            packageName = "com.example",
            label = "Example",
            versionName = null,
            versionCode = null,
            category = null,
            exec = listOf(command, "--desktop", "C:\\apps\\app.apk"),
            env = emptyList(),
            icon = { size, shape -> ApkIcon.monogram("E", "com.example", size, shape) },
          )
        val exe = File("C:/Program Files/android-simulator/android-simulator.exe").absolutePath
        assertTrue(
          "call \"$exe\" \"--desktop\"" in DesktopEntries.windowsLauncher(entry(exe)),
          DesktopEntries.windowsLauncher(entry(exe)),
        )
        val script = File("/dist/bin/android-simulator").absolutePath
        assertTrue("call \"$script.bat\"" in DesktopEntries.windowsLauncher(entry(script)))
      }

      test("exec arguments are quoted as the desktop entry spec says") {
        assertEquals("plain/path", DesktopEntries.execArg("plain/path"))
        assertEquals("\"a b\"", DesktopEntries.execArg("a b"))
        assertEquals("\"\\\\\$HOME\"", DesktopEntries.execArg("\$HOME"))
        assertEquals("\"\\\\\\\\x\"", DesktopEntries.execArg("\\x"))
        assertEquals("100%%", DesktopEntries.execArg("100%"))
        assertFailsWith<IllegalArgumentException> { DesktopEntries.execArg("a\nb") }
      }

      test("the entry passes desktop-file-validate when it is installed") {
        val validate =
          System.getenv("PATH")
            .orEmpty()
            .split(File.pathSeparator)
            .map { File(it, "desktop-file-validate") }
            .firstOrNull { it.canExecute() } ?: return@test
        val record = install(installer(DesktopOs.LINUX, mapOf("JAVA_HOME" to "/opt/a jdk")))
        val builder = ProcessBuilder(validate.path, record.launcher).redirectErrorStream(true)
        // A test JVM's library path (a Nix toolchain's) is not the system tool's.
        builder.environment().remove("LD_LIBRARY_PATH")
        val process = builder.start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), output)
        assertEquals("", output.trim())
      }

      test("macos - an app bundle with its Info plist, icns and launcher script") {
        val installer =
          installer(DesktopOs.MAC, mapOf("ANDROID_HOME" to "/Users/me/Library/Android/sdk"))
        val record = install(installer)
        val bundle = File(home, "Applications/Launcher & Co.app")
        assertEquals(bundle.absolutePath, record.launcher)
        assertEquals(listOf(bundle.absolutePath), record.dirs)
        val plist = File(bundle, "Contents/Info.plist").readText()
        assertTrue(
          "<string>ee.schimke.androidsimulator.com.example.launcher</string>" in plist,
          plist,
        )
        assertTrue("<key>CFBundleName</key>\n  <string>Launcher &amp; Co</string>" in plist, plist)
        assertTrue(
          "<key>CFBundleShortVersionString</key>\n  <string>2.5.1</string>" in plist,
          plist,
        )
        assertTrue("<key>CFBundleVersion</key>\n  <string>42</string>" in plist, plist)
        assertTrue("<string>public.app-category.productivity</string>" in plist, plist)
        assertTrue(
          "<key>CFBundleExecutable</key>\n  <string>${DesktopEntries.MAC_EXECUTABLE}</string>" in
            plist,
        )
        val launcher = File(bundle, "Contents/MacOS/${DesktopEntries.MAC_EXECUTABLE}")
        assertTrue(launcher.canExecute())
        val script = launcher.readText()
        assertTrue("export ANDROID_HOME='/Users/me/Library/Android/sdk'" in script, script)
        assertTrue("-Xdock:name=Launcher & Co" in script, script)
        assertTrue(
          "exec '${command.absolutePath}' '--desktop' '${record.apk}' \"\$@\"" in script,
          script,
        )
        assertTrue(record.apk.startsWith(File(home, "Library/Application Support").absolutePath))

        // The icns: its magic, its length, and a PNG for each type.
        DataInputStream(File(bundle, "Contents/Resources/AppIcon.icns").inputStream()).use { icns ->
          val magic = ByteArray(4).also(icns::readFully)
          assertEquals("icns", String(magic))
          val length = icns.readInt()
          assertEquals(File(bundle, "Contents/Resources/AppIcon.icns").length(), length.toLong())
          val types = mutableListOf<String>()
          var read = 8
          while (read < length) {
            val type = ByteArray(4).also(icns::readFully)
            val size = icns.readInt()
            val png = ByteArray(size - 8).also(icns::readFully)
            assertEquals(0x89.toByte(), png[0])
            types += String(type)
            read += size
          }
          assertEquals(IconFiles.ICNS_TYPES.map { it.first }, types)
        }

        installer.uninstall(record.packageName, purge = false)
        assertFalse(bundle.exists())
      }

      test("macos - another app's bundle of the same name is left alone") {
        val other = File(home, "Applications/Launcher & Co.app/Contents").also { it.mkdirs() }
        File(other, "Info.plist").writeText("<string>com.someone.else</string>")
        assertFailsWith<IllegalStateException> { install(installer(DesktopOs.MAC)) }
        assertTrue(File(other, "Info.plist").exists())
      }

      test("windows - a start menu shortcut made by powershell, and an ico") {
        val appData = File(root, "AppData/Roaming")
        val installer =
          DesktopInstaller(
            os = DesktopOs.WINDOWS,
            home = home,
            env = mapOf("APPDATA" to appData.path, "ANDROID_HOME" to "C:\\sdk %x"),
            runTool = { cmd ->
              tools += cmd
              // What PowerShell's WScript.Shell would write.
              val path = Regex("CreateShortcut\\('([^']+)'\\)").find(cmd.last())!!.groupValues[1]
              File(path).writeText("lnk")
              0
            },
            log = {},
          )
        val record = install(installer, apk = "raster.apk")
        val lnk =
          File(appData, "Microsoft/Windows/Start Menu/Programs/Android Simulator/Raster App.lnk")
        assertEquals(lnk.absolutePath, record.launcher)
        val profile = installer.profileOf("com.example.raster").dir
        val launcher = File(profile, DesktopInstaller.WINDOWS_LAUNCHER)
        val script = tools.single().last()
        assertTrue("\$link.TargetPath = '${launcher.absolutePath}'" in script, script)
        // The wrapper sets the captured environment, which a shortcut cannot.
        val cmd = launcher.readText()
        assertTrue(cmd.startsWith("@echo off\r\nchcp 65001 >nul\r\n"), cmd)
        assertTrue("set \"ANDROID_HOME=C:\\sdk %%x\"\r\n" in cmd, cmd)
        assertTrue(
          "call \"${command.absolutePath}.bat\" \"--desktop\" \"${record.apk}\" %*\r\n" in cmd,
          cmd,
        )
        val ico = File(profile, DesktopInstaller.ICON_ICO)
        val bytes = ico.readBytes()
        assertEquals(listOf<Byte>(0, 0, 1, 0), bytes.take(4))
        assertEquals(IconFiles.ICO_SIZES.size, bytes[4].toInt())
        installer.uninstall("com.example.raster", purge = false)
        assertFalse(lnk.exists())
        assertFalse(ico.exists())
        assertFalse(launcher.exists())
      }

      test("windows - another package's shortcut of the same name is left alone") {
        val appData = File(root, "AppData/Roaming")
        val lnk =
          File(appData, "Microsoft/Windows/Start Menu/Programs/Android Simulator/Raster App.lnk")
        lnk.parentFile.mkdirs()
        lnk.writeText("someone else's")
        val installer =
          DesktopInstaller(
            os = DesktopOs.WINDOWS,
            home = home,
            env = mapOf("APPDATA" to appData.path),
            runTool = { 0 },
            log = {},
          )
        assertFailsWith<IllegalStateException> { install(installer, apk = "raster.apk") }
        assertEquals("someone else's", lnk.readText())
      }

      test("the install's launch options are kept for desktop run") {
        val installer = installer(DesktopOs.LINUX)
        install(installer, args = listOf("--links", "open"))
        assertEquals(
          listOf("--links", "open"),
          installer.record("com.example.launcher")?.launchArgs,
        )
      }

      test("a watch face's launcher opens it as a desk clock") {
        val installer = installer(DesktopOs.LINUX)
        val file = fixture("adaptive.apk")
        val record =
          installer.install(
            file,
            ApkLauncherInfo.read(file),
            DesktopInstaller.InstallOptions(command, verb = "open"),
          )
        assertEquals("open", record.verb)
        assertTrue(
          File(record.launcher).readText().contains("Exec=${command.absolutePath} open "),
          File(record.launcher).readText(),
        )
      }
    }
}

private class DesktopInstallerFixture {
  val root: File = Files.createTempDirectory("desktop-install").toFile()

  val home = File(root, "home with space").also { it.mkdirs() }

  val command = File(root, "dist/bin/android-simulator")

  fun fixture(name: String): File =
    File(root, name).also { out ->
      javaClass.getResourceAsStream("/launcher/$name")!!.use { input ->
        out.outputStream().use { input.copyTo(it) }
      }
    }

  val tools = mutableListOf<List<String>>()

  fun installer(os: DesktopOs, env: Map<String, String> = emptyMap()) =
    DesktopInstaller(
      os = os,
      home = home,
      env = env,
      runTool = {
        tools += it
        0
      },
      log = {},
    )

  fun install(
    installer: DesktopInstaller,
    apk: String = "adaptive.apk",
    args: List<String> = emptyList(),
  ): InstallRecord {
    val file = fixture(apk)
    return installer.install(
      file,
      ApkLauncherInfo.read(file),
      DesktopInstaller.InstallOptions(command, args),
    )
  }
}
