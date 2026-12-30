package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.flagValuesAll
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The simulator's own Firebase Auth emulator, by our plugin [PLUGIN]: an app that bundles Firebase
 * Auth is signed in there unless it is launched with [LIVE] or `auth=none`.
 */
internal object AgloseFirebase {
  const val PLUGIN = "firebase-auth"
  const val LIVE = "--firebase-live"
  const val EMULATOR = "--firebase-emulator"
  private const val NONE = "auth=none"
  private const val BUILT_IN = "auth=builtin"
  val EMULATORS = listOf(BUILT_IN, NONE)

  /** The plugin's options for a bridge started with [args]. */
  fun options(args: List<String>): List<String> {
    val emulator = args.flagValuesAll(EMULATOR).lastOrNull()
    require(emulator == null || emulator in EMULATORS) {
      "$EMULATOR is ${EMULATORS.joinToString(" or ")}, not $emulator"
    }
    val on = emulator == BUILT_IN || emulator == null && LIVE !in args
    return if (on) emptyList() else listOf(AgloseBridge.PLUGIN_OPTION, "$PLUGIN.on=false")
  }

  fun turn(app: AgloseApp, on: Boolean) {
    app.command("$PLUGIN ${if (on) "on" else "off"}")
  }

  /** The fields that the simulator's own `status` has for these. */
  fun status(app: AgloseApp): JsonObject {
    val now =
      try {
        ask(app)
      } catch (_: AgloseCommandFailed) {
        // An app without Firebase Auth, whose launch has no plugin.
        return buildJsonObject { put("authEmulator", false) }
      }
    return buildJsonObject {
      put("projectId", now.getValue("projectId"))
      put("authEmulator", now.getValue("on").jsonPrimitive.boolean)
      put(
        "wiring",
        buildJsonObject {
          put(
            "auth",
            buildJsonObject {
              put("status", now.getValue("wiring"))
              now["at"]?.let { put("target", it) }
            },
          )
        },
      )
    }
  }

  /** As the emulator's own `accounts:query`. */
  fun users(app: AgloseApp): JsonObject = buildJsonObject {
    val users = ask(app).getValue("users").jsonArray
    put("recordsCount", "${users.size}")
    put("userInfo", users)
  }

  private fun ask(app: AgloseApp): JsonObject =
    Json.parseToJsonElement(app.command(PLUGIN)).jsonObject
}
