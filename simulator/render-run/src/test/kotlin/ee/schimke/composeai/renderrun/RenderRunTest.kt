package ee.schimke.composeai.renderrun

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.launch.sandbox.Bubblewrap
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * `render-run exec` against `render-run serve` on this machine, through the real bubblewrap jail:
 * what the guest's JVM can and cannot reach, and that the work directory stays in step both ways in
 * the order the protocol promises. Skipped where bubblewrap cannot run.
 */
val RenderRunTest by testSuite {
  testFixture { RenderRunFixture() } closeWith
    {
      cleanup()
    } asContextForEach
    {
      test("a file the guest writes is on the host before the line that names it") {
        bwrapWorks()
        server
        val work = workdir()
        val child = Child(work)
        val answer = child.ask("write a.png")
        val path = answer.removePrefix("wrote ")
        assertEquals(File(work, "renders/a.png").path, path, answer)
        // Read the moment the line arrives: no waiting, no polling.
        assertEquals("frame a.png", File(path).readText())
        assertEquals(0, child.finish(0))
      }

      test("a file the host writes reaches the guest before the stdin that names it") {
        bwrapWorks()
        server
        val work = workdir()
        val child = Child(work)
        assertEquals("cwd ${work.path}", child.ask("cwd"))
        File(work, "request.json").writeText("""{"preview":"x"}""")
        assertEquals(
          """read {"preview":"x"}""",
          child.ask("read ${File(work, "request.json").path}"),
        )
        assertEquals(0, child.finish(0))
      }

      test("the starting work directory and named inputs are there, nothing else of the host is") {
        bwrapWorks()
        server
        val work = workdir()
        File(work, "previews.json").writeText("[]")
        val elsewhere = File(temp, "host-secret.txt").apply { writeText("do not ship") }
        val child = Child(work)
        assertEquals("read []", child.ask("read ${File(work, "previews.json").path}"))
        assertTrue(child.ask("read ${elsewhere.path}").startsWith("unreadable"))
        assertTrue(child.ask("read /etc/shadow").startsWith("unreadable"))
        // Its own PID namespace: the process that started it (which holds the guest's environment)
        // is not there to read.
        val server = ProcessHandle.current().pid()
        assertTrue(child.ask("read /proc/$server/environ").startsWith("unreadable"))
        assertEquals(0, child.finish(0))
      }

      test("inputs are read-only and the starting files cannot be overwritten on the host") {
        bwrapWorks()
        server
        val work = workdir()
        File(work, "previews.json").writeText("[]")
        val child = Child(work)
        val classFile = File(classesDir(), "ee/schimke/composeai/renderrun/EchoChild.class")
        assertTrue(child.ask("tamper ${classFile.path}").startsWith("untouched"))
        // The guest may change its own copy of a starting file, but the host's stays as it was.
        child.ask("tamper ${File(work, "previews.json").path}")
        child.ask("write flush.png")
        assertEquals("[]", File(work, "previews.json").readText())
        assertEquals(0, child.finish(0))
      }

      test("the guest has no network") {
        bwrapWorks()
        server
        val child = Child(workdir())
        assertTrue(child.ask("net 1.1.1.1").startsWith("offline"))
        assertTrue(child.ask("net 127.0.0.1").startsWith("offline"))
        assertEquals(0, child.finish(0))
      }

      test("the exit code comes back") {
        bwrapWorks()
        server
        assertEquals(7, Child(workdir()).finish(7))
      }

      test("a command that is not java is refused") {
        bwrapWorks()
        server
        val stderr = ByteArrayOutputStream()
        val work = workdir()
        val code =
          RenderExec(
              socket = socket,
              workdir = work,
              command = listOf("/bin/sh", "-c", "id"),
              cwd = work,
              stdin = "".byteInputStream(),
              stdout = ByteArrayOutputStream(),
              stderr = PrintStream(stderr, true),
            )
            .run()
        assertEquals(RenderExec.FAILED, code)
        assertTrue("runs java" in stderr.toString(), stderr.toString())
      }

      test("a symbolic link the guest plants cannot carry the host's files out of its directory") {
        bwrapWorks()
        server
        val work = workdir()
        // Where the guest server keeps every session's inputs: outside any jail, but writable by
        // the
        // server itself, which is what a sync applied outside the jail would follow a link into.
        val target = File(temp, "state")
        val child = Child(work)
        assertEquals("linked", child.ask("symlink ${work.path}/requests ${target.path}"))
        File(work, "requests/escaped").mkdirs()
        File(work, "requests/escaped/input.json").writeText("{}")
        // The sync runs before this line reaches the child. Inside the jail the link leads nowhere,
        // so
        // the sync fails, and a sync that did not apply ends the session rather than go on.
        runCatching { child.ask("cwd") }
        assertEquals(RenderExec.FAILED, child.exit.get(60, TimeUnit.SECONDS))
        assertFalse(File(target, "escaped").exists(), "the sync followed the guest's link out")
      }

      test("a FIFO the guest leaves where the host writes does not stall the session") {
        bwrapWorks()
        server
        val work = workdir()
        val child = Child(work)
        assertEquals("fifo 0", child.ask("fifo ${work.path}/request.json"))
        File(work, "request.json").writeText("{}")
        val started = System.nanoTime()
        assertEquals("cwd ${work.path}", child.ask("cwd"))
        val seconds = (System.nanoTime() - started) / 1_000_000_000
        assertTrue(seconds < 30, "the session stalled for ${seconds}s behind the FIFO")
        assertEquals(0, child.finish(0))
      }

      test("a file the host replaces with a directory of the same name syncs") {
        bwrapWorks()
        server
        val work = workdir()
        val child = Child(work)
        assertEquals("wrote ${work.path}/renders/a.png", child.ask("write a.png"))
        File(work, "renders/a.png").delete()
        File(work, "renders/a.png").mkdirs()
        File(work, "renders/a.png/inner.json").writeText("{}")
        assertEquals("read {}", child.ask("read ${work.path}/renders/a.png/inner.json"))
        assertEquals(0, child.finish(0))
      }

      test("a directory the host replaces with a file of the same name syncs") {
        bwrapWorks()
        server
        val work = workdir()
        File(work, "cache/entry/data.bin").apply { parentFile.mkdirs() }.writeText("old")
        val child = Child(work)
        assertEquals("read old", child.ask("read ${work.path}/cache/entry/data.bin"))
        File(work, "cache/entry").deleteRecursively()
        File(work, "cache/entry").writeText("new")
        assertEquals("read new", child.ask("read ${work.path}/cache/entry"))
        assertEquals(0, child.finish(0))
      }

      test("inputs are queried in batches and every batch's missing files are sent") {
        bwrapWorks()
        server
        val work = workdir()
        // 40 distinct contents in batches of 7: six queries, the last one short.
        for (i in 0 until 40) File(work, "d${i % 4}/f$i").apply {
          parentFile.mkdirs()
          writeText("batched-$i")
        }
        val child = Child(work, haveBatch = 7)
        for (i in listOf(0, 6, 7, 39)) {
          assertEquals("read batched-$i", child.ask("read ${work.path}/d${i % 4}/f$i"))
        }
        assertEquals(0, child.finish(0))
      }

      test("a manifest larger than one frame is staged in parts") {
        bwrapWorks()
        server
        val work = workdir()
        // About 6 MB of manifest, over RenderWire.MAX_FRAME, from one directory's worth of names.
        val name = "x".repeat(200)
        for (i in 0 until 20_000) File(work, "classes/p${i % 50}/$name$i.class").apply {
          parentFile.mkdirs()
          writeText("c")
        }
        val child = Child(work)
        assertEquals("read c", child.ask("read ${work.path}/classes/p7/${name}19957.class"))
        assertEquals(0, child.finish(0))
      }

      test("stderr written just before the exit reaches the host") {
        bwrapWorks()
        server
        val child = Child(workdir())
        child.ask("cwd")
        child.sendOnly("die out of memory")
        assertEquals(3, child.exit.get(60, TimeUnit.SECONDS))
        assertTrue("dying: out of memory" in child.stderr.toString(), child.stderr.toString())
      }

      test("an argfile outside the work directory is shipped with what it lists") {
        bwrapWorks()
        server
        val work = workdir()
        val argfile =
          File(temp, "opts/daemon.args").apply {
            parentFile.mkdirs()
            writeText("-cp \"${classesDir().path}\"\n")
          }
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val code =
          RenderExec(
              socket = socket,
              workdir = work,
              command =
                listOf(
                  File(System.getProperty("java.home"), "bin/java").path,
                  "@${argfile.path}",
                  "ee.schimke.composeai.renderrun.EchoChild",
                ),
              cwd = work,
              stdin = "cwd\nexit 0\n".byteInputStream(),
              stdout = stdout,
              stderr = PrintStream(stderr, true),
            )
            .run()
        assertEquals(0, code, stderr.toString())
        assertEquals("cwd ${work.path}", stdout.toString().trim())
      }

      test("argfiles are tokenized the way the java launcher does") {
        assertEquals(
          listOf("-cp", "/a b/c.jar:/d.jar", "Main"),
          RenderExec.tokenize("-cp \"/a b/c.jar:/d.jar\"\n  Main\n"),
        )
      }
    }
}

private class RenderRunFixture {
  val temp = Files.createTempDirectory("render-run-test").toFile()

  val socket = File(temp, "run.sock")

  val server: RenderRunServer by lazy {
    RenderRunServer(stateDir = File(temp, "state"), sandbox = Bubblewrap(), onLog = {})
      .serve(socket)
  }

  fun cleanup() {
    runCatching { server.close() }
    temp.deleteRecursively()
  }

  /** A host-side session: write a line to the child, read its answer. */
  inner class Child(
    workdir: File,
    extraArgs: List<String> = emptyList(),
    haveBatch: Int? = null,
  ) {
    private val toChild = PipedOutputStream()
    private val childStdin = PipedInputStream(toChild, 1 shl 16)
    private val fromChild = PipedInputStream(1 shl 16)
    private val childStdout = PipedOutputStream(fromChild)
    private val lines = BufferedReader(InputStreamReader(fromChild))
    val stderr = ByteArrayOutputStream()
    val exit: CompletableFuture<Int> = CompletableFuture.supplyAsync {
      try {
        RenderExec(
            socket = socket,
            workdir = workdir,
            command =
              listOf(
                File(System.getProperty("java.home"), "bin/java").path,
                "-cp",
                classesDir().path,
              ) + extraArgs + "ee.schimke.composeai.renderrun.EchoChild",
            lane = "test",
            cwd = workdir,
            stdin = childStdin,
            stdout = childStdout,
            stderr = PrintStream(stderr, true),
          )
          .apply { haveBatch?.let { this.haveBatch = it } }
          .run()
      } finally {
        childStdout.close()
      }
    }

    fun ask(line: String): String {
      toChild.write("$line\n".toByteArray())
      toChild.flush()
      return lines.readLine() ?: error("the child closed its stdout: ${stderr.toString()}")
    }

    fun sendOnly(line: String) {
      toChild.write("$line\n".toByteArray())
      toChild.flush()
    }

    fun finish(code: Int): Int {
      toChild.write("exit $code\n".toByteArray())
      toChild.flush()
      return exit.get(60, TimeUnit.SECONDS)
    }
  }

  fun classesDir(): File = File(EchoChild::class.java.protectionDomain.codeSource.location.toURI())

  fun bwrapWorks() = assumeTrue(Bubblewrap.probe() == null, "bubblewrap cannot run here")

  fun workdir(): File = File(temp, "host/work-${System.nanoTime()}").apply { mkdirs() }
}
