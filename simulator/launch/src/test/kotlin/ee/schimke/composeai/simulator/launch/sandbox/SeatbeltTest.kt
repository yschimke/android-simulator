package ee.schimke.composeai.simulator.launch.sandbox

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * [Seatbelt]'s profile and command line, as text: nothing here runs `sandbox-exec`, which this
 * check's Linux host does not have.
 */
val SeatbeltTest by testSuite {
  testFixture { SeatbeltFixture() } closeWith
    {
      cleanUp()
    } asContextForEach
    {
      test("a hub's socket may be connected to, and its directory stays unwritable") {
        val hubs = File(dir, "s-1").also(File::mkdirs)
        val socket = File(hubs, "dl.sock").apply { writeText("") }
        val profile = Seatbelt.profile(policy.copy(sockets = setOf(socket)))
        assertTrue(
          "(remote unix-socket (literal ${Seatbelt.string(socket.canonicalPath)}))" in profile,
        )
        val writes = profile.substringAfter("(allow file-read* file-write*").substringBefore(")\n(")
        assertTrue(hubs.name !in writes, writes)
        // bubblewrap binds it in read-only, where connecting needs no more.
        val argv = Bubblewrap().wrap(listOf("true"), policy.copy(sockets = setOf(socket)))
        val at = argv.indexOf(socket.absolutePath)
        assertEquals("--ro-bind-try", argv[at - 1], argv.toString())
      }

      test("the profile denies by default and allows only the policy's paths and ports") {
        val profile = Seatbelt.profile(policy)
        assertTrue(profile.startsWith("(version 1)\n(deny default)\n"), profile)
        // Writable: the work directory, not the jar or the cache.
        val writes = profile.substringAfter("(allow file-read* file-write*").substringBefore(")\n(")
        assertTrue("(subpath ${Seatbelt.string(work.canonicalPath)})" in writes, writes)
        assertTrue(jar.path !in writes && cache.path !in writes, writes)
        // Readable, quoted: a path with quotes in it stays one string.
        assertTrue(Seatbelt.string(jar.canonicalPath) in profile)
        assertTrue("\\\"apps\\\"" in profile)
        assertTrue("(subpath ${Seatbelt.string(cache.canonicalPath)})" in profile)
        // The relay's port and the proxy socket, and no other network.
        assertTrue("(remote ip \"localhost:40123\")" in profile)
        assertTrue("(local ip \"localhost:40123\")" in profile)
        assertTrue(
          "(remote unix-socket (subpath ${Seatbelt.string(work.canonicalPath)}))" in profile,
        )
        assertTrue("(allow network*)" !in profile)
        assertTrue("(remote ip \"*:*\")" !in profile)
        // The home directory's ancestors are stat-able, not listable.
        assertTrue("(literal \"/\")" in profile)
        assertTrue("pasteboard" !in profile && "launchservices" !in profile)
      }

      test("the host network is the host's") {
        val profile = Seatbelt.profile(policy.copy(network = SandboxPolicy.Network.HOST))
        assertTrue("(allow network*)" in profile)
      }

      test(
        "the command starts with only the kept environment, links the cache, and keeps its arguments",
      ) {
        val command = listOf("/usr/bin/java", "-cp", jar.path, "Main", "it's \$HOME")
        val wrapped = Seatbelt("/sb").wrap(command, policy)
        assertEquals(listOf("/sb", "-p"), wrapped.take(2))
        val env = wrapped.drop(3).takeWhile { it != "/bin/sh" }
        assertEquals("/usr/bin/env", env[0])
        assertEquals("-i", env[1])
        assertTrue("PATH=/usr/bin" in env && "LANG=en_US.UTF-8" in env, "$env")
        assertTrue(env.none { it.startsWith("GITHUB_TOKEN") }, "$env")
        assertTrue("HOME=${File(work, "home").absolutePath}" in env)
        val shell = wrapped.dropWhile { it != "/bin/sh" }
        assertEquals(listOf("/bin/sh", "-c"), shell.take(2))
        val script = shell[2]
        assertTrue(
          "ln -s '${cache.absolutePath}' '${File(work, "tmp/assets").absolutePath}'" in script,
        )
        assertTrue(
          script.endsWith("cd '${File(work, "home").absolutePath}' && exec \"\$@\""),
          script,
        )
        // The command after the script's $0, untouched by the shell.
        assertEquals(listOf("sh") + command, shell.drop(3))
      }

      test("seatbelt is opt-in on macOS, and only there") {
        assertTrue(
          Sandbox.choose("seatbelt", "Mac OS X", seatbeltProbe = { null }).sandbox is Seatbelt,
        )
        val auto = Sandbox.choose("auto", "Mac OS X", seatbeltProbe = { null })
        assertTrue(auto.sandbox === Sandbox.None)
        assertTrue(auto.warning!!.contains("--sandbox seatbelt"), auto.warning)
        assertFailsWith<IllegalStateException> { Sandbox.choose("seatbelt", "Linux") }
        assertFailsWith<IllegalStateException> {
          Sandbox.choose("seatbelt", "Mac OS X", seatbeltProbe = { "sandbox-exec is not there" })
        }
        assertFailsWith<IllegalStateException> { Sandbox.choose("bwrap", "Mac OS X") }
        assertTrue(Seatbelt().sharesHostLoopback && !Bubblewrap().sharesHostLoopback)
      }

      test("a shell word survives a quote") {
        assertEquals("'it'\\''s'", Seatbelt.quote("it's"))
      }
    }
}

private class SeatbeltFixture {
  val dir = Files.createTempDirectory("seatbelt").toFile()

  fun cleanUp() = dir.deleteRecursively().let {}

  val work = File(dir, "work").also(File::mkdirs)

  val jar =
    File(dir, "my \"apps\"/sim.jar").also {
      it.parentFile.mkdirs()
      it.writeText("")
    }

  val cache = File(dir, "cache").also(File::mkdirs)

  val policy =
    SandboxPolicy(
      read = setOf(jar),
      write = setOf(work),
      home = File(work, "home"),
      environment =
        mapOf("PATH" to "/usr/bin", "GITHUB_TOKEN" to "secret", "LANG" to "en_US.UTF-8"),
      readAt = mapOf(File(work, "tmp/assets") to cache),
      loopbackPorts = setOf(40123),
    )
}
