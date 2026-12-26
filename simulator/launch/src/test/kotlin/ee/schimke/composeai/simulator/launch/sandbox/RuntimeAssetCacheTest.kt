package ee.schimke.composeai.simulator.launch.sandbox

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

val RuntimeAssetCacheTest by testSuite {
  testFixture { RuntimeAssetCacheFixture() } closeWith
    {
      cleanUp()
    } asContextForEach
    {
      test("warms once per stamp, keeping the assets and dropping the rest") {
        val cache = RuntimeAssetCache(root)
        var warmUps = 0
        val warmUp = { tmp: File ->
          warmUps++
          File(tmp, "${RuntimeAssetCache.ASSETS_DIR}/fonts-abc").mkdirs()
          File(tmp, "${RuntimeAssetCache.ASSETS_DIR}/fonts-abc/.complete").writeText("")
          // Robolectric's other temporary files from the run.
          File(tmp, "robolectric123/android-all.so").apply { parentFile.mkdirs() }.writeText("")
          true
        }
        val assets = cache.warm("sdk=36;a", warmUp)
        assertEquals(cache.assets, assets)
        assertTrue(File(assets, "fonts-abc/.complete").isFile)
        assertFalse(File(root, "tmp/robolectric123").exists())
        // The same stamp is warm already; another one warms again.
        cache.warm("sdk=36;a", warmUp)
        assertEquals(1, warmUps)
        cache.warm("sdk=35;a", warmUp)
        assertEquals(2, warmUps)
      }

      test("a warm-up that fails leaves it cold, for the next launch to try") {
        val cache = RuntimeAssetCache(root)
        assertNull(cache.warm("sdk=36") { false })
        assertNull(cache.warm("sdk=36") { error("the runtime did not start") })
        assertEquals(cache.assets, cache.warm("sdk=36") { true })
      }

      test(
        "the warm assets are bound read-only where the sandboxed runtime looks, after its own binds",
      ) {
        val work = File(root, "work").apply { mkdirs() }
        val inside = File(work, "tmp/${RuntimeAssetCache.ASSETS_DIR}")
        val source = File(root, "cache").apply { mkdirs() }
        val command =
          Bubblewrap()
            .wrap(
              listOf("true"),
              SandboxPolicy(write = setOf(work), readAt = mapOf(inside to source)),
            )
        val bind = command.windowed(3).indexOf(listOf("--ro-bind-try", source.path, inside.path))
        assertTrue(bind > 0, "$command")
        assertTrue(bind > command.indexOf(work.path), "after the writable directory it sits in")
      }
    }
}

private class RuntimeAssetCacheFixture {
  val root = Files.createTempDirectory("runtime-assets").toFile()

  fun cleanUp() {
    root.deleteRecursively()
  }
}
