package ee.schimke.composeai.cli.simulator.aglose

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.cli.simulator.LiveReload
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** The bridge's `reload` and `update`, and an edit's own reload ([AgloseReload]). */
val AgloseReloadTest by testSuite {
  testFixture { AgloseReloadFixture() } closeWith
    {
      clean()
    } asContextForEach
    {
      test(
        "a reload starts the app on the new APK with its data, and not at all without a change",
      ) {
        val reload = project()
        val bridge = bridge(reload)
        assertEquals("unchanged", bridge.ask("""{"cmd":"reload"}""").mode())
        assertEquals(1, starts.size)
        apk.writeText("two")
        // What the app runs is not the file that Gradle writes over.
        assertEquals("one", reload.apk.readText())
        assertEquals("apk", bridge.ask("""{"cmd":"reload"}""").mode())
        assertEquals("two" to false, starts.last())
        assertEquals("apk", bridge.ask("""{"cmd":"reload","full":true,"keepData":false}""").mode())
        assertEquals("two" to true, starts.last())
        assertEquals(1, work.listFiles()!!.size)
      }

      test(
        "a build that fails leaves the app alone, and an app that did not start is started again",
      ) {
        val bridge = bridge(project())
        result = result.copy(ok = false, errors = listOf("e: Main.kt:1 oops"))
        assertContains("${bridge.ask("""{"cmd":"reload"}""")}", "e: Main.kt:1 oops")
        assertEquals(1, starts.size)
        result = result.copy(ok = true)
        apk.writeText("two")
        failing = true
        assertContains("${bridge.ask("""{"cmd":"reload"}""")}", "it crashed")
        failing = false
        assertEquals("apk", bridge.ask("""{"cmd":"reload"}""").mode())
      }

      test("an edit reloads by itself, and requests are answered while it is built") {
        val bridge = bridge(project())
        val (started, finish) = CountDownLatch(1) to CountDownLatch(1)
        building = {
          started.countDown()
          finish.await(20, TimeUnit.SECONDS)
        }
        apk.writeText("two")
        val edit = thread { bridge.edited() }
        assertTrue(started.await(20, TimeUnit.SECONDS))
        // It asks for a reload too, which waits for that build, and the edit's for this request.
        building = {}
        output.reset()
        val requests = """{"cmd":"ping"}""" + "\n" + """{"cmd":"reload"}""" + "\n"
        val asked = thread { bridge.run(requests.reader().buffered()) }
        while ("pong" !in "$output") Thread.sleep(5)
        finish.countDown()
        listOf(edit, asked).forEach {
          it.join(20_000)
          assertTrue(!it.isAlive)
        }
        assertContains("$output", """{"event":"reload",""")
        assertEquals(listOf("one", "two"), starts.map { it.first })
      }

      test("update takes another APK, and reload needs a project") {
        val bridge = bridge(AgloseReload(apk))
        val next = dir.resolve("next.apk").apply { writeText("next") }
        assertContains("${bridge.ask("""{"cmd":"reload"}""")}", "--project <dir>")
        assertContains("${bridge.ask("""{"cmd":"update"}""")}", "needs `apk`")
        assertContains(
          "${bridge.ask("""{"cmd":"update","apk":"${next.path}.gone"}""")}",
          "no such APK",
        )
        bridge.ask("""{"cmd":"update","apk":"${next.path}"}""")
        assertEquals("next" to false, starts.last())
      }

      test("apksim gets a path without `..` or `.`, which it cannot open on a Mac") {
        val reload = AgloseReload(apk)
        val next = dir.resolve("next.apk").apply { writeText("next") }
        bridge(reload).ask("""{"cmd":"update","apk":"${work.path}/../next.apk"}""")
        assertEquals(next.canonicalFile, reload.apk)
        assertEquals(next.canonicalFile, AgloseReload.file("${dir.path}/./next.apk"))
        // A link is left as it is: its name may say more than its target's.
        assertEquals(next.absoluteFile, AgloseReload.file(next.path))
      }

      test("an app that update started is compared with what it was, not with the file since") {
        val bridge = bridge(project())
        val next = dir.resolve("next.apk").apply { writeText("next") }
        bridge.ask("""{"cmd":"update","apk":"${next.path}"}""")
        assertEquals("next" to false, starts.last())
        // A build writes over it: what runs is the copy, and the caller's own file is left alone.
        next.writeText("two")
        apk.writeText("two")
        assertEquals("apk", bridge.ask("""{"cmd":"reload"}""").mode())
        assertEquals("two" to false, starts.last())
        assertTrue(next.isFile)
      }
    }
}

private class AgloseReloadFixture {
  val dir: File = Files.createTempDirectory("reload").toFile()

  val apk = dir.resolve("app.apk").apply { writeText("one") }

  val work = dir.resolve("work").apply { mkdirs() }

  /** Each start's APK as it was then, and whether the app's data was wiped. */
  val starts = mutableListOf<Pair<String, Boolean>>()

  var failing = false

  var result = LiveReload.Build(ok = true, ms = 1, tasks = emptyList(), errors = emptyList())

  var building: () -> Unit = {}

  val output = ByteArrayOutputStream()

  fun bridge(reload: AgloseReload): AgloseBridge =
    AgloseBridge(
        launch = { fresh, _, _ ->
          starts += reload.apk.readText() to fresh
          check(!failing) { "it crashed" }
          FakeApp()
        },
        out = PrintStream(output),
        reload = reload,
      )
      .also { it.start(fresh = true) }

  fun project() =
    AgloseReload(
      apk,
      {
        building()
        result to apk
      },
      work,
    )

  fun AgloseBridge.ask(request: String): JsonObject =
    reply(Json.parseToJsonElement(request).jsonObject)

  fun JsonObject.mode() = (this["result"] as? JsonObject)?.string("mode")

  fun clean() {
    dir.deleteRecursively()
  }
}

private class FakeApp : AgloseApp {
  override fun command(line: String) = if (line.startsWith("info")) "behind=none" else "ok"

  override fun shell(command: List<String>) = "ok"

  override fun info() =
    AgloseApp.Info("com.shop", "Main", 37, 822, 1782, 2.0, 0, false, false, 1.0, "en-US")

  override fun screenshot() = ByteArray(0)

  override fun frames() = throw UnsupportedOperationException()

  override val pid = 1L
  override val exit = CompletableFuture<AgloseApp.Exit>()

  override fun close() {}
}
