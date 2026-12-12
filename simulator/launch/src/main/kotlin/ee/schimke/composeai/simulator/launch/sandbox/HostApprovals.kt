package ee.schimke.composeai.simulator.launch.sandbox

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * One app's hosts decided while it runs, for one session: what a [SandboxProxy] does with a host
 * off its allow list when someone can be asked, instead of refusing it outright.
 *
 * The first connection to such a host makes it [State.PENDING] and tells [onRequest] once; that
 * connection, and every other to the same host, waits up to [waitMs] for a [grant] or [deny],
 * whoever gives it (the person, in a dialog; an agent, by a command). A grant lets the host through
 * for the rest of the session, as an allow-list entry does: exactly, or as a suffix after a dot. A
 * deny refuses it at once from then on. A request nobody answered in time is refused but stays
 * pending, so a later grant still lets the app's next try through.
 *
 * Nothing here widens what the proxy refuses on other grounds: the host's own loopback, private
 * networks and ports off its list stay refused whatever is granted. Decisions are the session's
 * only; nothing is saved.
 */
public class HostApprovals(
  /** Told each host that became pending, once: ask the person, or tell the agent. */
  private val onRequest: (Request) -> Unit = {},
  /** How long a connection to a pending host waits for a decision before it is refused. */
  public val waitMs: Long = DEFAULT_WAIT_MS,
) {
  /** Where a host stands. */
  public enum class State {
    PENDING,
    GRANTED,
    DENIED,
  }

  /** A host the app asked for, at [port], that nobody has decided yet. */
  public data class Request(val host: String, val port: Int)

  /** A host's [state], who decided it ([by]; null while pending), and the port it was asked at. */
  public data class Decision(val state: State, val by: String?, val port: Int?)

  private val decided = ConcurrentHashMap<String, Decision>()
  private val waiting = ConcurrentHashMap<String, CompletableFuture<Boolean>>()

  /** Every host asked about or decided, lower case: granted, denied and pending. */
  public val decisions: Map<String, Decision>
    get() = buildMap {
      for ((host, future) in waiting) {
        if (!future.isDone) put(host, Decision(State.PENDING, null, ports[host]))
      }
      putAll(decided)
    }

  private val ports = ConcurrentHashMap<String, Int>()

  /**
   * Lets [host] through for the rest of the session (and its subdomains, as an allow-list entry
   * does), answering every connection waiting on it or a subdomain of it. [by] says who.
   */
  @Synchronized
  public fun grant(host: String, by: String = "agent") {
    val h = normalize(host)
    decided[h] = Decision(State.GRANTED, by, ports[h])
    for ((pending, future) in waiting) if (covers(h, pending)) future.complete(true)
    waiting.keys.removeIf { covers(h, it) }
  }

  /** Refuses [host] (exactly) for the rest of the session, answering what waits on it. */
  @Synchronized
  public fun deny(host: String, by: String = "agent") {
    val h = normalize(host)
    decided[h] = Decision(State.DENIED, by, ports[h])
    waiting.remove(h)?.complete(false)
  }

  /**
   * [host]'s answer, given only while it is still pending: false, and nothing changed, once anyone
   * has decided it. For an answer that must not overwrite an earlier one (a dialog the agent
   * answered while it was open), where [grant] and [deny] always apply.
   */
  @Synchronized
  public fun answer(host: String, allow: Boolean, by: String): Boolean {
    val h = normalize(host)
    if (waiting[h]?.isDone != false || decided.containsKey(h) || granted(h)) return false
    if (allow) grant(h, by) else deny(h, by)
    return true
  }

  /** Forgets [host]'s decision: the app's next connection to it asks again. */
  @Synchronized
  public fun forget(host: String) {
    val h = normalize(host)
    decided.remove(h)
    waiting.remove(h)?.complete(false)
  }

  /**
   * Whether [host] is granted now, by its own grant or a parent domain's, and not denied itself.
   */
  public fun granted(host: String): Boolean {
    val h = host.lowercase().trimEnd('.')
    if (decided[h]?.state == State.DENIED) return false
    return decided.any { (k, v) -> v.state == State.GRANTED && covers(k, h) }
  }

  /**
   * [host]'s answer for a connection at [port]: true to let it through. Blocks up to [waitMs] while
   * it is pending; the first connection to an undecided host tells [onRequest]. At most
   * [MAX_PENDING] hosts wait at once, since the app chooses the names: past that, refused unasked.
   */
  public fun await(host: String, port: Int): Boolean {
    val h = host.lowercase().trimEnd('.')
    // A host's own deny outranks a parent domain's grant: `ads.example.com` under `example.com`.
    if (decided[h]?.state == State.DENIED) return false
    if (granted(h)) return true
    var created = false
    val future =
      waiting[h]
        ?: run {
          if (waiting.size >= MAX_PENDING) return false
          waiting.computeIfAbsent(h) {
            created = true
            ports[h] = port
            CompletableFuture()
          }
        }
    if (created) runCatching { onRequest(Request(h, port)) }
    // A grant may have landed between the check above and the future's creation.
    if (granted(h)) future.complete(true)
    return try {
      future.get(waitMs, TimeUnit.MILLISECONDS)
    } catch (_: TimeoutException) {
      false
    }
  }

  public companion object {
    /** Long enough for a person to read a dialog; an app's own timeout is often about this. */
    public const val DEFAULT_WAIT_MS: Long = 30_000

    /** How many hosts may wait for a decision at once. */
    public const val MAX_PENDING: Int = 32

    /** The names [grant] and [deny] take (they take IPv6 literals too): no wildcards. */
    public val HOST: Regex =
      Regex("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*")

    private fun normalize(host: String): String {
      val h = host.trim().lowercase().trimEnd('.').removePrefix("[").removeSuffix("]")
      require(h.length in 1..253 && (HOST.matches(h) || isIpv6Literal(h))) {
        "a host is a name like api.example.com, not '$host'"
      }
      return h
    }

    /**
     * Whether [host] is an IPv6 address, as the proxy passes one (without its brackets): parsed as
     * a literal only, so no name is looked up.
     */
    private fun isIpv6Literal(host: String): Boolean =
      ':' in host &&
        host.all { it.isDigit() || it in 'a'..'f' || it == ':' || it == '.' } &&
        runCatching { java.net.InetAddress.getByName(host) is java.net.Inet6Address }
          .getOrDefault(false)

    /** Whether a grant of [granted] covers [host]: the same name, or a subdomain of it. */
    internal fun covers(granted: String, host: String): Boolean =
      host == granted || host.endsWith(".$granted")
  }
}
