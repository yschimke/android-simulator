package ee.schimke.composeai.simulator.launch.sandbox

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * What a sandboxed JVM may touch: the files it may read, the directories it may write, and its
 * network. The rest of the host's file system is not there at all, and the user's home directory
 * least of all: an APK's code runs as ordinary JVM bytecode and could otherwise read `~/.ssh`.
 */
public data class SandboxPolicy(
  /** Read-only, at the same paths inside: the JDK, the jars, the APK, caches. */
  val read: Set<File> = emptySet(),
  /** Read-write, at the same paths inside: the profile, the shell's shared directory. */
  val write: Set<File> = emptySet(),
  val network: Network = Network.NONE,
  /** The working directory inside, and the value of `HOME`. */
  val home: File? = null,
  /**
   * The environment the sandboxed command would inherit, of which only [keepsVariable]'s pass in:
   * the rest (a `GITHUB_TOKEN`, cloud keys) would be the app's to read and send out.
   */
  val environment: Map<String, String> = System.getenv(),
  /**
   * Read-only, at another path inside (key) than outside (value): a cache the shell filled, put
   * where the sandboxed program looks for it. Mounted last, so it may sit inside a writable
   * directory.
   */
  val readAt: Map<File, File> = emptyMap(),
  /**
   * Loopback ports the sandboxed program listens on and connects to itself: the proxy relay's. Only
   * a sandbox that shares the host's loopback ([Sandbox.sharesHostLoopback]) needs them named.
   */
  val loopbackPorts: Set<Int> = emptySet(),
  /**
   * Unix sockets the sandboxed program may connect to (a host's hubs), with nothing else of where
   * they are: bound in read-only by bubblewrap, where connecting needs no more; named to Seatbelt,
   * which otherwise lets a program connect only to sockets in [write].
   */
  val sockets: Set<File> = emptySet(),
  /**
   * Read-write, at another path inside (key) than outside (value): a directory of the sandbox
   * host's own, standing in for one the program was told about by a path from somewhere else (a
   * render daemon's work directory, named by a server on another machine). Bubblewrap only.
   */
  val writeAt: Map<File, File> = emptyMap(),
) {
  /**
   * The pre-[writeAt] constructor, kept for binary compatibility. Its defaults are the primary
   * constructor's, so Kotlin also keeps the old synthetic default-argument bridge.
   */
  @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
  public constructor(
    read: Set<File> = emptySet(),
    write: Set<File> = emptySet(),
    network: Network = Network.NONE,
    home: File? = null,
    environment: Map<String, String> = System.getenv(),
    readAt: Map<File, File> = emptyMap(),
    loopbackPorts: Set<Int> = emptySet(),
    sockets: Set<File> = emptySet(),
  ) : this(read, write, network, home, environment, readAt, loopbackPorts, sockets, emptyMap())

  public enum class Network {
    /** The host's network, as unsandboxed. */
    HOST,
    /** None: a loopback interface of its own, and whatever reaches the shell's proxy socket. */
    NONE,
  }

  /** [read] and [write] plus every absolute path [command] names: its jars, its `-D` paths. */
  public fun withPathsOf(
    command: List<String>,
    env: Map<String, String> = emptyMap(),
  ): SandboxPolicy =
    copy(
      read =
        read +
          pathsIn(command) +
          // An option variable is one string of options, unlike a command's own arguments.
          pathsIn(JVM_OPTION_VARIABLES.mapNotNull { env[it] }.flatMap { it.split(Regex("\\s+")) }),
    )

  public companion object {
    /**
     * Whether the sandbox passes the variable [name] in: what the JVM and the simulator read (the
     * path, the locale and time zone, the user's name, the JVM's option variables, which carry a
     * trust store or proxy settings it needs, and the simulator's own `COMPOSE_PREVIEW_` settings),
     * and nothing else the launching shell had.
     */
    public fun keepsVariable(name: String): Boolean =
      name in KEPT_VARIABLES ||
        name in JVM_OPTION_VARIABLES ||
        name.startsWith("LC_") ||
        name.startsWith("COMPOSE_PREVIEW_")

    private val KEPT_VARIABLES = setOf("PATH", "LANG", "LANGUAGE", "TZ", "USER", "LOGNAME")

    /** The variables the JVM reads options from, whose paths (a trust store) it opens. */
    public val JVM_OPTION_VARIABLES: List<String> =
      listOf("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS")

    /**
     * The existing absolute paths a command line names: whole arguments, `-cp` lists, the values of
     * `-Dkey=value` and `-javaagent:`, split on the path separator. The java binary is followed to
     * its JDK, through symlinks.
     */
    public fun pathsIn(arguments: List<String>): Set<File> {
      val found = linkedSetOf<File>()
      // Each argument whole: `/home/me/My Apps/app.apk` is one path, as ProcessBuilder passes it.
      for (argument in arguments) {
        val value =
          when {
            argument.startsWith("-D") -> argument.substringAfter('=', "")
            argument.startsWith("-javaagent:") -> argument.removePrefix("-javaagent:")
            argument.startsWith("-XX:AOTCache=") -> argument.removePrefix("-XX:AOTCache=")
            argument.startsWith("-XX:SharedArchiveFile=") ->
              argument.removePrefix("-XX:SharedArchiveFile=")
            argument.startsWith("-") -> ""
            else -> argument
          }
        for (part in value.split(File.pathSeparatorChar)) {
          if (!part.startsWith("/")) continue
          val file = File(part)
          if (file.exists()) found += file.absoluteFile
        }
      }
      // The JDK behind the java binary (bin/java → its home), as it really is.
      arguments.firstOrNull()?.let { jdkOf(File(it)) }?.let { found += it }
      return found
    }

    /** The JDK a `java` binary belongs to (`bin/java` → its home), through symlinks; or null. */
    public fun jdkOf(java: File): File? {
      if (!java.isFile) return null
      val home = java.canonicalFile.parentFile?.parentFile ?: return null
      return home.takeIf { File(it, "lib").isDirectory }
    }
  }
}

/** Runs a command inside a sandbox: rewrites its command line. */
public interface Sandbox {
  public val name: String

  /** [command], run under [policy]. */
  public fun wrap(command: List<String>, policy: SandboxPolicy): List<String>

  /**
   * Whether the sandboxed program's loopback is the host's (Seatbelt), not one of its own
   * (bubblewrap's network namespace): its own listening ports must then be fixed in advance and
   * named in [SandboxPolicy.loopbackPorts], so the profile can allow them and nothing else there.
   */
  public val sharesHostLoopback: Boolean
    get() = false

  /** No sandbox: the command as it is (`--sandbox none`). */
  public object None : Sandbox {
    override val name: String = "none"

    override fun wrap(command: List<String>, policy: SandboxPolicy): List<String> = command
  }

  public companion object {
    public val MODES: List<String> = listOf("auto", "bwrap", "seatbelt", "none")

    /** What a launch asked for, and what it got, with why when that is less. */
    public data class Choice(val sandbox: Sandbox, val warning: String? = null)

    /**
     * The sandbox for [mode]: `none`; `bwrap` or `seatbelt`, which must work here or the launch
     * fails; or `auto`, bubblewrap where it works and none, with a warning saying why, where it
     * does not (no `bwrap`, user namespaces turned off, a container that forbids them, or not
     * Linux). `auto` does not pick Seatbelt on macOS until it has been tried there: `--sandbox
     * seatbelt` opts in.
     */
    public fun choose(
      mode: String,
      osName: String = System.getProperty("os.name") ?: "",
      probe: () -> String? = Bubblewrap::probe,
      seatbeltProbe: () -> String? = Seatbelt::probe,
    ): Choice {
      require(mode in MODES) { "--sandbox is ${MODES.joinToString(", ")}, not $mode" }
      if (mode == "none") return Choice(None)
      val mac = osName.startsWith("Mac")
      if (mode == "seatbelt") {
        val problem = if (mac) seatbeltProbe() else "Seatbelt is macOS's, not $osName's"
        check(problem == null) { "--sandbox seatbelt cannot run here: $problem" }
        return Choice(Seatbelt())
      }
      val linux = osName.startsWith("Linux")
      val problem =
        when {
          linux -> probe()
          mode == "bwrap" -> "bubblewrap is Linux's, not $osName's"
          mac -> "no sandbox on macOS by default yet (--sandbox seatbelt tries macOS's, untested)"
          else -> "no sandbox for $osName yet (Linux's bubblewrap only)"
        }
      if (problem == null) return Choice(Bubblewrap())
      check(mode == "auto") { "--sandbox bwrap cannot run here: $problem" }
      return Choice(
        None,
        "running the app unsandboxed: $problem. It can read and write what you can; " +
          "pass --no-sandbox to say that is intended",
      )
    }
  }
}

/**
 * [Sandbox] on bubblewrap (`bwrap`), Flatpak's sandbox: new user, mount, PID, IPC, UTS and network
 * namespaces, a root file system of the system's read-only directories and the policy's paths at
 * their own places, a private `/tmp`, and nothing of the user's home but what the policy names. It
 * dies with its parent, in a session of its own (so it cannot type into the terminal).
 */
public class Bubblewrap(internal val binary: String = "bwrap") : Sandbox {
  override val name: String = "bwrap"

  override fun wrap(command: List<String>, policy: SandboxPolicy): List<String> = buildList {
    add(binary)
    addAll(listOf("--die-with-parent", "--new-session", "--unshare-all"))
    addAll(HARDENING)
    if (policy.network == SandboxPolicy.Network.HOST) add("--share-net")
    addAll(listOf("--proc", "/proc", "--dev", "/dev"))
    // A RAM-backed /tmp, sized: unsized, it is as large as the host's memory.
    addAll(listOf("--size", TMP_BYTES.toString(), "--tmpfs", "/tmp"))
    for (dir in SYSTEM_DIRS) addAll(listOf("--ro-bind-try", dir, dir))
    for (file in SYSTEM_ETC) addAll(listOf("--ro-bind-try", file, file))
    // Parents before children, and a write inside a read-only parent after it, so it stays
    // writable.
    val write = policy.write.map { it.absolutePath }
    // Inside a writable directory, a path stays writable: a read-only bind there would hide it.
    val read =
      (policy.read + policy.sockets)
        .map { it.absolutePath }
        .filterNot(::coveredBySystem)
        .filterNot { path -> write.any { path == it || path.startsWith("$it/") } }
    val mounts =
      (read.map { it to false } + write.map { it to true })
        .distinctBy { it.first }
        .sortedWith(compareBy({ it.first.count { c -> c == '/' } }, { it.first }))
    for ((path, writable) in mounts) {
      addAll(listOf(if (writable) "--bind" else "--ro-bind-try", path, path))
    }
    // Before readAt, which may put a read-only file inside one of these.
    for ((inside, source) in policy.writeAt.toSortedMap(compareBy { it.absolutePath })) {
      addAll(listOf("--bind", source.absolutePath, inside.absolutePath))
    }
    for ((inside, source) in policy.readAt.toSortedMap(compareBy { it.absolutePath })) {
      addAll(listOf("--ro-bind-try", source.absolutePath, inside.absolutePath))
    }
    // Nothing of the launching shell's environment but what the simulator needs.
    add("--clearenv")
    for ((name, value) in policy.environment.toSortedMap()) {
      if (SandboxPolicy.keepsVariable(name)) addAll(listOf("--setenv", name, value))
    }
    policy.home?.let {
      addAll(listOf("--setenv", "HOME", it.absolutePath, "--chdir", it.absolutePath))
    }
    add("--")
    addAll(command)
  }

  private fun coveredBySystem(path: String): Boolean = SYSTEM_DIRS.any {
    path == it || path.startsWith("$it/")
  }

  public companion object {
    /**
     * Always a user namespace of its own (`--unshare-all` alone only tries, and goes on without one
     * where it cannot make it, leaving a root launcher's app as root), with every capability
     * dropped and no nested user namespace: one the app made would give it capabilities again
     * there, the usual way to the kernel's less-trodden code. Needs bubblewrap 0.8 or later, which
     * [probe] checks by using the same options.
     */
    public val HARDENING: List<String> =
      listOf("--unshare-user", "--disable-userns", "--assert-userns-disabled", "--cap-drop", "ALL")

    /** The size of the jail's `/tmp`, in bytes. */
    public const val TMP_BYTES: Long = 256L * 1024 * 1024

    /** The system's software, read-only: the JDK and the libraries the simulator loads. */
    public val SYSTEM_DIRS: List<String> =
      listOf("/usr", "/bin", "/sbin", "/lib", "/lib64", "/lib32", "/nix")

    /**
     * What a JVM reads from `/etc`: the time zone, name resolution, fonts, certificates, and a
     * distribution JDK's own configuration (`/usr/lib/jvm/…/conf` links into `/etc/java-*`). Not
     * the rest of it.
     */
    public val SYSTEM_ETC: List<String> =
      listOf(
        "/etc/localtime",
        "/etc/timezone",
        "/etc/hosts",
        "/etc/nsswitch.conf",
        "/etc/resolv.conf",
        "/etc/passwd",
        "/etc/group",
        "/etc/fonts",
        "/etc/ssl",
        "/etc/ca-certificates",
        "/etc/pki",
        "/etc/alternatives",
      ) +
        (File("/etc").listFiles { f -> f.name.startsWith("java") }?.map { it.path } ?: emptyList())

    /**
     * Null when bubblewrap runs here; otherwise why not, in a few words. Runs `true` in the same
     * namespaces a launch uses, which is what fails where user namespaces are off or a container
     * forbids them.
     */
    public fun probe(binary: String = "bwrap"): String? {
      val process =
        try {
          ProcessBuilder(
              listOf(binary, "--ro-bind", "/", "/", "--unshare-all") +
                HARDENING +
                listOf("--die-with-parent", "true"),
            )
            .redirectErrorStream(true)
            .start()
        } catch (_: java.io.IOException) {
          return "bubblewrap (bwrap) is not installed"
        }
      if (!process.waitFor(PROBE_TIMEOUT_S, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        return "bubblewrap did not start in ${PROBE_TIMEOUT_S}s"
      }
      if (process.exitValue() == 0) return null
      val said = process.inputStream.bufferedReader().readText().trim().lineSequence().lastOrNull()
      return "bubblewrap cannot make its namespaces here" + (said?.let { " ($it)" } ?: "")
    }

    private const val PROBE_TIMEOUT_S = 10L
  }
}
