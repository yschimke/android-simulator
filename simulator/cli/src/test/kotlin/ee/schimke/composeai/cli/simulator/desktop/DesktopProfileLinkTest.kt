package ee.schimke.composeai.cli.simulator.desktop

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A desktop profile's saves never follow a link the sandboxed app planted out of the profile. */
class DesktopProfileLinkTest {

  private val root = Files.createTempDirectory("profile-links").toFile()
  /** A host directory the app cannot see, with a file it would like to reach. */
  private val outside = File(root, "outside").apply { mkdirs() }
  private val canary = File(outside, "secret.txt").apply { writeText("secret") }

  @AfterTest
  fun cleanUp() {
    root.deleteRecursively()
  }

  @Test
  fun `a profile save deletes nothing outside it through a planted link`() {
    val profile = DesktopProfile(File(root, "profile"))
    val first = profile.prepareSave()
    val escape = File(first, "data/files/escape")
    escape.parentFile.mkdirs()
    Files.createSymbolicLink(escape.toPath(), outside.toPath())
    profile.commit(first)
    // The next save moves the old snapshot aside and deletes it.
    val second = profile.prepareSave()
    File(second, "data").mkdirs()
    profile.commit(second)
    assertEquals("secret", canary.readText())
    assertTrue(outside.isDirectory)
  }
}
