package ee.schimke.composeai.cli.simulator.aglose

import kotlin.time.Duration.Companion.seconds

/**
 * What the plugin [id] of ours answers to [command]. apksim runs it on the app's main thread, so
 * one that takes longer than that may wait answers `{"later":ID}` until it is done; [late] says
 * what may be wrong when it never is.
 */
internal fun AgloseApp.plugin(id: String, command: String, late: String? = null): String {
  var answer = command("plugin $id $command")
  val until = System.nanoTime() + PATIENCE.inWholeNanoseconds
  while (true) {
    val later = LATER.matchEntire(answer)?.groupValues?.get(1) ?: return answer
    if (System.nanoTime() > until) {
      throw AgloseCommandFailed(
        "${command.substringBefore(' ')}: no answer after $PATIENCE" +
          late?.let { "; $it" }.orEmpty(),
      )
    }
    Thread.sleep(POLL_MS)
    answer = command("plugin $id later $later")
  }
}

private val LATER = Regex("""\{"later":(\d+)}""")
private val PATIENCE = 30.seconds
private const val POLL_MS = 30L
