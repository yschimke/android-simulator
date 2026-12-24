package ee.schimke.composeai.simulator.launch

import ee.schimke.composeai.simulator.launch.sandbox.Bubblewrap
import ee.schimke.composeai.simulator.launch.sandbox.HostApprovals
import ee.schimke.composeai.simulator.launch.sandbox.Sandbox
import ee.schimke.composeai.simulator.launch.sandbox.SandboxFiles
import ee.schimke.composeai.simulator.launch.sandbox.SandboxPolicy
import ee.schimke.composeai.simulator.launch.sandbox.SandboxProxy
import ee.schimke.composeai.simulator.launch.sandbox.Seatbelt
import java.io.Closeable
import java.io.File
import java.nio.file.Files

/**
 * What an app's network is inside an [AppSimulatorSandbox]: nothing at all, or the sandbox's
 * filtering proxy ([SandboxProxy]), which the simulator's own relay points the app's HTTP clients
 * at. A raw socket that skips the proxy goes nowhere either way.
 */
public sealed class AppSimulatorNetwork {
  /** No network: a loopback interface of the sandbox's own, and nothing beyond it. */
  public object None : AppSimulatorNetwork()

  /**
   * Through the proxy, to [allowHosts] (exactly, or as a suffix after a dot), at [ports]. An empty
   * list is refused unless [anyHost] says every public host is meant: forgetting the list never
   * opens the network. The host's own loopback and addresses are never reachable, and with
   * [blockPrivateNetworks] (the default here, unlike the desktop's) neither are private, link-local
   * or shared addresses: the server's neighbours and its cloud's metadata service.
   */
  public data class Proxy(
    public val allowHosts: Set<String> = emptySet(),
    public val blockPrivateNetworks: Boolean = true,
    /** Told each host the proxy refused. */
    public val onRefused: (String) -> Unit = {},
    /** The ports an allowed host is reached at: HTTP's and HTTPS's. */
    public val ports: Set<Int> = WEB_PORTS,
    /** With an empty [allowHosts], every public host. */
    public val anyHost: Boolean = false,
  ) : AppSimulatorNetwork() {
    /**
     * An HTTP proxy's Unix socket that every allowed connection goes out through, as a `CONNECT
     * host:port` by name: for a host with no network of its own (a guest VM whose only link out is
     * this socket, bridged to its host). That proxy resolves names and is the one to refuse private
     * and local addresses; this one still refuses every host off [allowHosts] and every port off
     * [ports] before asking it. Null goes out directly.
     *
     * Set only by the constructor that takes it, and outside the primary constructor so that the
     * primary one, its default-argument form and `copy` keep their published signatures. `copy`
     * therefore drops it: build a network with an upstream from that constructor.
     */
    public var upstream: File? = null
      private set

    /** A network whose allowed connections go out through [upstream]. */
    public constructor(
      allowHosts: Set<String> = emptySet(),
      blockPrivateNetworks: Boolean = true,
      onRefused: (String) -> Unit = {},
      ports: Set<Int> = WEB_PORTS,
      anyHost: Boolean = false,
      upstream: File?,
    ) : this(allowHosts, blockPrivateNetworks, onRefused, ports, anyHost) {
      this.upstream = upstream
    }

    /**
     * The session's hosts decided while it runs ([HostApprovals]): a host off [allowHosts] waits
     * for an answer instead of being refused. With an empty [allowHosts], [anyHost] still says what
     * is meant: every public host may be asked for, and none is reached unasked. Set only by the
     * constructor that takes it, as [upstream] is.
     */
    public var approvals: HostApprovals? = null
      private set

    /** A network whose hosts off [allowHosts] are asked about ([approvals]). */
    public constructor(
      allowHosts: Set<String> = emptySet(),
      blockPrivateNetworks: Boolean = true,
      onRefused: (String) -> Unit = {},
      ports: Set<Int> = WEB_PORTS,
      anyHost: Boolean = false,
      upstream: File? = null,
      approvals: HostApprovals?,
    ) : this(allowHosts, blockPrivateNetworks, onRefused, ports, anyHost) {
      this.upstream = upstream
      this.approvals = approvals
    }

    override fun equals(other: Any?): Boolean =
      other is Proxy &&
        approvals === other.approvals &&
        allowHosts == other.allowHosts &&
        blockPrivateNetworks == other.blockPrivateNetworks &&
        onRefused == other.onRefused &&
        ports == other.ports &&
        anyHost == other.anyHost &&
        upstream == other.upstream

    override fun hashCode(): Int =
      listOf(allowHosts, blockPrivateNetworks, onRefused, ports, anyHost, upstream, approvals)
        .hashCode()

    override fun toString(): String =
      "Proxy(allowHosts=$allowHosts, blockPrivateNetworks=$blockPrivateNetworks, ports=$ports, " +
        "anyHost=$anyHost, upstream=$upstream, approvals=${approvals != null})"

    init {
      require(allowHosts.isNotEmpty() || anyHost) {
        "a proxy network names the hosts it allows (or says anyHost); AppSimulatorNetwork.None " +
          "is no network"
      }
      require(ports.isNotEmpty() && ports.all { it in 1..65535 }) { "ports are 1..65535" }
    }

    public companion object {
      public val WEB_PORTS: Set<Int> = setOf(80, 443)
    }
  }
}

/**
 * Runs every child JVM of an [AppSimulatorHost] — each APK's converter and each simulator — in
 * [sandbox], as `android-simulator --desktop` runs its app: the system's software read-only, the
 * simulator's jars, the APK and its converted classes read-only at their own paths, one directory
 * of its own writable (its home and temporary directory, under [workDir]), and nothing else of the
 * machine. A converter writes only its cache entry and has no network; a simulator's network is
 * [network].
 *
 * Robolectric is not a sandbox: an APK's code is ordinary JVM bytecode. A host that runs APKs it
 * did not build passes one of these, and checks [unavailableReason] before it offers to.
 *
 * A session of several JVMs (a pair, [AppSimulatorLaunch.installs], an app's other processes) meets
 * over Unix sockets instead of the host's loopback, which a jail's own network namespace cannot
 * reach: each hub also listens on a socket in a directory of the session's own under [workDir], and
 * each jail is given the sockets it uses, read-only, and its device's shared `/sdcard` and data
 * directory, writable.
 */
public class AppSimulatorSandbox(
  public val sandbox: Sandbox,
  /** Where each sandboxed JVM's own writable directory is made, and deleted when it ends. */
  public val workDir: File,
  public val network: AppSimulatorNetwork = AppSimulatorNetwork.None,
  /**
   * More paths every sandboxed JVM may read, at their own paths. A jail reads only what the
   * launcher names (the JDK, the simulator's jars, the APK and its classes, Robolectric's
   * `android-all`) and these: a path a host puts in [AppSimulatorLaunch.properties] is bound only
   * if it is listed here, since nothing is found by reading a command line.
   */
  public val read: Set<File> = emptySet(),
  /**
   * The whole environment a sandboxed JVM gets, of which the sandbox keeps only what a JVM needs.
   * Not this process's: a host's environment holds its secrets, and an app can read its own.
   */
  public val environment: Map<String, String> = defaultEnvironment(),
) {
  init {
    require(sandbox !is Sandbox.None) { "an AppSimulatorSandbox needs a sandbox, not none" }
  }

  /** Null when [sandbox] can run here; otherwise why not, in a few words. */
  public fun unavailableReason(): String? =
    when (sandbox) {
      is Bubblewrap ->
        if (!System.getProperty("os.name").orEmpty().startsWith("Linux")) {
          "bubblewrap is Linux's"
        } else if (probedBubblewrap.contains(sandbox.binary)) {
          null
        } else {
          Bubblewrap.probe(sandbox.binary).also {
            if (it == null) probedBubblewrap.add(sandbox.binary)
          }
        }
      is Seatbelt -> Seatbelt.probe(sandbox.binary)
      else -> null
    }

  /**
   * [command], the converter reading [reads] and writing only [out]'s directory, with no network.
   * What it may read is named by the caller, never found in [command]: a command line carries
   * strings from the APK (its package and process names), and a path among them would be bound in.
   */
  internal fun converter(command: List<String>, out: File, reads: Set<File>): List<String> {
    val writable = out.absoluteFile.parentFile
    return sandbox.wrap(
      command,
      SandboxPolicy(
        read = read + reads,
        write = setOf(writable),
        home = writable,
        environment = environment,
      ),
    )
  }

  /**
   * A simulator's jail: its own work directory, made now, and, with a proxy network, the proxy
   * serving it. [close] ends both.
   */
  internal fun simulator(): Jail = Jail(this)

  /**
   * A pooled simulator's jail ([AppSimulatorPool]): started before its app is known, so its network
   * is set up when the app is bound ([Jail.bindNetwork]), and it has a [Jail.slot], a directory it
   * may only read, where the app's files are linked in at the bind.
   */
  internal fun pooledSimulator(): Jail = Jail(this, pooled = true)

  internal class Jail(private val owner: AppSimulatorSandbox, pooled: Boolean = false) : Closeable {
    val dir: File =
      owner.workDir.absoluteFile.also(File::mkdirs).let {
        Files.createTempDirectory(it.toPath(), "sim-").toFile()
      }
    internal val home = File(dir, "home").also(File::mkdirs)
    internal val tmp = File(dir, "tmp").also(File::mkdirs)

    /**
     * A pooled jail's app files, linked in by the host at the bind: beside [dir], not in it, since
     * the app may write there, and these are the host's own files (hard links to its cache).
     */
    val slot: File? =
      if (!pooled) null
      else Files.createTempDirectory(owner.workDir.absoluteFile.toPath(), "slot-").toFile()

    /**
     * A pooled jail's writable share, beside [dir]: what a session's JVMs share (its device's bus
     * socket, `/sdcard`, an app's data directory across its processes) once the session that takes
     * this jail [adoptShare]s it. Bound in before the app is known, as an empty directory.
     */
    private val share: File? =
      if (!pooled) null
      else Files.createTempDirectory(owner.workDir.absoluteFile.toPath(), "s-").toFile()

    /** This pooled jail's pre-mounted writable share directory, or null for non-pooled jails. */
    internal val shareDir: File?
      get() = share

    @Volatile private var shareAdopted = false

    /**
     * [share], now its session's: deleted with the session rather than this jail, since a JVM of
     * the session that restarts later gets a jail of its own and still writes there.
     */
    fun adoptShare(): File {
      val dir = checkNotNull(share) { "only a pooled jail has a share" }
      check(!shareAdopted) { "the share is adopted once" }
      shareAdopted = true
      return dir
    }

    @Volatile private var proxy: SandboxProxy? = if (pooled) null else startProxy(owner.network)

    private fun startProxy(network: AppSimulatorNetwork): SandboxProxy? =
      (network as? AppSimulatorNetwork.Proxy)?.let {
        SandboxProxy(
            File(dir, "proxy.sock"),
            allow = it.allowHosts.map(String::lowercase).toSet(),
            onBlocked = it.onRefused,
            blockPrivateNetworks = it.blockPrivateNetworks,
            ports = it.ports,
            upstream = it.upstream,
            approvals = it.approvals,
          )
          .start()
      }

    /**
     * Where the sandbox shares the host's loopback (Seatbelt), the one port of it the relay may
     * listen on: fixed now, so the profile can allow it and nothing else there. A pooled jail,
     * whose network is not known yet, always has one.
     */
    private val relayPort: Int? =
      if ((pooled || proxy != null) && owner.sandbox.sharesHostLoopback) {
        java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { it.localPort }
      } else null

    /** What the simulator JVM is told: its temporary directory, and its proxy's socket. */
    val properties: Map<String, String> = buildMap {
      put("java.io.tmpdir", tmp.path)
      // Java reads user.home from the account's passwd entry, not HOME: the jail's, too.
      put("user.home", home.path)
      putAll(networkProperties())
    }

    private fun networkProperties(): Map<String, String> = buildMap {
      proxy?.let { put(SimulatorJvm.PROPERTY_PROXY_SOCKET, it.socket.path) }
      if (proxy != null) relayPort?.let { put(SimulatorJvm.PROPERTY_PROXY_PORT, "$it") }
    }

    /**
     * A pooled jail's network, once its app is known: [network]'s proxy, on a socket in [dir], and
     * what the simulator is told of it at the bind. Its sandbox must be this jail's own.
     */
    fun bindNetwork(network: AppSimulatorNetwork): Map<String, String> {
      check(slot != null && proxy == null) { "only a pooled jail's network is bound, once" }
      proxy = startProxy(network)
      return networkProperties()
    }

    /**
     * [command] in this jail, reading only [reads] (and the sandbox's own [read]), writing only its
     * directory and [extraWrite], connecting only to [sockets]. Nothing is found in [command]
     * itself: it carries the APK's package and process names, and a path among them would be bound.
     */
    fun wrap(
      command: List<String>,
      reads: Set<File>,
      extraWrite: Set<File> = emptySet(),
      sockets: Set<File> = emptySet(),
      /** Read-only, where the program looks for it: the path inside, to the one here. */
      readAt: Map<File, File> = emptyMap(),
    ): List<String> =
      owner.sandbox.wrap(
        command,
        SandboxPolicy(
          read = owner.read + reads + setOfNotNull(slot),
          write = setOfNotNull(dir, share) + extraWrite,
          network = SandboxPolicy.Network.NONE,
          home = home,
          environment = owner.environment,
          readAt = readAt,
          loopbackPorts = setOfNotNull(relayPort),
          sockets = sockets,
        ),
      )

    override fun close() {
      runCatching { proxy?.close() }
      // What the app wrote there may be links to anywhere: deleted, never followed.
      runCatching { SandboxFiles.deleteTree(dir) }
      // Links to the host's files: deleted, never the files they link.
      slot?.let { runCatching { SandboxFiles.deleteTree(it) } }
      if (!shareAdopted) share?.let { runCatching { SandboxFiles.deleteTree(it) } }
    }
  }

  public companion object {
    private val probedBubblewrap = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** What a JVM needs of an environment and nothing else: `PATH`, the locale and time zone. */
    public fun defaultEnvironment(env: Map<String, String> = System.getenv()): Map<String, String> =
      buildMap {
        put("PATH", env["PATH"] ?: "/usr/local/bin:/usr/bin:/bin")
        env["LANG"]?.let { put("LANG", it) }
        env["TZ"]?.let { put("TZ", it) }
      }
  }
}
