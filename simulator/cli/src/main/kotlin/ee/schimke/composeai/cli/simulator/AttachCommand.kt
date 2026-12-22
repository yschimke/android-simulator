package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.cli.simulator.LocalShare.Companion.send
import java.io.InputStream
import java.io.PrintStream
import java.nio.channels.Channels
import kotlin.concurrent.thread
import kotlin.system.exitProcess
import kotlinx.serialization.json.JsonArray

/**
 * `android-simulator attach [<name|pid>]`: joins a simulator someone else launched on this machine
 * ([LocalShare]) and speaks its control channel here, beside whoever has it open. Commands on
 * stdin, replies and events on stdout, as `--control stdio`; the end of stdin leaves the session
 * running.
 */
internal class AttachCommand(private val args: List<String>) {

  fun run() {
    if ("--help" in args || "-h" in args) {
      println(USAGE)
      return
    }
    if ("--list" in args) {
      println(JsonArray(LocalShare.running().map { it.json() }).toString())
      return
    }
    val name = args.flagValue("--name")
    val wanted = args.filterIndexed { i, a ->
      !a.startsWith("--") && args.getOrNull(i - 1) != "--name"
    }
    if (wanted.size > 1) fail("attach takes one session, not ${wanted.joinToString(" ")}")
    val session = pick(LocalShare.running(), wanted.firstOrNull()).getOrElse { fail(it.message!!) }
    exitProcess(bridge(session, name ?: LocalShare.AGENT, System.`in`, System.out))
  }

  private fun fail(message: String): Nothing {
    System.err.println("android-simulator attach: $message")
    exitProcess(1)
  }

  companion object {
    /** The session [wanted] names, by pid or name; the only one running when it names none. */
    fun pick(running: List<LocalShare.Running>, wanted: String?): Result<LocalShare.Running> {
      val named =
        if (wanted == null) running
        else running.filter { "${it.pid}" == wanted || it.name.equals(wanted, ignoreCase = true) }
      if (named.size == 1) return Result.success(named.single())
      val list = running.joinToString { "${it.name} (${it.pid})" }
      return Result.failure(
        IllegalArgumentException(
          when {
            running.isEmpty() ->
              "no simulator with a control channel is running here; one is launched with " +
                "--desktop or --control stdio, by an IDE, or with android-simulator start"
            named.isEmpty() -> "no session $wanted; running: $list"
            else -> "name one session by its pid: $list"
          },
        ),
      )
    }

    /** [session]'s channel over [input] and [output] until either ends. */
    fun bridge(
      session: LocalShare.Running,
      name: String,
      input: InputStream,
      output: PrintStream,
    ): Int {
      val channel =
        try {
          LocalShare.connect(session.pid, name)
        } catch (e: java.io.IOException) {
          System.err.println(
            "android-simulator attach: could not join ${session.name}: ${e.message}",
          )
          return 1
        }
      System.err.println("[attach] joined ${session.name} (${session.pid})")
      thread(name = "attach-in", isDaemon = true) {
        runCatching {
          val buffer = ByteArray(8192)
          while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            channel.send(buffer.copyOf(n))
          }
        }
        // Lets what is on its way out arrive before the session sees this client go.
        runCatching { channel.shutdownOutput() }
      }
      runCatching {
        Channels.newInputStream(channel).bufferedReader(Charsets.UTF_8).forEachLine {
          output.println(it)
          output.flush()
        }
      }
      System.err.println("[attach] left ${session.name}")
      return 0
    }

    val USAGE =
      """
      Usage: android-simulator attach [<name|pid>] [--name <what to call you>]
             android-simulator attach --list

      Joins a simulator already running on this machine, in an IDE, a --desktop window, a
      `start` session or another agent's hands, and drives it beside whoever has it open:
      control-channel commands on stdin, replies and events on stdout, as --control stdio.
      What the others do arrives as `input` events, and they are told what you do. The end of
      stdin, or {"cmd":"quit"}, leaves the session running.

      With no name it joins the only session there is. --list prints them as JSON. A launch with
      ANDROID_SIMULATOR_SHARE=0 cannot be joined. For a session on a server, see
      `android-simulator remote attach`.
      """
        .trimIndent()
  }
}
