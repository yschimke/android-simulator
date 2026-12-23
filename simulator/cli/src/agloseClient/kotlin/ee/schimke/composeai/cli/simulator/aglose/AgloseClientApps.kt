package ee.schimke.composeai.cli.simulator.aglose

import dev.apksim.client.ApksimInstance
import dev.apksim.client.ApksimLaunch
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.CompletableFuture

/** [AgloseApps] over apksim's JVM client, `apksim-launcher.jar`. Loaded by name. */
@Suppress("unused")
internal class AgloseClientApps : AgloseApps {
  override fun start(
    launcher: File,
    apk: File,
    options: List<String>,
    log: (String) -> Unit,
  ): AgloseApp =
    App(
      ApksimLaunch.of(launcher.toPath(), apk.toPath())
        .options(*options.toTypedArray())
        .output(log)
        .start(),
    )

  private class App(private val instance: ApksimInstance) : AgloseApp {
    override fun command(line: String): String = instance.command(line)

    override fun screenshot(): ByteArray = instance.screenshot()

    override fun frames(): AgloseFrames {
      val frames = instance.frames()
      return object : AgloseFrames {
        override fun next(timeoutMs: Long): AgloseFrames.Frame? =
          frames.next(Duration.ofMillis(timeoutMs))?.let {
            AgloseFrames.Frame(
              it.jpeg(),
              ChronoUnit.MICROS.between(Instant.EPOCH, it.presented()),
            )
          }

        override fun close() = frames.close()
      }
    }

    override val exit: CompletableFuture<AgloseApp.Exit> =
      instance.onExit().thenApply { AgloseApp.Exit(it.status(), it.reason()) }

    override fun close() = instance.close()
  }
}
