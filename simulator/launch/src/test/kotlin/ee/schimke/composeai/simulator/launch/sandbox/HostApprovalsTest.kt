package ee.schimke.composeai.simulator.launch.sandbox

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [HostApprovals] on its own: who is asked, when, and what each answer covers. */
class HostApprovalsTest {

  @Test
  fun `connections to one host share one question, answered by a grant`() {
    val asked = CopyOnWriteArrayList<HostApprovals.Request>()
    val approvals = HostApprovals(onRequest = { asked += it }, waitMs = 10_000)
    val first = CompletableFuture.supplyAsync { approvals.await("API.Example.com.", 443) }
    val second = CompletableFuture.supplyAsync { approvals.await("api.example.com", 443) }
    val deadline = System.currentTimeMillis() + 5_000
    while (approvals.decisions.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(5)
    assertEquals(HostApprovals.State.PENDING, approvals.decisions.getValue("api.example.com").state)
    approvals.grant("api.example.com", by = "person")
    assertTrue(first.get(5, TimeUnit.SECONDS))
    assertTrue(second.get(5, TimeUnit.SECONDS))
    assertEquals(listOf(HostApprovals.Request("api.example.com", 443)), asked.toList())
    assertEquals(
      HostApprovals.Decision(HostApprovals.State.GRANTED, "person", 443),
      approvals.decisions["api.example.com"],
    )
  }

  @Test
  fun `a grant covers subdomains, a deny only its own name, and outranks a parent's grant`() {
    val approvals = HostApprovals(waitMs = 10)
    approvals.grant("example.com")
    assertTrue(approvals.await("example.com", 443))
    assertTrue(approvals.await("a.b.example.com", 443))
    assertFalse(approvals.await("notexample.com", 443), "a suffix only after a dot")
    approvals.deny("ads.example.com")
    assertFalse(approvals.await("ads.example.com", 443))
    assertFalse(approvals.granted("ads.example.com"))
    assertTrue(approvals.await("x.ads.example.com", 443), "a deny is exact")
  }

  @Test
  fun `an unanswered host times out pending, and a later grant still lets it through`() {
    val approvals = HostApprovals(waitMs = 20)
    assertFalse(approvals.await("late.example.com", 443))
    assertEquals(
      HostApprovals.State.PENDING,
      approvals.decisions.getValue("late.example.com").state,
    )
    approvals.grant("late.example.com")
    assertTrue(approvals.await("late.example.com", 443))
  }

  @Test
  fun `forget asks again, and a deny answers what waits`() {
    val asked = CopyOnWriteArrayList<String>()
    val approvals = HostApprovals(onRequest = { asked += it.host }, waitMs = 10_000)
    val waiting = CompletableFuture.supplyAsync { approvals.await("x.example.com", 80) }
    val deadline = System.currentTimeMillis() + 5_000
    while (asked.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(5)
    approvals.deny("x.example.com")
    assertFalse(waiting.get(5, TimeUnit.SECONDS))
    approvals.forget("x.example.com")
    assertNull(approvals.decisions["x.example.com"])
    val again = CompletableFuture.supplyAsync { approvals.await("x.example.com", 80) }
    while (asked.size < 2 && System.currentTimeMillis() < deadline) Thread.sleep(5)
    assertEquals(listOf("x.example.com", "x.example.com"), asked.toList())
    approvals.grant("x.example.com")
    assertTrue(again.get(5, TimeUnit.SECONDS))
  }

  @Test
  fun `at most so many hosts wait at once, the rest refused unasked`() {
    val asked = CopyOnWriteArrayList<String>()
    val approvals = HostApprovals(onRequest = { asked += it.host }, waitMs = 1)
    repeat(HostApprovals.MAX_PENDING + 5) { approvals.await("h$it.example.com", 443) }
    assertEquals(HostApprovals.MAX_PENDING, asked.size)
  }

  @Test
  fun `an IPv6 literal the proxy asked about can be answered`() {
    val approvals = HostApprovals(waitMs = 1)
    assertFalse(approvals.await("2001:4860:4860::8888", 443))
    approvals.grant("[2001:4860:4860::8888]")
    assertTrue(approvals.await("2001:4860:4860::8888", 443))
    approvals.deny("2606:4700::1111")
    assertFalse(approvals.await("2606:4700::1111", 443))
    assertFailsWith<IllegalArgumentException> { approvals.grant("2001:db8::zz") }
  }

  @Test
  fun `an answer applies only while the host is pending`() {
    val approvals = HostApprovals(waitMs = 1)
    assertFalse(approvals.answer("new.example.com", true, "person"), "never asked")
    approvals.await("a.example.com", 443)
    approvals.deny("a.example.com")
    assertFalse(approvals.answer("a.example.com", true, "person"), "the agent's deny stands")
    assertFalse(approvals.granted("a.example.com"))
    approvals.await("b.example.com", 443)
    assertTrue(approvals.answer("b.example.com", true, "person"))
    assertEquals("person", approvals.decisions.getValue("b.example.com").by)
  }

  @Test
  fun `only host names are granted`() {
    val approvals = HostApprovals()
    for (bad in listOf("", "*.example.com", "example.com/path", "http://example.com", "a b")) {
      assertFailsWith<IllegalArgumentException>(bad) { approvals.grant(bad) }
    }
  }
}
