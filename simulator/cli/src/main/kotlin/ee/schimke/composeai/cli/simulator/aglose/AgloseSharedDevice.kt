package ee.schimke.composeai.cli.simulator.aglose

import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CompletableFuture
import kotlin.concurrent.thread

/**
 * Several apps on one of apksim's devices: `apksim os --headless`, an instance for each app behind
 * one control port. That port answers as an instance's does, for the app in front, so the client
 * drives it as it is: only the command that starts it differs ([process]).
 *
 * The client we are built with has none of this. A later one (`ApksimLaunch.beside`) does, and can
 * take the place of [process] and [follow].
 */
internal class AgloseSharedDevice(private val beside: List<File>) : AgloseInstalled {
  private lateinit var device: AgloseApp
  private lateinit var token: File
  private val port = CompletableFuture<Int>()
  @Volatile private var lastExit: AgloseApp.Exit? = null

  /**
   * The client's [arguments] for one app, `LAUNCHER OPTIONS... CONTROL... APK`, for all of them.
   */
  fun process(arguments: List<String>, folder: File): ProcessBuilder {
    token = File(folder, "token")
    val options = arguments.subList(1, arguments.size - OWN)
    val own = arguments.takeLast(OWN)
    check(own.first() == "--control") { "not the client's own arguments: $own" }
    return ProcessBuilder(
      listOf(arguments.first(), "os", "--headless", "--open") +
        own +
        beside.map { it.absolutePath } +
        "--" +
        options,
    )
  }

  /** A line that the device printed: its own, or an app's after the app's name. */
  fun heard(line: String) {
    PORT.matchEntire(line)?.let { port.complete(it.groupValues[1].toInt()) }
    EXIT.matchEntire(line)?.let {
      // Read only at the first app's end: another's may not come between the two.
      if (it.groupValues[1] == first) {
        lastExit = AgloseApp.Exit(it.groupValues[2].toInt(), it.groupValues[3])
      }
    }
  }

  /** The first app's name, once the device runs. */
  @Volatile private var first: String? = null

  fun started(on: AgloseApp): AgloseApp {
    device = on
    first = state().first().name
    val exit = CompletableFuture<AgloseApp.Exit>()
    on.exit.thenAccept(exit::complete)
    follow { apps ->
      if (apps.first().status == STOPPED) {
        exit.complete(lastExit ?: AgloseApp.Exit(0, "the app ended"))
      }
    }
    return object : AgloseApp by on {
      override val exit = exit
      override val installed = this@AgloseSharedDevice
    }
  }

  override fun state(): List<AgloseInstalled.State> = AgloseInstalled.parse(device.command("state"))

  override fun follow(listener: (List<AgloseInstalled.State>) -> Unit) {
    val socket = Socket(InetAddress.getLoopbackAddress(), port.get())
    val lines = socket.getInputStream().bufferedReader()
    socket.getOutputStream().write("auth ${token.readText().trim()}\nwatch\n".toByteArray())
    if (lines.readLine() != "ok") throw IOException("the device refused its own token")
    thread(isDaemon = true, name = "aglose-apps") {
      socket.use {
        // An empty line is only the device looking whether anybody listens.
        runCatching {
          lines.forEachLine { if (it.isNotEmpty()) listener(AgloseInstalled.parse(it)) }
        }
      }
    }
  }

  override fun app(name: String): AgloseApp =
    object : AgloseApp by device {
      override fun command(line: String): String = asked(name, line)

      override fun shell(command: List<String>): String {
        val line = command.joinToString(" ") { "'${it.replace("'", "'\\''")}'" }
        val encoded = Base64.getEncoder().encodeToString(line.toByteArray())
        val words = command("tabshell full $encoded").split(' ', limit = 3) // ok STATUS OUTPUT
        val printed = String(Base64.getDecoder().decode(words.getOrElse(2) { "" })).trim()
        if (words[1] != "0") {
          throw AgloseCommandFailed("apksim: ${command.first()} exit ${words[1]}: $printed")
        }
        return printed
      }

      override fun info(): AgloseApp.Info = info(command("info"))

      override fun screenshot(): ByteArray {
        val file = File.createTempFile("aglose-shot-", ".png")
        return try {
          command("shot $file")
          file.readBytes()
        } finally {
          file.delete()
        }
      }

      override val installed = this@AgloseSharedDevice
    }

  /** `app NAME checked LINE`: the app's own word on whether it failed. */
  private fun asked(name: String, line: String): String {
    val answer = device.command("app $name checked $line")
    return when {
      answer.startsWith("ok ") -> answer.removePrefix("ok ")
      else ->
        throw AgloseCommandFailed(
          "apksim: ${answer.removePrefix("failed ").removePrefix("error: ")}",
        )
    }
  }

  companion object {
    /** `--control auto --control-token-file FILE APK`. */
    private const val OWN = 5
    private const val STOPPED = "stopped"
    private val PORT = Regex("\\[apksim] control port (\\d+)")
    private val EXIT = Regex("(\\S+): \\[apksim] exit (\\d+): (.*)")

    /** An `info` answer: `key=value` words, then ` name=` and the rest of the line. */
    fun info(answer: String): AgloseApp.Info {
      val values =
        answer
          .substringBefore(" name=")
          .split(' ')
          .filter { '=' in it }
          .associate { it.substringBefore('=') to it.substringAfter('=') }
      fun value(key: String) = values[key] ?: throw IOException("no $key in apksim's info: $answer")
      return AgloseApp.Info(
        packageName = value("package"),
        activity = value("activity").takeIf { it != "none" },
        apiLevel = value("api").toInt(),
        width = value("width").toInt(),
        height = value("height").toInt(),
        density = value("density").toDouble(),
        rotation = value("rotation").toInt(),
        round = value("round").toBoolean(),
        night = value("night").toBoolean(),
        fontScale = value("fontScale").toDouble(),
        locale = value("locales").substringBefore(','),
      )
    }
  }
}
