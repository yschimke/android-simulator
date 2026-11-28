package ee.schimke.composeai.cli.simulator.sandbox

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SandboxTest {

  private val dir = Files.createTempDirectory("sandbox").toFile().apply { deleteOnExit() }

  @Test
  fun `a command names its paths in arguments, class paths and -D values`() {
    val jar = File(dir, "a.jar").apply { writeText("") }
    val other = File(dir, "b.jar").apply { writeText("") }
    val cache = File(dir, "cache").apply { mkdirs() }
    val paths =
      SandboxPolicy.pathsIn(
        listOf(
          "-cp",
          "${jar.path}${File.pathSeparator}${other.path}${File.pathSeparator}/nowhere/c.jar",
          "-Dsome.dir=${cache.path}",
          "-Dnot.a.path=hello",
          "-javaagent:${jar.path}",
          "Main",
          "relative.apk",
        ),
      )
    assertEquals(setOf(jar, other, cache), paths)
  }

  @Test
  fun `bubblewrap mounts the system read-only, the policy at its own paths, and no network`() {
    val read = File(dir, "app.apk").apply { writeText("") }
    val write = File(dir, "work").apply { mkdirs() }
    val command =
      Bubblewrap("bwrap").wrap(listOf("java", "Main"), SandboxPolicy(setOf(read), setOf(write)))
    assertEquals("bwrap", command.first())
    assertEquals(listOf("--", "java", "Main"), command.takeLast(3))
    assertTrue("--unshare-all" in command)
    assertFalse("--share-net" in command)
    assertTrue(command.windowed(3).contains(listOf("--ro-bind-try", "/usr", "/usr")))
    assertTrue(command.windowed(3).contains(listOf("--ro-bind-try", read.path, read.path)))
    assertTrue(command.windowed(3).contains(listOf("--bind", write.path, write.path)))
    // The private /tmp comes before any bind beneath it.
    assertTrue(command.indexOf("--tmpfs") < command.indexOf(write.path))
    // Nothing of the home directory but what the policy names.
    val home = System.getProperty("user.home")
    assertFalse(command.any { it == home })
  }

  @Test
  fun `a path inside a writable directory stays writable`() {
    val work = File(dir, "shared").apply { mkdirs() }
    val tmp = File(work, "tmp").apply { mkdirs() }
    val command =
      Bubblewrap()
        .wrap(
          listOf("java", "-Djava.io.tmpdir=${tmp.path}"),
          SandboxPolicy(write = setOf(work))
            .withPathsOf(listOf("java", "-Djava.io.tmpdir=${tmp.path}")),
        )
    assertFalse(command.windowed(2).contains(listOf("--ro-bind-try", tmp.path)))
    assertTrue(command.windowed(2).contains(listOf("--bind", work.path)))
  }

  @Test
  fun `the host's network only when asked`() {
    val command =
      Bubblewrap().wrap(listOf("true"), SandboxPolicy(network = SandboxPolicy.Network.HOST))
    assertTrue("--share-net" in command)
  }

  @Test
  fun `auto falls back with a reason, bwrap fails, and none is none`() {
    val broken: () -> String? = { "bubblewrap (bwrap) is not installed" }
    val auto = Sandbox.choose("auto", "Linux", broken)
    assertIs<Sandbox.None>(auto.sandbox)
    assertTrue(auto.warning!!.contains("not installed"))
    assertIs<Bubblewrap>(Sandbox.choose("auto", "Linux") { null }.sandbox)
    assertNull(Sandbox.choose("auto", "Linux") { null }.warning)
    assertFailsWith<IllegalStateException> { Sandbox.choose("bwrap", "Linux", broken) }
    val mac = Sandbox.choose("auto", "Mac OS X") { error("not probed off Linux") }
    assertIs<Sandbox.None>(mac.sandbox)
    assertTrue(mac.warning!!.contains("Mac OS X"))
    assertIs<Sandbox.None>(Sandbox.choose("none", "Linux") { error("not probed") }.sandbox)
    assertFailsWith<IllegalArgumentException> { Sandbox.choose("podman") }
  }
}
