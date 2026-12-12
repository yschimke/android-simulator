package ee.schimke.composeai.simulator.service

import ee.schimke.composeai.simulator.launch.sandbox.HostApprovals
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * `SIM_EGRESS_GRANTS`: the hosts operators allowed in sessions (`hosts allow`, for an app with
 * `hostApproval`), each session's in a file of its own, that the egress proxy lets through besides
 * `SIM_EGRESS_HOSTS`.
 *
 * Only the service writes here, outside every runner's guest and jail, and it writes a host before
 * telling the session's runner, so the egress proxy never takes a runner's word for what was
 * allowed: an app that escapes its jail and its guest reaches only the egress list and what an
 * operator allowed in a live session. That is every live session's on the same egress proxy, not
 * only its own, since the egress proxy cannot tell sessions apart. A session's file goes when the
 * session ends, and a file not written for [ttlMillis] is ignored, so a server that died leaves
 * nothing open.
 */
class SimulatorEgressGrants(
  val dir: File,
  private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
  private val clock: () -> Long = System::currentTimeMillis,
) {
  private fun fileOf(sessionId: String): File {
    require(SESSION.matches(sessionId)) { "not a session id: $sessionId" }
    return File(dir, "$sessionId$SUFFIX")
  }

  private fun read(file: File): Set<String> = runCatching {
    file.readLines()
  }
    .getOrDefault(emptyList())
    .map(String::trim)
    .filter { it.isNotEmpty() && it.length <= 253 && HostApprovals.HOST.matches(it) }
    .toSet()

  /** [sessionId]'s allowed hosts. */
  fun of(sessionId: String): Set<String> = read(fileOf(sessionId))

  /** Records [hosts] as allowed for [sessionId] (lower case, as a grant covers its subdomains). */
  @Synchronized
  fun allow(sessionId: String, hosts: Collection<String>) {
    val names = hosts.map { it.trim().lowercase().trimEnd('.') }
    names
      .firstOrNull { it.length > 253 || !HostApprovals.HOST.matches(it) }
      ?.let { throw IllegalArgumentException("the egress proxy takes host names, not '$it'") }
    write(sessionId, of(sessionId) + names)
  }

  /** No longer allows [hosts] for [sessionId]. */
  @Synchronized
  fun revoke(sessionId: String, hosts: Collection<String>) {
    val names = hosts.map { it.trim().lowercase().trimEnd('.') }.toSet()
    val now = of(sessionId)
    if (now.none { it in names }) return
    write(sessionId, now - names)
  }

  /** [sessionId] ended: nothing it allowed stays open. */
  @Synchronized
  fun end(sessionId: String) {
    runCatching { fileOf(sessionId).delete() }
  }

  /** Every session's file gone: at the service's start, no session is live. */
  @Synchronized
  fun clear() {
    dir.listFiles { f -> f.name.endsWith(SUFFIX) }?.forEach { runCatching { it.delete() } }
  }

  private fun write(sessionId: String, hosts: Set<String>) {
    val file = fileOf(sessionId)
    if (hosts.isEmpty()) {
      file.delete()
      return
    }
    ensureDir()
    val tmp = File(dir, ".${file.name}.tmp")
    tmp.writeText(hosts.sorted().joinToString("\n", postfix = "\n"))
    runCatching {
      Files.setPosixFilePermissions(tmp.toPath(), PosixFilePermissions.fromString("rw-r-----"))
    }
    Files.move(
      tmp.toPath(),
      file.toPath(),
      StandardCopyOption.REPLACE_EXISTING,
      StandardCopyOption.ATOMIC_MOVE,
    )
  }

  private fun ensureDir() {
    if (dir.isDirectory) return
    dir.mkdirs()
    // Read by the egress proxy's group, written by the service alone.
    runCatching {
      Files.setPosixFilePermissions(dir.toPath(), PosixFilePermissions.fromString("rwxr-x---"))
    }
  }

  /**
   * The egress proxy's side: every host a live session allowed, from files written in the last
   * [ttlMillis].
   */
  fun all(): Set<String> {
    val now = clock()
    return dir
      .listFiles { f -> f.isFile && f.name.endsWith(SUFFIX) }
      .orEmpty()
      .filter { now - it.lastModified() <= ttlMillis }
      .flatMap(::read)
      .toSet()
  }

  companion object {
    /** A day: longer than a session lives awake, and a hibernated one asks again when it wakes. */
    const val DEFAULT_TTL_MILLIS: Long = 24 * 60 * 60 * 1000L
    private const val SUFFIX = ".hosts"
    private val SESSION = Regex("[A-Za-z0-9_-]{1,128}")

    /** `SIM_EGRESS_GRANTS`, an absolute directory, or null. */
    fun fromEnv(env: Map<String, String> = System.getenv()): SimulatorEgressGrants? =
      env["SIM_EGRESS_GRANTS"]
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let {
          require(it.startsWith("/")) { "SIM_EGRESS_GRANTS is an absolute directory" }
          SimulatorEgressGrants(File(it))
        }
  }
}
