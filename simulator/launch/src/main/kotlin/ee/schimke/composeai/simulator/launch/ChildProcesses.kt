package ee.schimke.composeai.simulator.launch

import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Starts the processes that must last longer than the thread that asks for them. A jail is told to
 * die with its parent (`bwrap --die-with-parent`), and to Linux that is the thread that forked it:
 * one of a pool that has nothing to do for a minute would take a running session with it. These
 * have a parent that ends with this JVM.
 */
internal object ChildProcesses {
  private val parent = Executors.newSingleThreadExecutor { r ->
    Thread(r, "simulator-parent").apply { isDaemon = true }
  }

  fun start(builder: ProcessBuilder): Process {
    // In a task that keeps what it throws: a thread that dies of it would be this same fault.
    val started: Future<Process> = parent.submit<Process> { builder.start() }
    var interrupted = false
    try {
      while (true) {
        try {
          return started.get()
        } catch (_: InterruptedException) {
          // It starts regardless, and whoever asked has to be given it to end it.
          interrupted = true
        } catch (e: ExecutionException) {
          throw e.cause ?: e
        }
      }
    } finally {
      if (interrupted) Thread.currentThread().interrupt()
    }
  }
}
