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

  /** The app's process, which its log entries carry. */
  val pid: Long

  /** Completes when the app ends: its exit status and why. */
  val exit: CompletableFuture<Exit>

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
  /** [output] gets what the launcher and the app print, [log] the app's log. */
  fun start(
    launcher: File,
    apk: File,
    options: List<String>,
    output: (String) -> Unit,
    log: (AgloseApp.LogLine) -> Unit,
  ): AgloseApp
}
