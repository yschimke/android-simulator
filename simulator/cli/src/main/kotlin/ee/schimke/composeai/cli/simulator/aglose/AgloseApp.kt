package ee.schimke.composeai.cli.simulator.aglose

import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CompletableFuture

/**
 * One app running in aglose's apksim (https://github.com/aglose/apksim), as [AgloseBridge] needs
 * it: [AgloseClientApps] implements it over that project's JVM client, and tests use one of their
 * own.
 */
internal interface AgloseApp : AutoCloseable {
  /** One control command's one-line answer; an [AgloseCommandFailed] when it says it failed. */
  fun command(line: String): String

  /** A command of the device's shell (`am`, ...): what it printed. Fails as [command] does. */
  fun shell(command: List<String>): String

  /** The device and what is on top, now. */
  fun info(): Info

  /** The screen as a PNG. */
  fun screenshot(): ByteArray

  /** The screen as it changes. */
  fun frames(): AgloseFrames

  /** Gives [heard] what each `AudioTrack` of the app plays, as it writes it, until closed. */
  fun sound(heard: (AgloseMixer.Chunk) -> Unit): AutoCloseable =
    throw IOException("this app gives no sound")

  /**
   * The app's microphone: [recording] hears whether it records, now and at each change, until what
   * this returns is closed.
   */
  fun microphone(recording: (Boolean) -> Unit): AgloseMicrophone.Line =
    throw IOException("this app has no microphone")

  /**
   * Gives [heard] what the app does on its serial Bluetooth sockets, a line of apksim's
   * `rfcommwatch` each, until closed.
   */
  fun rfcomm(heard: (String) -> Unit): AutoCloseable =
    throw AgloseCommandFailed("this build of apksim has no classic Bluetooth devices")

  /**
   * Gives [heard] each exchange of the app's as it ends, in a line of JSON, from a thread of its
   * own: apksim's `netwatch`, until closed. Those that ended before come first.
   */
  fun exchanges(heard: (String) -> Unit): AutoCloseable =
    throw AgloseCommandFailed("this build of apksim does not tell what the app sends")

  /** The app's process, which its log entries carry. */
  val pid: Long

  /** Completes when the app ends: its exit status and why. */
  val exit: CompletableFuture<Exit>

  /**
   * The apps, when several are installed on the device. This is then the device: what it is asked
   * is asked of the app in front, and [exit] is its first app's.
   */
  val installed: AgloseInstalled?
    get() = null

  data class Exit(val status: Int, val reason: String)

  data class Info(
    val packageName: String,
    val activity: String?,
    val apiLevel: Int,
    val width: Int,
    val height: Int,
    val density: Double,
    val rotation: Int,
    val round: Boolean,
    val night: Boolean,
    val fontScale: Double,
    val locale: String,
  )

  /** One line of the app's log. */
  data class LogLine(
    val level: Char,
    val time: Instant,
    val thread: Long,
    val tag: String,
    val message: String,
  )
}

/** The apps of a device with several. */
internal interface AgloseInstalled {
  /** What each does now, in the order they were given, the launch's own first. */
  fun state(): List<State>

  /** One app, by its [State.name], in front or not. */
  fun app(name: String): AgloseApp

  /** Tells [listener] the state now and at each change, from a thread of its own. */
  fun follow(listener: (List<State>) -> Unit)

  /** @param status `stopped`, `starting`, `running` or `background` */
  data class State(val name: String, val status: String, val front: Boolean)

  companion object {
    /** Of a line `mode=app front=NAME apps=NAME:STATUS:PORT:0,... shade=closed`. */
    fun parse(line: String): List<State> {
      val words =
        line
          .split(' ')
          .filter { '=' in it }
          .associate { it.substringBefore('=') to it.substringAfter('=') }
      val apps = words["apps"] ?: throw IOException("not the state of a device's apps: $line")
      return apps.split(',').map {
        val (name, status) = it.split(':')
        State(name, status, front = name == words["front"])
      }
    }
  }
}

/** The app answered that a command failed; any other [IOException] is the app gone or hung. */
internal class AgloseCommandFailed(message: String) : IOException(message)

/** A live view of an app's screen: [next] gives the newest frame. */
internal interface AgloseFrames : AutoCloseable {
  /**
   * The newest frame not returned before; null when none came within [timeoutMs]. Its pixels are
   * the app's again at the next call.
   */
  fun next(timeoutMs: Long): Frame?

  class Frame(
    val width: Int,
    val height: Int,
    /** When the app presented it, on the wall clock, in microseconds since the epoch. */
    val presentedMicros: Long,
    /** Copies the pixels, 0xAARRGGBB, to an array of `width * height` or more. */
    val copyTo: (IntArray) -> Unit,
  )
}

/** Starts apps in the apksim whose launcher script is given. */
internal fun interface AgloseApps {
  /**
   * [output] gets what the launcher and the app print, [log] the app's log. The apps [beside] it
   * are on the same device, and start when they are opened or another app needs them.
   */
  fun start(
    launcher: File,
    apk: File,
    options: List<String>,
    output: (String) -> Unit,
    log: (AgloseApp.LogLine) -> Unit,
    beside: List<File>,
  ): AgloseApp
}
