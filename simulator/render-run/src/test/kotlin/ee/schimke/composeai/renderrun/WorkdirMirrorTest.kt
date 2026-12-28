package ee.schimke.composeai.renderrun

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val WorkdirMirrorTest by testSuite {
  testFixture { WorkdirMirrorFixture() } closeWith
    {
      cleanup()
    } asContextForEach
    {
      test("changes reports writes and deletions once") {
        val mirror = WorkdirMirror(root).also { it.baseline() }
        File(root, "a/b.txt").apply { parentFile.mkdirs() }.writeText("1")
        assertEquals(listOf("a/b.txt"), mirror.changes().map { it.rel })
        assertEquals(emptyList(), mirror.changes())
        File(root, "a/b.txt").delete()
        val deleted = mirror.changes().single()
        assertTrue(deleted is WorkdirMirror.Change.Delete && deleted.rel == "a/b.txt")
      }

      test("an applied file is not reported back") {
        val mirror = WorkdirMirror(root).also { it.baseline() }
        assertTrue(mirror.apply("renders/x.png", incoming(mirror, "png")))
        assertEquals("png", File(root, "renders/x.png").readText())
        assertEquals(emptyList(), mirror.changes())
      }

      test("paths outside the root, protected inputs and symbolic links are refused") {
        val outside = File(temp, "outside").apply { mkdirs() }
        Files.createSymbolicLink(File(root, "link").toPath(), outside.toPath())
        val mirror =
          WorkdirMirror(root, protectedPaths = setOf("previews.json")).also { it.baseline() }
        for (rel in
          listOf("../escape", "/etc/passwd", "a/../../x", "link/x", "previews.json", "")) {
          assertFalse(mirror.apply(rel, incoming(mirror, "x")), rel)
        }
        assertFalse(File(outside, "x").exists())
        assertFalse(File(temp, "escape").exists())
      }

      test("a symbolic link in the directory is never read through") {
        val secret = File(temp, "secret.txt").apply { writeText("s") }
        val mirror = WorkdirMirror(root).also { it.baseline() }
        Files.createSymbolicLink(File(root, "leak").toPath(), secret.toPath())
        assertEquals(emptyList(), mirror.changes())
      }

      test("a symbolic link part way down the path is refused, not followed") {
        val outside = File(temp, "outside").apply { mkdirs() }
        Files.createSymbolicLink(File(root, "requests").toPath(), outside.toPath())
        val mirror = WorkdirMirror(root).also { it.baseline() }
        assertFalse(mirror.apply("requests/new/input.json", incoming(mirror, "{}")))
        assertFalse(File(outside, "new").exists())
      }

      test("a pinned input survives eviction until it is unpinned") {
        val store = ContentStore(File(temp, "cas"), maxBytes = 8, maxEntryBytes = 1 shl 20)
        fun put(text: String): String {
          val bytes = text.toByteArray()
          val sha =
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
              "%02x".format(it)
            }
          store.pin(sha)
          store.Upload(sha).apply { write(bytes) }.finish()
          return sha
        }
        val first = put("first-input")
        val second = put("second-input")
        assertTrue(store.has(first) && store.has(second), "pinned inputs were evicted")
        store.unpin(first)
        store.unpin(second)
        store.evict()
        assertFalse(store.has(first) && store.has(second))
      }

      test("the content store keeps bytes only under their own hash") {
        val store = ContentStore(File(temp, "cas"), maxBytes = 1 shl 20, maxEntryBytes = 1 shl 20)
        val good = "hello".toByteArray()
        val goodSha = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"
        store.Upload(goodSha).apply { write(good) }.finish()
        assertTrue(store.has(goodSha))
        val other = "0".repeat(64)
        assertFailsWith<IllegalArgumentException> {
          store.Upload(other).apply { write(good) }.finish()
        }
        assertFalse(store.has(other))
      }
    }
}

private class WorkdirMirrorFixture {
  val temp = Files.createTempDirectory("mirror-test").toFile()

  val root = File(temp, "work").apply { mkdirs() }

  fun cleanup() = temp.deleteRecursively().let {}

  fun incoming(mirror: WorkdirMirror, text: String) =
    mirror.incomingFile().apply { writeText(text) }
}
