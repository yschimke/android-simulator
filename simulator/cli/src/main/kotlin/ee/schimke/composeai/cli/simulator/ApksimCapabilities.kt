package ee.schimke.composeai.cli.simulator

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray

/**
 * The `capabilities` of `apksim-bridge`'s `ready` event: `commands`, the control commands answered,
 * and `limits`, what an app or a person finds missing, in words to show them.
 *
 * Every backend may send one. A client offers only the `commands` listed; a backend that sends none
 * answers all of the control channel's.
 */
internal object ApksimCapabilities {
  /** The engine's own command (its `help`) each control command needs; the others need none. */
  private val NEEDS: Map<String, String> =
    mapOf(
      "info" to "windows",
      "screenshot" to "screenshot",
      "hierarchy" to "dump-views",
      "find" to "dump-views",
      "tap" to "input",
      "touch" to "input",
      "scroll" to "input",
      "longPress" to "input",
      "swipe" to "input",
      "key" to "input",
      "text" to "input",
      "back" to "back",
      "rotate" to "rotate",
      "resize" to "resize",
      "display" to "night",
      "uimode" to "night",
      "location" to "location",
      "startActivity" to "am",
      "broadcast" to "am",
      "forceStop" to "am",
      "logcat" to "logcat",
    )

  /** What apksim is, whatever its version: none of it can be asked of the engine. */
  private val LIMITS =
    listOf(
      "Android 17 (API 37) only",
      "one app, with no home screen, system UI or Google Play services",
      "native libraries for x86_64 (Linux) or arm64 (macOS) only",
      "one finger, and no sound in the browser",
    )

  /**
   * [mapped]'s commands that an engine whose `help` says [help] has; all of them if it is blank.
   */
  fun of(help: String, mapped: Collection<String>): JsonObject {
    val engine =
      help.lineSequence().map { it.substringBefore(' ') }.filter(String::isNotEmpty).toSet()
    return buildJsonObject {
      putJsonArray("commands") {
        mapped
          .filter { engine.isEmpty() || NEEDS[it]?.let(engine::contains) != false }
          .sorted()
          .forEach { add(it) }
      }
      putJsonArray("limits") { LIMITS.forEach { add(it) } }
    }
  }
}
