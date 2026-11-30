package ee.schimke.composeai.simulator.launch.sandbox

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * [Sandbox] on macOS's Seatbelt (`sandbox-exec`), the sandbox under the App Sandbox and Chrome's
 * renderers on macOS: a profile that denies everything, then allows the system's software, the
 * policy's paths, and the network the policy names. Opt-in (`--sandbox seatbelt`) and not yet run
 * on a Mac: [profile] is what the tests check.
 *
 * Where it differs from [Bubblewrap]:
 * - It only filters. Paths stay where they are, so [SandboxPolicy.readAt] becomes a symbolic link
 *   from the inside path to the cache, made in the sandbox before the command starts. The cache is
 *   readable and nothing in the profile lets the program write to it.
 * - There is no network namespace. With [SandboxPolicy.Network.NONE], the program may reach Unix
 *   sockets in its writable directories (the shell's proxy) and only the loopback ports in
 *   [SandboxPolicy.loopbackPorts] (its proxy relay), not the host's other loopback services or
 *   anything off the machine.
 * - There is no private `/tmp`. The program's `java.io.tmpdir` must be one of its writable
 *   directories, as `--desktop` makes it.
 * - It can see the metadata of the directories above each path it may read (their names, not their
 *   other entries), which resolving a path needs.
 */
public class Seatbelt(internal val binary: String = "/usr/bin/sandbox-exec") : Sandbox {
  override val name: String = "seatbelt"

  override val sharesHostLoopback: Boolean
    get() = true

  override fun wrap(command: List<String>, policy: SandboxPolicy): List<String> = buildList {
    // A symbolic link could stand in for a writable directory too, but nothing on macOS needs one.
    require(policy.writeAt.isEmpty()) { "Seatbelt does not support SandboxPolicy.writeAt" }
    addAll(listOf(binary, "-p", profile(policy)))
    // sandbox-exec keeps the environment: env -i starts the command with only what it may see.
    add("/usr/bin/env")
    add("-i")
    for ((name, value) in policy.environment.toSortedMap()) {
      if (SandboxPolicy.keepsVariable(name)) add("$name=$value")
    }
    policy.home?.let { add("HOME=${it.absolutePath}") }
    val prelude = prelude(policy)
    if (prelude.isEmpty()) {
      addAll(command)
    } else {
      // `exec "$@"`: the command's own arguments as they are, after the prelude.
      addAll(listOf("/bin/sh", "-c", "${prelude}exec \"\$@\"", "sh"))
      addAll(command)
    }
  }

  /** Shell commands run in the sandbox before [policy]'s command: links for readAt, the chdir. */
  private fun prelude(policy: SandboxPolicy): String = buildString {
    for ((inside, source) in policy.readAt.toSortedMap(compareBy { it.absolutePath })) {
      val link = quote(inside.absolutePath)
      append("mkdir -p ${quote(inside.absoluteFile.parent)} && ")
      append("rm -rf $link && ln -s ${quote(source.absolutePath)} $link && ")
    }
    policy.home?.let { append("cd ${quote(it.absolutePath)} && ") }
  }

  public companion object {
    /** The system's software and what a JVM reads of the rest of the system, read-only. */
    public val SYSTEM_READ: List<String> =
      listOf(
        "/usr",
        "/bin",
        "/sbin",
        "/System",
        "/Library/Java",
        "/Library/Frameworks",
        "/Library/Preferences/Logging",
        "/opt/homebrew",
        "/private/etc",
        "/private/var/db/timezone",
        "/private/var/db/dyld",
        "/dev",
      )

    /** Devices the JVM writes: none of them reach outside it. */
    public val DEVICE_WRITE: List<String> =
      listOf("/dev/null", "/dev/zero", "/dev/tty", "/dev/dtracehelper")

    /**
     * The system services the JVM looks up: users and groups, notifications, logging, the trust
     * store and fonts. Not LaunchServices or the pasteboard, which open apps and reach the user's
     * clipboard.
     */
    public val MACH_SERVICES: List<String> =
      listOf(
        "com.apple.system.opendirectoryd.libinfo",
        "com.apple.system.opendirectoryd.membership",
        "com.apple.system.notification_center",
        "com.apple.system.logger",
        "com.apple.logd",
        "com.apple.diagnosticd",
        "com.apple.SecurityServer",
        "com.apple.trustd",
        "com.apple.trustd.agent",
        "com.apple.ocspd",
        "com.apple.FontObjectsServer",
        "com.apple.fonts",
        "com.apple.cfprefsd.daemon",
        "com.apple.cfprefsd.agent",
      )

    /**
     * The Seatbelt profile (SBPL) for [policy]. Each path appears as given and, where it differs,
     * as its real path: Seatbelt matches the real one, and `/tmp` and `/var` are links to
     * `/private`.
     */
    public fun profile(policy: SandboxPolicy): String = buildString {
      appendLine("(version 1)")
      appendLine("(deny default)")
      appendLine("(allow process-fork)")
      appendLine("(allow process-exec)")
      appendLine("(allow process-info* (target same-sandbox))")
      appendLine("(allow signal (target same-sandbox))")
      appendLine("(allow sysctl-read)")
      appendLine("(allow ipc-posix-shm)")
      appendLine("(allow ipc-posix-sem)")
      appendLine("(allow mach-lookup")
      for (service in MACH_SERVICES) appendLine("  (global-name ${string(service)})")
      appendLine(")")
      val read = SYSTEM_READ.map(::File) + policy.read + policy.readAt.values + policy.sockets
      val write = policy.write.toList()
      appendLine("(allow file-read*")
      for (path in paths(read + write)) appendLine("  (subpath ${string(path)})")
      appendLine(")")
      appendLine("(allow file-read* file-write*")
      for (path in paths(write)) appendLine("  (subpath ${string(path)})")
      for (device in DEVICE_WRITE) appendLine("  (literal ${string(device)})")
      appendLine(")")
      // Resolving a path stats every directory above it: their own metadata, not their entries.
      val above = paths(read + write).flatMap(::ancestors).toSortedSet()
      if (above.isNotEmpty()) {
        appendLine("(allow file-read-metadata")
        for (dir in above) appendLine("  (literal ${string(dir)})")
        appendLine(")")
      }
      when (policy.network) {
        SandboxPolicy.Network.HOST -> appendLine("(allow network*)")
        SandboxPolicy.Network.NONE -> {
          // The shell's proxy, a Unix socket in a writable directory, and the relay's own port.
          appendLine("(allow network-outbound")
          for (path in paths(write)) {
            appendLine("  (remote unix-socket (subpath ${string(path)}))")
          }
          for (path in paths(policy.sockets)) {
            appendLine("  (remote unix-socket (literal ${string(path)}))")
          }
          for (port in policy.loopbackPorts.sorted()) {
            appendLine("  (remote ip ${string("localhost:$port")})")
          }
          appendLine(")")
          if (policy.loopbackPorts.isNotEmpty()) {
            appendLine("(allow network-bind network-inbound")
            for (port in policy.loopbackPorts.sorted()) {
              appendLine("  (local ip ${string("localhost:$port")})")
            }
            appendLine(")")
          }
        }
      }
    }

    /** Each file's absolute path, and its real path where that differs. */
    private fun paths(files: Collection<File>): List<String> =
      files
        .flatMap { file ->
          val absolute = file.absoluteFile.normalize().path
          val real = runCatching { file.canonicalPath }.getOrNull()
          listOfNotNull(absolute, real?.takeIf { it != absolute })
        }
        .distinct()
        .sorted()

    private fun ancestors(path: String): List<String> {
      val out = mutableListOf<String>()
      var parent = File(path).parentFile
      while (parent != null) {
        out += parent.path
        parent = parent.parentFile
      }
      return out
    }

    /** An SBPL string literal. */
    public fun string(value: String): String =
      "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    /** A POSIX shell word. */
    public fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /** Null when `sandbox-exec` runs a profile here; otherwise why not. */
    public fun probe(binary: String = "/usr/bin/sandbox-exec"): String? {
      val process =
        try {
          ProcessBuilder(binary, "-p", "(version 1)(allow default)", "/usr/bin/true")
            .redirectErrorStream(true)
            .start()
        } catch (_: java.io.IOException) {
          return "sandbox-exec is not there"
        }
      if (!process.waitFor(PROBE_TIMEOUT_S, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        return "sandbox-exec did not finish in ${PROBE_TIMEOUT_S}s"
      }
      if (process.exitValue() == 0) return null
      val said = process.inputStream.bufferedReader().readText().trim().lineSequence().lastOrNull()
      return "sandbox-exec cannot apply a profile here" + (said?.let { " ($it)" } ?: "")
    }

    private const val PROBE_TIMEOUT_S = 10L
  }
}
