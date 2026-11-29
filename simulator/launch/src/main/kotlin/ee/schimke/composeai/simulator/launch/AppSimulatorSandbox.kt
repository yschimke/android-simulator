package ee.schimke.composeai.simulator.launch

import ee.schimke.composeai.simulator.launch.sandbox.Bubblewrap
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
   * Through the proxy, to [allowHosts] (exactly, or as a suffix after a dot; empty for any public
   * host). The host's own loopback is never reachable, and with [blockPrivateNetworks] (the default
   * here, unlike the desktop's) neither are private, link-local or shared addresses: the server's
   * neighbours and its cloud's metadata service.
   */
  public data class Proxy(
    public val allowHosts: Set<String> = emptySet(),
    public val blockPrivateNetworks: Boolean = true,
    /** Told each host the proxy refused. */
    public val onRefused: (String) -> Unit = {},
  ) : AppSimulatorNetwork()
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
  /** More paths every sandboxed JVM may read, at their own paths. */
  public val read: Set<File> = emptySet(),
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
        } else Bubblewrap.probe(sandbox.binary)
      is Seatbelt -> Seatbelt.probe(sandbox.binary)
      else -> null
    }

  /** [command], the converter writing only [out]'s directory, with no network. */
  internal fun converter(command: List<String>, out: File): List<String> {
    val writable = out.absoluteFile.parentFile
    return sandbox.wrap(
      command,
      SandboxPolicy(read = read, write = setOf(writable), home = writable)
        .withPathsOf(command, System.getenv()),
    )
  }

  /**
   * A simulator's jail: its own work directory, made now, and, with a proxy network, the proxy
   * serving it. [close] ends both.
   */
  internal fun simulator(): Jail = Jail(this)

  internal class Jail(private val owner: AppSimulatorSandbox) : Closeable {
    val dir: File =
      owner.workDir.absoluteFile.also(File::mkdirs).let {
        Files.createTempDirectory(it.toPath(), "sim-").toFile()
      }
    private val home = File(dir, "home").also(File::mkdirs)
    private val tmp = File(dir, "tmp").also(File::mkdirs)
    private val proxy: SandboxProxy? =
      (owner.network as? AppSimulatorNetwork.Proxy)?.let {
        SandboxProxy(
            File(dir, "proxy.sock"),
            allow = it.allowHosts.map(String::lowercase).toSet(),
            onBlocked = it.onRefused,
            blockPrivateNetworks = it.blockPrivateNetworks,
          )
          .start()
      }

    /**
     * Where the sandbox shares the host's loopback (Seatbelt), the one port of it the relay may
     * listen on: fixed now, so the profile can allow it and nothing else there.
     */
    private val relayPort: Int? =
      if (proxy != null && owner.sandbox.sharesHostLoopback) {
        java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { it.localPort }
      } else null

    /** What the simulator JVM is told: its temporary directory, and its proxy's socket. */
    val properties: Map<String, String> = buildMap {
      put("java.io.tmpdir", tmp.path)
      // Java reads user.home from the account's passwd entry, not HOME: the jail's, too.
      put("user.home", home.path)
      proxy?.let { put(SimulatorJvm.PROPERTY_PROXY_SOCKET, it.socket.path) }
      relayPort?.let { put(SimulatorJvm.PROPERTY_PROXY_PORT, "$it") }
    }

    fun wrap(
      command: List<String>,
      extraRead: Set<File>,
      extraWrite: Set<File> = emptySet(),
      sockets: Set<File> = emptySet(),
    ): List<String> =
      owner.sandbox.wrap(
        command,
        SandboxPolicy(
            read = owner.read + extraRead,
            write = setOf(dir) + extraWrite,
            network = SandboxPolicy.Network.NONE,
            home = home,
            loopbackPorts = setOfNotNull(relayPort),
            sockets = sockets,
          )
          .withPathsOf(command, System.getenv()),
      )

    override fun close() {
      runCatching { proxy?.close() }
      // What the app wrote there may be links to anywhere: deleted, never followed.
      runCatching { SandboxFiles.deleteTree(dir) }
    }
  }
}
