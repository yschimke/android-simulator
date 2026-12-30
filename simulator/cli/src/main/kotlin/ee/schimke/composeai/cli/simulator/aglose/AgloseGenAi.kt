package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.aglose.AgloseGoogle.Companion.play
import java.io.File
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * The on-device model that ML Kit's GenAI clients find (`genai`): our Play services plugin answers
 * as AICore does, with the simulator's own model behind it, so the command and its events are the
 * simulator's as they are.
 */
internal class AgloseGenAi(
  private val enabled: Boolean,
  private val emit: (JsonObject) -> Unit,
  private val app: () -> AgloseApp,
) {
  fun handle(request: JsonObject): JsonObject {
    require(enabled) {
      "genai: this apksim build has no Play services; name one with ${AgloseBridge.LAUNCHER_ENV}"
    }
    val command = JsonObject(request - setOf("cmd", "id", "device")).toString()
    val encoded = Base64.getEncoder().encodeToString(command.encodeToByteArray())
    return Json.parseToJsonElement(app().play("genai $encoded")).jsonObject
  }

  /** Whether [line], which apksim printed, is the plugin's: it is then an event, not a message. */
  fun heard(line: String): Boolean {
    if (!enabled || !line.startsWith(MARK)) return false
    val event = runCatching {
      Json.parseToJsonElement(line.removePrefix(MARK)) as? JsonObject
    }
      .getOrNull()
    // The app can print too: only what the plugin says is passed on.
    if (event?.string("event") != COMMAND) return false
    emit(event!!)
    return true
  }

  companion object {
    /** AiCore.MARK, in `simulator/apksim-plugins/play-services`. */
    const val MARK = "[genai] "
    private const val COMMAND = "genai"

    val FIELDS: Map<String, Set<String>> =
      mapOf(
        COMMAND to
          setOf("op", "action", "clear", "status", "downloadOutcome", "modelName", "tokenLimit") +
            setOf("tokensPerSecond", "endpoint", "model", "timeoutMs", "replies", "rules") +
            setOf("promptId", "text", "delta", "functionCalls", "finishReason", "error") +
            "message",
      )

    /**
     * The options that have the app find the model as [state] says from its first line: an app may
     * ask once, as it starts. The rest of [state] is for commands, once the app runs.
     */
    fun options(state: List<AgloseState.Entry>): List<String> {
      val given =
        state.filter(::isModel).ifEmpty {
          return emptyList()
        }
      val file = File.createTempFile("aglose-genai-", ".json").apply { deleteOnExit() }
      file.writeText(JsonObject(mapOf(COMMAND to JsonArray(given.map { it.arguments }))).toString())
      return listOf(AgloseBridge.PLUGIN_OPTION, "${AgloseGoogle.PLUGIN}.state=${file.path}")
    }

    fun isModel(entry: AgloseState.Entry): Boolean = entry.command == COMMAND
  }
}
