package ee.schimke.composeai.cli.simulator.aglose

import java.io.File
import java.util.concurrent.CompletableFuture

/**
 * One app running in aglose's apksim (https://github.com/aglose/apksim), as [AgloseBridge] needs
 * it. The implementation, over that project's JVM client, is compiled in only when the build is
 * given the client's jar (see [AgloseApps.load]); tests use one of their own.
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

  companion object {
    private const val CLIENT = "ee.schimke.composeai.cli.simulator.aglose.AgloseClientApps"

    /**
     * The implementation over apksim's JVM client; null in a build without it. The client is not in
     * a Maven repository, so the normal build leaves it out.
     */
    fun load(): AgloseApps? =
      try {
        Class.forName(CLIENT).getDeclaredConstructor().newInstance() as AgloseApps
      } catch (e: ClassNotFoundException) {
        null
      }
  }
}
