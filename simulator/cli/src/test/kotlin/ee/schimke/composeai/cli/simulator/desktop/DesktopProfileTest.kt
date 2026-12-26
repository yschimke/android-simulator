package ee.schimke.composeai.cli.simulator.desktop

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val DesktopProfileTest by testSuite {
  test("the platform's data directory") {
    assertEquals(
      File("/x/android-simulator/apps/com.example"),
      DesktopProfile.defaultFor("com.example", mapOf("XDG_DATA_HOME" to "/x"), "Linux", "/h").dir,
    )
    assertEquals(
      File("/h/.local/share/android-simulator/apps/com.example"),
      DesktopProfile.defaultFor("com.example", emptyMap(), "Linux", "/h").dir,
    )
    assertEquals(
      File("/h/Library/Application Support/android-simulator/apps/com.example"),
      DesktopProfile.defaultFor("com.example", emptyMap(), "Mac OS X", "/h").dir,
    )
    assertEquals(
      File("C:/AppData/android-simulator/apps/com.example"),
      DesktopProfile.defaultFor("com.example", mapOf("APPDATA" to "C:/AppData"), "Windows 11", "/h")
        .dir,
    )
  }

  test("a save replaces the snapshot whole, and a failed one leaves it") {
    val profile = DesktopProfile(Files.createTempDirectory("profile").toFile())
    assertFalse(profile.hasSnapshot())
    val first = profile.prepareSave()
    File(first, "data/shared_prefs").mkdirs()
    File(first, "data/shared_prefs/a.xml").writeText("one")
    profile.commit(first)
    assertTrue(profile.hasSnapshot())
    assertEquals("one", File(profile.snapshot, "data/shared_prefs/a.xml").readText())

    val failed = profile.prepareSave()
    File(failed, "data").mkdirs()
    profile.abandon(failed)
    assertEquals("one", File(profile.snapshot, "data/shared_prefs/a.xml").readText())

    val second = profile.prepareSave()
    File(second, "data/files").mkdirs()
    File(second, "data/files/b").writeText("two")
    profile.commit(second)
    assertFalse(File(profile.snapshot, "data/shared_prefs/a.xml").exists(), "nothing of the old")
    assertEquals("two", File(profile.snapshot, "data/files/b").readText())
    assertEquals(listOf("data"), profile.dir.list()!!.toList())
    profile.dir.deleteRecursively()
  }

  test("a save cut off between its moves keeps the previous snapshot") {
    val profile = DesktopProfile(Files.createTempDirectory("profile").toFile())
    // As commit leaves it when the process stops after moving data aside: data.old, data.new.
    File(profile.dir, "data.old/data").mkdirs()
    File(profile.dir, "data.old/data/kept").writeText("previous")
    File(profile.dir, "data.new/data").mkdirs()
    assertTrue(profile.hasSnapshot())
    assertEquals("previous", File(profile.snapshot, "data/kept").readText())
    // And the next save starts from it rather than deleting it.
    val next = profile.prepareSave()
    File(next, "data").mkdirs()
    profile.commit(next)
    assertFalse(File(profile.dir, "data.old").exists())
    profile.dir.deleteRecursively()
  }
}
