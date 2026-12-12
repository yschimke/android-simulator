package ee.schimke.composeai.simulator.scenario

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The thread stacks of the simulator JVMs this process started, written when a scenario step fails:
 * where a hang is stuck (a JavaScript engine that never returns, a lock nobody releases) without
 * having to catch it again. Each JVM's Java threads come from `jcmd Thread.print`, with their
 * locks; their native frames from `gdb`, where it is installed and may attach. Either failing says
 * why in the file instead.
 *
 * `jcmd` attaches through `/tmp`, so a simulator in a sandbox of its own (bubblewrap's private
 * `/tmp` and process ids) is out of its reach; the file says so.
 */
object SimulatorThreads {
  private const val TOOL_TIMEOUT_SECONDS = 60L

  /**
   * Writes every simulator JVM's threads to [file], their native frames too unless [nativeStacks]
   * is false; false when there was no JVM to dump.
   */
  fun dump(
    file: File,
    processes: List<ProcessHandle> = javaDescendants(),
    nativeStacks: Boolean = true,
  ): Boolean {
    if (processes.isEmpty()) return false
    file.parentFile?.mkdirs()
    file.writeText("")
    for (process in processes) {
      val pid = process.pid()
      val java = process.info().command().orElse("java")
      file.appendText("===== pid $pid: ${process.info().commandLine().orElse(java).take(400)}\n\n")
      file.appendText("----- Java threads (jcmd $pid Thread.print -l -e)\n")
      run(file, listOf(jcmd(java), pid.toString(), "Thread.print", "-l", "-e"))
      if (!nativeStacks) continue
      val gdb = onPath("gdb")
      if (gdb == null) {
        file.appendText("\n----- native threads: no gdb on PATH\n\n")
        continue
      }
      file.appendText("\n----- native threads (gdb -p $pid: thread apply all bt)\n")
      run(
        file,
        listOf(
          gdb,
          "-p",
          pid.toString(),
          "-batch",
          "-nx",
          // The JVM's own signals (safepoints, implicit null checks) are not stops.
          "-ex",
          "handle SIGSEGV SIGBUS SIGILL SIGFPE nostop noprint pass",
          "-ex",
          "thread apply all bt",
        ),
      )
      file.appendText("\n")
    }
    return true
  }

  /** The Java processes this one started, at any depth: the simulators and their helpers. */
  fun javaDescendants(): List<ProcessHandle> =
    ProcessHandle.current()
      .descendants()
      .filter { it.isAlive }
      .filter { handle -> handle.info().command().map { File(it).name == "java" }.orElse(false) }
      .toList()

  /** The `jcmd` beside the JVM's own `java`, as its version must match; else the one on PATH. */
  private fun jcmd(java: String): String =
    File(File(java).parentFile ?: File("."), "jcmd").takeIf { it.canExecute() }?.path
      ?: onPath("jcmd")
      ?: "jcmd"

  private fun onPath(tool: String): String? =
    System.getenv("PATH")
      ?.split(File.pathSeparator)
      ?.map { File(it, tool) }
      ?.firstOrNull { it.canExecute() }
      ?.path

  /** Runs [command], its output appended to [file]; a failure or a timeout is noted there too. */
  private fun run(file: File, command: List<String>) {
    try {
      val builder =
        ProcessBuilder(command)
          .redirectErrorStream(true)
          .redirectOutput(ProcessBuilder.Redirect.appendTo(file))
      // The tools' own libraries, not those this JVM's launcher chose for itself (a Nix-wrapped
      // Java's glibc stops the system's gdb from starting).
      builder.environment().keys.removeAll(setOf("LD_LIBRARY_PATH", "LD_PRELOAD"))
      val process = builder.start()
      if (!process.waitFor(TOOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        file.appendText("(${command.first()} gave no answer in ${TOOL_TIMEOUT_SECONDS}s)\n")
      } else if (process.exitValue() != 0) {
        file.appendText("(${command.first()} exited ${process.exitValue()})\n")
      }
    } catch (e: Exception) {
      file.appendText("(cannot run ${command.first()}: $e)\n")
    }
  }
}
