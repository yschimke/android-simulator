package ee.schimke.composeai.simulator.controls

import ee.schimke.composeai.simulator.controls.panels.CarPanel
import ee.schimke.composeai.simulator.controls.panels.HealthServicesPanel
import ee.schimke.composeai.simulator.controls.panels.TvRemotePanel
import java.io.File
import kotlin.system.exitProcess

/**
 * The panels in this repository that draw themselves, captured at build time: a plugin ships its
 * panel's document as the resource `simulator-panels/<id>.rc` (see `ControlPanel.bundledDocument`),
 * written by this file's [main] from the panel's `@RemoteComposable`.
 *
 * Capture needs Compose and Skia on the JVM, which the Android sandbox a plugin runs in doesn't
 * have; so a panel is written where the plugin is built, and the plugin only reads bytes.
 */
object PanelDocuments {
  /** The resource directory a panel's document is shipped in, on the plugin's classpath. */
  const val RESOURCE_DIR = "simulator-panels"

  /** Each panel id's capture. */
  val captures: Map<String, () -> ByteArray> =
    mapOf(
      "whs" to HealthServicesPanel::capture,
      "tv-remote" to TvRemotePanel::capture,
      "car" to CarPanel::capture,
    )

  /** Writes every panel in [captures] (or those in [ids]) to `[out]/simulator-panels/<id>.rc`. */
  fun write(out: File, ids: Collection<String> = captures.keys) {
    val dir = File(out, RESOURCE_DIR).apply { mkdirs() }
    for (id in ids) {
      val capture = captures[id] ?: error("no panel document named $id: ${captures.keys}")
      File(dir, "$id.rc").writeBytes(capture())
    }
  }
}

/** `capturePanelDocuments <out dir> [panel id…]`: the Gradle task `capturePanelDocuments`. */
fun main(args: Array<String>) {
  if (args.isEmpty()) {
    System.err.println("usage: capturePanelDocuments <out dir> [panel id…]")
    exitProcess(2)
  }
  val ids = args.drop(1).ifEmpty { PanelDocuments.captures.keys.toList() }
  PanelDocuments.write(File(args[0]), ids)
  // Compose's coroutines can leave non-daemon threads behind.
  exitProcess(0)
}
