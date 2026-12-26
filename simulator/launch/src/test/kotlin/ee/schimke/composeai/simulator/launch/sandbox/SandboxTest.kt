package ee.schimke.composeai.simulator.launch.sandbox

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

val SandboxTest by testSuite {
  testFixture { SandboxFixture() } asContextForEach
    {
      test("a command names its paths in arguments, class paths and -D values") {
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

      test("a path with spaces is one path, and option variables are split") {
        val spaced =
          File(dir, "My Apps").apply { mkdirs() }.resolve("app.apk").apply { writeText("") }
        val store = File(dir, "trust store.p12").apply { writeText("") }
        assertEquals(setOf(spaced), SandboxPolicy.pathsIn(listOf("java", spaced.path)))
        val policy =
          SandboxPolicy()
            .withPathsOf(
              listOf("java"),
              mapOf("JAVA_TOOL_OPTIONS" to "-Xmx1g -Djavax.net.ssl.trustStore=${dir.path}/trust"),
            )
        // A path with a space in an option variable cannot be told apart; one without can.
        assertTrue(store !in policy.read)
        val plain = File(dir, "store.p12").apply { writeText("") }
        assertTrue(
          plain in
            SandboxPolicy()
              .withPathsOf(listOf("java"), mapOf("JAVA_TOOL_OPTIONS" to "-Xmx1g -Dx=${plain.path}"))
              .read,
        )
      }

      test("bubblewrap mounts the system read-only, the policy at its own paths, and no network") {
        val read = File(dir, "app.apk").apply { writeText("") }
        val write = File(dir, "work").apply { mkdirs() }
        val command =
          Bubblewrap("bwrap").wrap(listOf("java", "Main"), SandboxPolicy(setOf(read), setOf(write)))
        assertEquals("bwrap", command.first())
        assertEquals(listOf("--", "java", "Main"), command.takeLast(3))
        assertTrue("--unshare-all" in command)
        // A user namespace always (not --unshare-user-try), no nested one, and no capabilities.
        assertTrue(command.containsAll(Bubblewrap.HARDENING))
        assertTrue(command.windowed(2).contains(listOf("--cap-drop", "ALL")))
        assertTrue(
          command
            .windowed(4)
            .contains(listOf("--size", Bubblewrap.TMP_BYTES.toString(), "--tmpfs", "/tmp")),
        )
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

      test("a path inside a writable directory stays writable") {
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

      test("the host's network only when asked") {
        val command =
          Bubblewrap().wrap(listOf("true"), SandboxPolicy(network = SandboxPolicy.Network.HOST))
        assertTrue("--share-net" in command)
      }

      test("auto falls back with a reason, bwrap fails, and none is none") {
        val broken: () -> String? = { "bubblewrap (bwrap) is not installed" }
        val auto = Sandbox.choose("auto", "Linux", broken)
        assertIs<Sandbox.None>(auto.sandbox)
        assertTrue(auto.warning!!.contains("not installed"))
        assertIs<Bubblewrap>(Sandbox.choose("auto", "Linux", probe = { null }).sandbox)
        assertNull(Sandbox.choose("auto", "Linux", probe = { null }).warning)
        assertFailsWith<IllegalStateException> { Sandbox.choose("bwrap", "Linux", broken) }
        val mac = Sandbox.choose("auto", "Mac OS X", probe = { error("not probed off Linux") })
        assertIs<Sandbox.None>(mac.sandbox)
        assertTrue(mac.warning!!.contains("--sandbox seatbelt"))
        assertIs<Sandbox.None>(
          Sandbox.choose("none", "Linux", probe = { error("not probed") }).sandbox,
        )
        assertFailsWith<IllegalArgumentException> { Sandbox.choose("podman") }
      }

      test("the launching shell's secrets stay out, what the simulator needs goes in") {
        val command =
          Bubblewrap()
            .wrap(
              listOf("java"),
              SandboxPolicy(
                environment =
                  mapOf(
                    "PATH" to "/usr/bin",
                    "JAVA_TOOL_OPTIONS" to "-Xmx1g",
                    "COMPOSE_PREVIEW_FFMPEG" to "/usr/bin/ffmpeg",
                    "LC_ALL" to "C.UTF-8",
                    "GITHUB_TOKEN" to "ghp_secret",
                    "AWS_SECRET_ACCESS_KEY" to "secret",
                  ),
              ),
            )
        assertTrue("--clearenv" in command)
        val set = command.windowed(3).filter { it[0] == "--setenv" }.associate { it[1] to it[2] }
        assertEquals(
          mapOf(
            "COMPOSE_PREVIEW_FFMPEG" to "/usr/bin/ffmpeg",
            "JAVA_TOOL_OPTIONS" to "-Xmx1g",
            "LC_ALL" to "C.UTF-8",
            "PATH" to "/usr/bin",
          ),
          set,
        )
        assertFalse(command.any { "secret" in it })
      }

      test("inside bubblewrap the secret is not in the environment") {
        org.junit.jupiter.api.Assumptions.assumeTrue(Bubblewrap.probe() == null, "needs bubblewrap")
        val command =
          Bubblewrap()
            .wrap(
              listOf("env"),
              SandboxPolicy(
                environment = System.getenv() + ("SANDBOX_TEST_SECRET" to "do-not-leak"),
              ),
            )
        val process =
          ProcessBuilder(command)
            .apply { environment()["SANDBOX_TEST_SECRET"] = "do-not-leak" }
            .start()
        val env = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor())
        assertFalse("do-not-leak" in env, env)
        assertTrue(env.lines().any { it.startsWith("PATH=") }, env)
      }
    }
}

private class SandboxFixture {
  val dir = Files.createTempDirectory("sandbox").toFile().apply { deleteOnExit() }
}
