package ee.schimke.composeai.simulator.service

import ee.schimke.composeai.simulator.launch.AppSimulatorNetwork
import ee.schimke.composeai.simulator.launch.sandbox.HostApprovals
import ee.schimke.composeai.simulator.launch.sandbox.SandboxProxy
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/**
 * `simulator-service egress`: the host's end of a runner's way out. A runner with no network of its
 * own (`sim-run` in a guest VM) sends each allowed connection of an app here as `CONNECT host:port`
 * by name, over a bridge to [socket]; this proxy resolves the name and connects, but only to
 * [allowHosts] (exactly, or as a suffix after a dot), at ports 80 and 443, and never to a private,
 * link-local, shared or local address, whatever a name resolves to.
 *
 * It is the operator's ceiling, held outside the guest: each app's own `allowHosts` is checked in
 * its jail first, so an app reaches the hosts both lists name, and an app that escapes its jail and
 * the guest's users still reaches no more than this list. It holds no secret.
 */
data class SimulatorEgressConfig(
  /** `SIM_EGRESS_LISTEN`: the Unix socket it listens on. */
  val socket: File,
  /** `SIM_EGRESS_HOSTS`: the hosts any app may reach through it, comma-separated. */
  val allowHosts: Set<String>,
  /**
   * `SIM_EGRESS_GRANTS`: hosts operators allowed in live sessions, written by the service
   * ([SimulatorEgressGrants]), let through besides [allowHosts]. Null for none.
   */
  val grants: SimulatorEgressGrants? = null,
) {
  companion object {
    fun fromEnv(env: Map<String, String> = System.getenv()): SimulatorEgressConfig {
      fun value(name: String) = env[name]?.trim()?.takeIf { it.isNotEmpty() }
      val socket =
        requireNotNull(value("SIM_EGRESS_LISTEN")) { "SIM_EGRESS_LISTEN names the socket to serve" }
      require(socket.startsWith("/")) { "SIM_EGRESS_LISTEN is an absolute path" }
      val hosts =
        value("SIM_EGRESS_HOSTS")
          ?.split(',')
          ?.map { it.trim().lowercase() }
          ?.filter { it.isNotEmpty() }
          ?.toSet()
          .orEmpty()
      // An empty list would be every public host: say which, always.
      require(hosts.isNotEmpty()) { "SIM_EGRESS_HOSTS names the hosts apps may reach" }
      hosts
        .firstOrNull {
          !SimulatorAppConfig.ALLOW_HOST.matches(it) ||
            it.substringAfterLast('.').none(Char::isLetter)
        }
        ?.let { throw IllegalArgumentException("SIM_EGRESS_HOSTS entry '$it' is not a host name") }
      return SimulatorEgressConfig(File(socket), hosts, SimulatorEgressGrants.fromEnv(env))
    }
  }
}

/**
 * Serves [config] until the process ends. The socket is made `rw-rw----`: the bridge that forwards
 * a runner's connections to it is in the socket's group (its directory's, when that is setgid).
 */
fun serveEgress(
  config: SimulatorEgressConfig,
  onLog: (String) -> Unit = System.err::println,
): SandboxProxy {
  val sync = config.grants?.let { EgressGrantsSync(it, onLog) }
  val proxy =
    SandboxProxy(
        config.socket,
        allow = config.allowHosts,
        onBlocked = { onLog("simulator-service egress: refused $it") },
        proxies = null,
        blockPrivateNetworks = true,
        ports = AppSimulatorNetwork.Proxy.WEB_PORTS,
        approvals = sync?.approvals,
      )
      .start()
  sync?.start()
  Files.setPosixFilePermissions(
    config.socket.toPath(),
    PosixFilePermissions.fromString("rw-rw----"),
  )
  onLog(
    "simulator-service egress: serving ${config.socket} for ${config.allowHosts.sorted()} at " +
      "ports ${AppSimulatorNetwork.Proxy.WEB_PORTS.sorted()}" +
      (config.grants?.let { ", and the hosts sessions allowed in ${it.dir}" } ?: ""),
  )
  return proxy
}

/**
 * The egress proxy's view of [grants]: an approvals ledger the proxy asks about each host off its
 * list, kept equal to what the service wrote. Read every [periodMillis], and at once when a new
 * host is asked about; a host no session allowed is refused at the next read instead of waiting out
 * the whole [waitMillis].
 */
internal class EgressGrantsSync(
  private val grants: SimulatorEgressGrants,
  private val onLog: (String) -> Unit = {},
  waitMillis: Long = 2_000,
  private val periodMillis: Long = 250,
) : AutoCloseable {
  val approvals = HostApprovals(onRequest = { sync() }, waitMs = waitMillis)
  private var synced: Set<String> = emptySet()
  private val timer =
    java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
      Thread(r, "egress-grants").apply { isDaemon = true }
    }

  fun start(): EgressGrantsSync {
    timer.scheduleWithFixedDelay(
      { runCatching { sync() }.onFailure { onLog("simulator-service egress: grants: $it") } },
      0,
      periodMillis,
      java.util.concurrent.TimeUnit.MILLISECONDS,
    )
    return this
  }

  @Synchronized
  fun sync() {
    val now = grants.all()
    for (host in now - synced) approvals.grant(host, by = "service")
    for (host in synced - now) approvals.forget(host)
    synced = now
    // Asked about, allowed by no session: refused now, not when the wait ends.
    for ((host, decision) in approvals.decisions) {
      if (decision.state == HostApprovals.State.PENDING) approvals.forget(host)
    }
  }

  override fun close() {
    timer.shutdownNow()
  }
}
