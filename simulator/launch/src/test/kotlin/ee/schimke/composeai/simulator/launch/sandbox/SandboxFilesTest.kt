package ee.schimke.composeai.simulator.launch.sandbox

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * The shell's handling of directories a sandboxed app can write: a link the app planted there is
 * never followed out of them, whether deleting or copying a file out (saving a desktop profile:
 * `DesktopProfileLinkTest` in `:simulator-cli`).
 */
val SandboxFilesTest by testSuite {
  testFixture { SandboxFilesFixture() } closeWith
    {
      cleanUp()
    } asContextForEach
    {
      test("deleting a tree deletes a planted link, not what it points to") {
        val shared = File(root, "shared").apply { mkdirs() }
        File(shared, "tmp/data").mkdirs()
        link(File(shared, "tmp/data/escape"), outside)
        link(File(shared, "file-link"), canary)
        SandboxFiles.deleteTree(shared)
        assertFalse(shared.exists())
        assertEquals("secret", canary.readText())
      }

      test("copying out through the app's sandbox cannot follow a link out of it") {
        assumeTrue(Bubblewrap.probe() == null, "needs bubblewrap")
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

      test("deleting a tree goes through directories the app made unreadable") {
        val shared = File(root, "shared").apply { mkdirs() }
        val locked = File(shared, "home/locked").apply { mkdirs() }
        File(locked, "inner").mkdirs()
        File(locked, "inner/blob").writeText("x".repeat(1024))
        link(File(locked, "escape"), outside)
        // chmod 000 on both: left on disk for good before (audit F-07).
        File(locked, "inner").setReadable(false, false)
        File(locked, "inner").setExecutable(false, false)
        Files.setPosixFilePermissions(locked.toPath(), emptySet())
        SandboxFiles.deleteTree(shared)
        assertFalse(shared.exists())
        assertEquals("secret", canary.readText())
      }

      test("deleting a tree that is itself a link deletes the link") {
        val linked = link(File(root, "shared"), outside)
        SandboxFiles.deleteTree(linked)
        assertFalse(
          linked.toPath().let { Files.exists(it, java.nio.file.LinkOption.NOFOLLOW_LINKS) },
        )
        assertEquals("secret", canary.readText())
      }
    }
}

private class SandboxFilesFixture {
  val root = Files.createTempDirectory("sandbox-files").toFile()

  /** A host directory the app cannot see, with a file it would like to reach. */
  val outside = File(root, "outside").apply { mkdirs() }

  val canary = File(outside, "secret.txt").apply { writeText("secret") }

  fun cleanUp() {
    root.deleteRecursively()
  }

  fun link(at: File, to: File): File {
    at.parentFile.mkdirs()
    Files.createSymbolicLink(at.toPath(), to.toPath())
    return at
  }
}
