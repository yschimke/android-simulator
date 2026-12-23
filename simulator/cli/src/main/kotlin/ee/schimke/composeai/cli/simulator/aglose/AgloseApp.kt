package ee.schimke.composeai.cli.simulator.aglose

import java.io.File
import java.util.concurrent.CompletableFuture

/**
 * One app running in aglose's apksim (https://github.com/aglose/apksim), as [AgloseBridge] needs
 * it: [AgloseClientApps] implements it over that project's JVM client, and tests use one of their
 * own.
 */
internal interface AgloseApp : AutoCloseable {
  /** One control command and its one-line answer, which may say that it failed. */
  fun command(line: String): String

  /** The screen as a PNG. */
  fun screenshot(): ByteArray

  /** The screen as it changes. */
  fun frames(): AgloseFrames

  /** Completes when the app ends: its exit status and why. */
  val exit: CompletableFuture<Exit>

  data class Exit(val status: Int, val reason: String)
}

/** A live view of an app's screen: [next] gives the newest frame. */
internal interface AgloseFrames : AutoCloseable {
  /** The newest frame not returned before; null when none came within [timeoutMs]. */
  fun next(timeoutMs: Long): Frame?

  class Frame(
    val jpeg: ByteArray,
    /** When the app presented it, on the wall clock, in microseconds since the epoch. */
    val presentedMicros: Long,
  )
}

/** Starts apps in the apksim whose launcher script is given. */
internal fun interface AgloseApps {
  fun start(launcher: File, apk: File, options: List<String>, log: (String) -> Unit): AgloseApp
}
