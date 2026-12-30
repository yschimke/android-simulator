package ee.schimke.composeai.cli.simulator.aglose

import de.infix.testBalloon.framework.core.testSuite
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Two bridges as one session, with scripts in their place. */
val AglosePairTest by testSuite {
  fun sh(script: String) = listOf("/bin/sh", "-c", script)
  // Says each line back as its event, and ends when told to, or when its input does.
  fun echo(end: Int) =
    sh(
      "while read -r l; do case \"\$l\" in *quit*) exit $end;; esac; " +
        "echo \"{\\\"got\\\":\$l}\"; done; sleep 1; exit 7",
    )

  fun run(commands: List<Pair<String, List<String>>>, input: String, control: Boolean = true) =
    CopyOnWriteArrayList<String>().let { out ->
      val log = CopyOnWriteArrayList<String>()
      val pair = AglosePair(commands, control, input.reader().buffered(), out::add, log::add)
      Triple(pair.run(), out.toList(), log.toList())
    }

  test("a command goes to its device, and what comes back says which it was") {
    val (code, out, _) =
      run(
        listOf("phone" to echo(3), "watch" to echo(4)),
        """
        {"id":1,"cmd":"info"}
        {"id":2,"device":"watch","cmd":"info"}
        {"id":3,"device":"tablet","cmd":"info"}
        {"id":4,"device":"watch","cmd":"quit"}
        """
          .trimIndent(),
      )
    assertEquals(4, code, "the first to end ends the session")
    val lines = out.map { Json.parseToJsonElement(it).jsonObject }
    assertEquals("""{"event":"launch","apps":["phone","watch"]}""", out.first())
    fun got(device: String) = lines.filter {
      "got" in it && it["device"]?.jsonPrimitive?.content == device
    }
    assertEquals(listOf("""{"id":2,"cmd":"info"}"""), got("watch").map { "${it["got"]}" })
    assertContains(out.single { "tablet" in it }, "[phone, watch] are running")
    assertTrue(lines.any { "${it["event"]}" == "\"exited\"" && "${it["code"]}" == "4" }, "$out")
  }

  test("a client that is gone ends both, and a log line names its device") {
    val (code, _, log) =
      run(listOf("phone" to echo(3), "watch" to sh("echo hello >&2; cat >/dev/null; exit 7")), "")
    assertEquals(7, code)
    assertContains(log, "[watch] hello")
  }

  test("without a client their output is a log") {
    val (_, out, log) =
      run(listOf("phone" to sh("echo one; sleep 1"), "watch" to sh("sleep 9")), "", false)
    assertEquals(emptyList(), out)
    assertContains(log, "[phone] one")
  }
}
