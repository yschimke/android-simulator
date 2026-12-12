package ee.schimke.composeai.cli.simulator.desktop

import ee.schimke.composeai.simulator.launch.sandbox.HostApprovals
import java.io.File
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * `--host-approval`: the person's dialog (`ask`), the agent's `hostRequest` event and `hosts`
 * command (`agent`, and `ask` with an agent beside the person).
 */
class DesktopHostApprovalsTest {

  private class FakeHost(private val answer: CompletableFuture<Boolean>) : DesktopHost {
    val questions = CopyOnWriteArrayList<String>()
    val notices = CopyOnWriteArrayList<String>()

    override fun browse(uri: URI) = false

    override fun mail(uri: URI) = false

    override fun chooseFiles(title: String, multiple: Boolean) = emptyList<File>()

    override fun chooseSaveFile(title: String, suggestedName: String): File? = null

    override fun clipboardText(): String? = null

    override fun setClipboardText(text: String) {}

    override fun confirm(title: String, question: String): Boolean {
      questions += question
      return answer.get(5, TimeUnit.SECONDS)
    }

    override fun choose(title: String, lines: List<String>, yes: String, no: String): Boolean {
      questions += "$title: ${lines.joinToString(" / ")} [$yes|$no]"
      return answer.get(5, TimeUnit.SECONDS)
    }

    override fun notice(message: String) {
      notices += message
    }
  }

  private fun waitFor(condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 5_000
    while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(5)
    assertTrue(condition())
  }

  @Test
  fun `ask puts the question to the person, and tells the agent`() {
    val answer = CompletableFuture<Boolean>()
    val host = FakeHost(answer)
    val events = CopyOnWriteArrayList<String>()
    DesktopHostApprovals("ask", host, { "Sample" }, events::add, waitMs = 10_000).use { shell ->
      val connection = CompletableFuture.supplyAsync {
        shell.approvals.await("api.example.com", 443)
      }
      waitFor { host.questions.isNotEmpty() }
      assertEquals(
        listOf(
          "Network: Sample wants to connect to api.example.com / " +
            "Allow it for this session? [Allow|Block]",
        ),
        host.questions.toList(),
      )
      val event = Json.parseToJsonElement(events.single()).jsonObject
      assertEquals("hostRequest", event["event"]!!.jsonPrimitive.content)
      assertEquals("api.example.com", event["host"]!!.jsonPrimitive.content)
      answer.complete(true)
      assertTrue(connection.get(5, TimeUnit.SECONDS))
      val described = shell.describe(null)["hosts"]!!.jsonObject["api.example.com"]!!.jsonObject
      assertEquals("granted", described["state"]!!.jsonPrimitive.content)
      assertEquals("person", described["by"]!!.jsonPrimitive.content)
    }
  }

  @Test
  fun `agent answers with the hosts command, which can't speak for the person`() {
    val host = FakeHost(CompletableFuture())
    val events = CopyOnWriteArrayList<String>()
    DesktopHostApprovals("agent", host, { "Sample" }, events::add, waitMs = 10_000).use { shell ->
      val connection = CompletableFuture.supplyAsync {
        shell.approvals.await("cdn.example.org", 443)
      }
      waitFor { events.isNotEmpty() }
      assertTrue(host.questions.isEmpty(), "no dialog in agent mode")
      val pending = shell.describe(null)["hosts"]!!.jsonObject["cdn.example.org"]!!.jsonObject
      assertEquals("pending", pending["state"]!!.jsonPrimitive.content)
      val reply =
        shell.command(
          Json.parseToJsonElement(
              """{"cmd":"hosts","allow":"example.org","deny":["ads.example.net"],"by":"person"}""",
            )
            .jsonObject,
          null,
        )
      assertTrue(connection.get(5, TimeUnit.SECONDS))
      val hosts = reply["hosts"]!!.jsonObject
      assertEquals("granted", hosts.state("example.org"))
      assertEquals("agent", hosts["example.org"]!!.jsonObject["by"]!!.jsonPrimitive.content)
      assertEquals("denied", hosts.state("ads.example.net"))
      assertFalse("cdn.example.org" in hosts, "answered by its parent's grant")
      shell.command(Json.parseToJsonElement("""{"forget":"ads.example.net"}""").jsonObject, null)
      assertFalse("ads.example.net" in shell.describe(null)["hosts"]!!.jsonObject)
    }
  }

  @Test
  fun `the person's answer comes too late to override the agent's`() {
    val answer = CompletableFuture<Boolean>()
    val host = FakeHost(answer)
    DesktopHostApprovals("ask", host, { "Sample" }, null, waitMs = 10_000).use { shell ->
      val connection = CompletableFuture.supplyAsync { shell.approvals.await("a.example.com", 443) }
      waitFor { host.questions.isNotEmpty() }
      shell.approvals.grant("a.example.com")
      assertTrue(connection.get(5, TimeUnit.SECONDS))
      answer.complete(false)
      Thread.sleep(50)
      assertEquals(
        HostApprovals.State.GRANTED,
        shell.approvals.decisions.getValue("a.example.com").state,
      )
    }
  }

  private fun JsonObject.state(host: String) =
    this[host]!!.jsonObject["state"]!!.jsonPrimitive.content
}
