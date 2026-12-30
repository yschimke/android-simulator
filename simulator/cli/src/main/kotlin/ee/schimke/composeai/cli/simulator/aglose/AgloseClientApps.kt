package ee.schimke.composeai.cli.simulator.aglose

import dev.apksim.client.ApksimCommandException
import dev.apksim.client.ApksimInstance
import dev.apksim.client.ApksimLaunch
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.CompletableFuture

/** [AgloseApps] over apksim's JVM client, `apksim-launcher.jar`. */
internal class AgloseClientApps : AgloseApps {
  override fun start(
    launcher: File,
    apk: File,
    options: List<String>,
    output: (String) -> Unit,
    log: (AgloseApp.LogLine) -> Unit,
    beside: List<File>,
  ): AgloseApp {
    val device = if (beside.isEmpty()) null else AgloseSharedDevice(beside)
    val sound = AgloseSound()
    val launch =
      ApksimLaunch.of(launcher.toPath(), apk.toPath())
        .options(*options.toTypedArray())
        .output {
          device?.heard(it)
          sound.heard(it)
          output(it)
        }
        .log { log(AgloseApp.LogLine(it.level(), it.time(), it.thread(), it.tag(), it.message())) }
    launch.processBuilder {
      sound.folder = it.folder().toFile()
      device?.process(it.arguments(), it.folder().toFile()) ?: ProcessBuilder(it.arguments())
    }
    val app = App(launch.start(), sound)
    return device?.started(app) ?: app
  }

  private class App(private val instance: ApksimInstance, private val sound: AgloseSound) :
    AgloseApp {
    override fun command(line: String): String =
      try {
        instance.run(line)
      } catch (e: ApksimCommandException) {
        throw AgloseCommandFailed("apksim: ${e.answer().removePrefix("error: ")}")
      }

    override fun shell(command: List<String>): String {
      val result = instance.shell(*command.toTypedArray())
      val printed = result.output().trim()
      if (result.status() != 0) {
        throw AgloseCommandFailed("apksim: ${command.first()} exit ${result.status()}: $printed")
      }
      return printed
    }

    override fun info(): AgloseApp.Info =
      instance.info().let {
        AgloseApp.Info(
          packageName = it.packageName(),
          activity = it.activity().orElse(null),
          apiLevel = it.apiLevel(),
          width = it.width(),
          height = it.height(),
          density = it.density().toDouble(),
          rotation = it.rotation(),
          round = it.round(),
          night = it.night(),
          // Through its text: 1.3f as a double is 1.2999999523162842.
          fontScale = it.fontScale().toString().toDouble(),
          locale = it.locales().first(),
        )
      }

    override fun screenshot(): ByteArray = instance.screenshot()

    override fun frames(): AgloseFrames {
      val frames = instance.rawFrames()
      return object : AgloseFrames {
        override fun next(timeoutMs: Long): AgloseFrames.Frame? =
          frames.next(Duration.ofMillis(timeoutMs))?.let {
            AgloseFrames.Frame(
              it.width(),
              it.height(),
              ChronoUnit.MICROS.between(Instant.EPOCH, it.presented()),
              it::copyTo,
            )
          }

        override fun close() = frames.close()
      }
    }

    override fun sound(heard: (AgloseMixer.Chunk) -> Unit) = sound.open(heard)

    override fun microphone(recording: (Boolean) -> Unit) = sound.microphone(recording)

    override fun rfcomm(heard: (String) -> Unit) = sound.rfcomm(heard)

    override fun exchanges(heard: (String) -> Unit) = sound.exchanges(heard)

    override val pid: Long = instance.pid()

    override val exit: CompletableFuture<AgloseApp.Exit> =
      instance.onExit().thenApply { AgloseApp.Exit(it.status(), it.reason()) }

    override fun close() = instance.close()
  }
}
