package ee.schimke.composeai.simulator.launch

import java.io.File

/**
 * Why a simulator JVM ended, in words a person can act on: "the simulator exited (exit 137)" says
 * nothing, while "killed by the system's out-of-memory killer" says the app needs more memory.
 *
 * A JVM that throws prints its stack trace to stderr, which the host keeps; one ended by a signal
 * prints nothing at all, so the exit status and the kernel's out-of-memory counters are the only
 * evidence. Those counters ([OomCounters]) are read when the JVM starts and again when it ends: a
 * `SIGKILL` while they rose is the out-of-memory killer's (or a cgroup's memory limit's).
 */
public data class ProcessDeath(
  /** The exit status as the parent saw it; 128 + n for a JVM (or its jail) ended by signal n. */
  val exitCode: Int,
  /** The signal that ended it, by name (`SIGKILL`), or null for an ordinary exit. */
  val signal: String?,
  /**
   * Whether it threw `OutOfMemoryError`, or was `SIGKILL`ed while the host's out-of-memory kill
   * count rose: likely, not certain, since that count is shared with every other process.
   */
  val outOfMemory: Boolean,
  /** One sentence for whoever watches the session: no host paths. */
  val reason: String,
) {
  public companion object {
    /**
     * Describe an exit of [exitCode], with the out-of-memory counters from when it started
     * ([before]) and now ([after]), and the last lines it wrote to stderr. Pure, for tests.
     */
    public fun describe(
      exitCode: Int,
      before: OomCounters?,
      after: OomCounters?,
      stderrTail: List<String> = emptyList(),
    ): ProcessDeath {
      val signal =
        if (exitCode > 128) SIGNALS[exitCode - 128] ?: "signal ${exitCode - 128}" else null
      val oomKilled =
        signal == "SIGKILL" && before != null && after != null && after.killedSince(before)
      // Any OutOfMemoryError is out of memory, but only heap exhaustion wants a larger heap:
      // metaspace, direct buffers or native threads can get less room from a larger -Xmx.
      val oomLine = stderrTail.firstOrNull { OOM_ERROR in it }
      val heapExhausted = oomLine != null && HEAP_MESSAGES.any { it in oomLine }
      val reason =
        when {
          // The counters are the host's (or the runner cgroup's), shared with every other
          // process: a rise while this JVM ran is strong evidence, not proof, that it was the one
          // killed. Say so.
          oomKilled ->
            "the simulator most likely ran out of memory: it was killed (SIGKILL, exit " +
              "$exitCode) while the system's out-of-memory killer was ending processes on this host."
          heapExhausted ->
            "the simulator ran out of Java heap (OutOfMemoryError, exit $exitCode). The app " +
              "needs a larger heap."
          oomLine != null ->
            "the simulator ran out of memory, but not heap: no larger heap helps " +
              "(${oomError(oomLine)}, exit $exitCode)."
          signal == "SIGKILL" ->
            "the simulator was killed (SIGKILL, exit $exitCode) with no error of its own: " +
              "most often the system ending it for memory."
          signal == "SIGSEGV" || signal == "SIGABRT" || signal == "SIGBUS" ->
            "the simulator crashed in native code ($signal, exit $exitCode)."
          signal != null -> "the simulator was ended by $signal (exit $exitCode)."
          exitCode == 0 -> "the simulator exited."
          else -> "the simulator exited with status $exitCode."
        }
      return ProcessDeath(exitCode, signal, oomKilled || oomLine != null, reason)
    }

    private const val OOM_ERROR = "java.lang.OutOfMemoryError"

    /** The messages of an `OutOfMemoryError` that a larger heap answers. */
    private val HEAP_MESSAGES = listOf("Java heap space", "GC overhead limit exceeded")

    /** `OutOfMemoryError: Metaspace` from a stack trace's line, bounded. */
    private fun oomError(line: String): String = line.substringAfter("java.lang.").trim().take(120)

    private val SIGNALS =
      mapOf(
        1 to "SIGHUP",
        2 to "SIGINT",
        3 to "SIGQUIT",
        4 to "SIGILL",
        6 to "SIGABRT",
        7 to "SIGBUS",
        8 to "SIGFPE",
        9 to "SIGKILL",
        11 to "SIGSEGV",
        13 to "SIGPIPE",
        15 to "SIGTERM",
        24 to "SIGXCPU",
        25 to "SIGXFSZ",
        31 to "SIGSYS",
      )
  }
}

/**
 * The kernel's out-of-memory kill counts: the machine's (`/proc/vmstat`'s `oom_kill`) and this
 * process's cgroup's (cgroup v2 `memory.events`' `oom_kill`, which a memory limit such as systemd's
 * `MemoryMax=` raises). A child stays in its parent's cgroup unless moved, so this process's cgroup
 * is its simulators'. Either may be null where it cannot be read (not Linux, an older kernel).
 */
public data class OomCounters(val machine: Long?, val cgroup: Long?) {
  /** Whether either count rose since [earlier]. */
  public fun killedSince(earlier: OomCounters): Boolean =
    rose(earlier.machine, machine) || rose(earlier.cgroup, cgroup)

  public companion object {
    /** Read now; both null off Linux. */
    public fun read(proc: File = File("/proc"), sys: File = File("/sys/fs/cgroup")): OomCounters =
      OomCounters(
        machine = runCatching { field(File(proc, "vmstat").readText(), "oom_kill") }.getOrNull(),
        cgroup = runCatching {
            val path = cgroupPath(File(proc, "self/cgroup").readText()) ?: return@runCatching null
            field(File(sys, path.trimStart('/') + "/memory.events").readText(), "oom_kill")
          }
            .getOrNull(),
      )

    /** `name value` lines' [name], as `/proc/vmstat` and `memory.events` write them. */
    internal fun field(text: String, name: String): Long? =
      text.lineSequence().firstNotNullOfOrNull { line ->
        val parts = line.trim().split(' ')
        if (parts.size == 2 && parts[0] == name) parts[1].toLongOrNull() else null
      }

    /** The cgroup v2 path in `/proc/self/cgroup` (`0::/system.slice/x.service`), or null. */
    internal fun cgroupPath(text: String): String? =
      text.lineSequence().firstOrNull { it.startsWith("0::") }?.removePrefix("0::")?.trim()

    private fun rose(before: Long?, after: Long?) =
      before != null && after != null && after > before
  }
}
