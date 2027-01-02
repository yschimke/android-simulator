package ee.schimke.composeai.cli.simulator.aglose

import java.io.File
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * What an app on apksim asks of the computer around it, for the desktop shell: `handoff`, `pick`,
 * `camera` and `clipboard` events in the simulator's shape, and the answers to them. apksim itself
 * only logs a link or a share when it has no window, so our `host` plugin says them, a line each.
 */
internal class AgloseHost(
  private val files: AgloseFiles,
  private val emit: (JsonObject) -> Unit,
  private val app: () -> AgloseApp,
) {
  /** Whether [line], which apksim printed, is the plugin's: it is then an event, not a message. */
  fun heard(line: String): Boolean {
    if (!line.startsWith(MARK)) return false
    val event = runCatching {
      Json.parseToJsonElement(line.removePrefix(MARK)) as? JsonObject
    }
      .getOrNull()
    // The app can print too: only what the plugin says is passed on.
    if (event?.string("event") !in EVENTS) return false
    emit(event!!)
    return true
  }

  /**
   * Answers the picker that a `pick` event's `id` names: with `files`, with `cancel`, or with
   * neither for a place to save, which is then in the device's Download folder. A file to save has
   * a `hostPath` in the answer: where the app writes it.
   */
  fun pick(request: JsonObject): JsonObject {
    val id = request.int("answer")!!
    val given = request.strings("files") + listOfNotNull(request.string("path"))
    val words =
      if (request.boolean("cancel") == true) listOf("cancel")
      else given.map { encode(File(it).absolutePath) }
    val said = app().command((listOf("plugin $PLUGIN pick", "$id") + words).joinToString(" "))
    val document =
      said
        .substringAfter(' ', "")
        .ifEmpty { null }
        ?.let { String(Base64.getDecoder().decode(it), Charsets.UTF_8) }
    return buildJsonObject {
      put("answer", said.substringBefore(' '))
      if (document != null) {
        val path = SDCARD + document.removePrefix(PRIMARY)
        put("path", path)
        put("hostPath", files.hostPath(path).path)
      }
    }
  }

  /** Any text, where apksim's own command takes one line. */
  fun copy(text: String) {
    app().command("plugin $PLUGIN clip ${encode(text)}")
  }

  private fun encode(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())

  companion object {
    /** The bridge's option that turns this on, with where the app's shared files are copied to. */
    const val FLAG = "--host-events"
    const val PLUGIN = "host"

    /** HostPlugin.DIR: a service plugin has no options, so a system property says it. */
    const val DIR = "composeai.simulator.hostDir"

    /** HostPlugin.MARK, in `simulator/apksim-plugins/host`. */
    const val MARK = "[host] "
    private val EVENTS = setOf("handoff", "pick", "clipboard", "camera")
    private const val PRIMARY = "primary:"
    private const val SDCARD = "/sdcard/"
  }
}
