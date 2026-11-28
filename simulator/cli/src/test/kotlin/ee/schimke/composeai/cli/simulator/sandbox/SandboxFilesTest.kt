package ee.schimke.composeai.cli.simulator.sandbox

import ee.schimke.composeai.cli.simulator.desktop.DesktopProfile
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

/**
 * The shell's handling of directories a sandboxed app can write: a link the app planted there is
 * never followed out of them, whether deleting, saving the profile, or copying a file out.
 */
class SandboxFilesTest {

  private val root = Files.createTempDirectory("sandbox-files").toFile()
  /** A host directory the app cannot see, with a file it would like to reach. */
  private val outside = File(root, "outside").apply { mkdirs() }
  private val canary = File(outside, "secret.txt").apply { writeText("secret") }

  @AfterTest
  fun cleanUp() {
    root.deleteRecursively()
  }

  private fun link(at: File, to: File): File {
    at.parentFile.mkdirs()
    Files.createSymbolicLink(at.toPath(), to.toPath())
    return at
  }

  @Test
  fun `deleting a tree deletes a planted link, not what it points to`() {
    val shared = File(root, "shared").apply { mkdirs() }
    File(shared, "tmp/data").mkdirs()
    link(File(shared, "tmp/data/escape"), outside)
    link(File(shared, "file-link"), canary)
    SandboxFiles.deleteTree(shared)
    assertFalse(shared.exists())
    assertEquals("secret", canary.readText())
  }

  @Test
  fun `a profile save deletes nothing outside it through a planted link`() {
    val profile = DesktopProfile(File(root, "profile"))
    val first = profile.prepareSave()
    link(File(first, "data/files/escape"), outside)
    profile.commit(first)
    // The next save moves the old snapshot aside and deletes it.
    val second = profile.prepareSave()
    File(second, "data").mkdirs()
    profile.commit(second)
    assertEquals("secret", canary.readText())
    assertTrue(outside.isDirectory)
  }

  @Test
  fun `copying out through the app's sandbox cannot follow a link out of it`() {
    assumeTrue("needs bubblewrap", Bubblewrap.probe() == null)
    val shared = File(root, "shared").apply { mkdirs() }
    val saved = File(shared, "saved.txt").apply { writeText("the app's document") }
    val target = File(root, "host/saved.txt")
    SandboxFiles.copyOut(Bubblewrap(), setOf(shared), saved, target)
    assertEquals("the app's document", target.readText())

    val planted = link(File(shared, "planted.txt"), canary)
    val stolen = File(root, "host/stolen.txt")
    assertFailsWith<java.io.IOException> {
      SandboxFiles.copyOut(Bubblewrap(), setOf(shared), planted, stolen)
    }
    assertFalse(stolen.exists())
  }
}
