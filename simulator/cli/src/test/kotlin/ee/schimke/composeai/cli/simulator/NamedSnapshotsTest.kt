package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

val NamedSnapshotsTest by testSuite {
  test("root follows the environment") {
    val home = File("/home/u")
    assertEquals(
      File("/home/u/.local/state/android-simulator/snapshots"),
      NamedSnapshots.root(emptyMap(), home),
    )
    assertEquals(
      File("/s/android-simulator/snapshots"),
      NamedSnapshots.root(mapOf("XDG_STATE_HOME" to "/s"), home),
    )
    assertEquals(
      File("/snaps"),
      NamedSnapshots.root(
        mapOf("XDG_STATE_HOME" to "/s", "COMPOSE_PREVIEW_SIMULATOR_SNAPSHOTS" to "/snaps"),
        home,
      ),
    )
  }

  test("resolves a name under the package or a path") {
    val root = Files.createTempDirectory("snapshots").toFile()
    try {
      val saved = File(root, "com.example/onboarded").apply { mkdirs() }
      File(saved, "state.json").writeText("{\"battery\":{\"level\":9}}")
      File(root, "com.example/cart").mkdirs()

      assertEquals(saved, NamedSnapshots.resolve("onboarded", "com.example", root))
      assertEquals("{\"battery\":{\"level\":9}}", NamedSnapshots.state(saved))
      assertNull(NamedSnapshots.state(File(root, "com.example/cart")))
      assertEquals(saved.absoluteFile, NamedSnapshots.resolve(saved.path, null, root))

      val missing =
        assertFailsWith<IllegalArgumentException> {
          NamedSnapshots.resolve("nope", "com.example", root)
        }
      assertTrue(missing.message!!.contains("it has cart, onboarded"), missing.message)
      val none =
        assertFailsWith<IllegalArgumentException> {
          NamedSnapshots.resolve("nope", "com.other", root)
        }
      assertTrue(none.message!!.contains("it has none"), none.message)
      assertFailsWith<IllegalArgumentException> {
        NamedSnapshots.resolve("${root.path}/missing", null, root)
      }
    } finally {
      root.deleteRecursively()
    }
  }
}
