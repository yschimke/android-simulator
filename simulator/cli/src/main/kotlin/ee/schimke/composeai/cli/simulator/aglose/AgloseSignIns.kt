package ee.schimke.composeai.cli.simulator.aglose

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Says in the app's log when a server refused a request that carried credentials while the app is
 * signed in with a made-up account: nobody signed its tokens, so a server that verifies them
 * answers 401 or 403, and an app that says only "Something went wrong" leaves nothing to go on. The
 * simulator's other engine says it too, as `RefusedSignIn`.
 *
 * It hears of the app's exchanges as they end, from apksim's network inspector, which redacts the
 * credentials: that these were the made-up ones is likely, not known, and the line says so.
 */
internal class AgloseSignIns(
  private val log: (AgloseApp.LogLine) -> Unit,
  private val app: () -> AgloseApp,
) {
  private var watch: AutoCloseable? = null

  /** The app runs, for the first time or again. */
  @Synchronized
  fun started() {
    close()
    val app = app()
    watch =
      try {
        app.exchanges { heard(app, it) }
      } catch (_: IOException) {
        // No inspector: --no-inspect-network, or a build without one.
        null
      }
  }

  @Synchronized
  fun close() {
    runCatching { watch?.close() }
    watch = null
  }

  private fun heard(app: AgloseApp, line: String) {
    try {
      val row = Json.parseToJsonElement(line) as? JsonObject ?: return
      val code = row.long("status")
      // One that a rule of the person's own answered is no server's.
      if (code != 401L && code != 403L || (row.long("rule") ?: 0) != 0L) return
      val detail = Json.parseToJsonElement(app.command("network detail ${row.long("id")}"))
      if (!asked(detail.jsonObject) || !madeUp(app)) return
      log(AgloseApp.LogLine('W', Instant.now(), 0, TAG, message(detail.jsonObject, code)))
    } catch (_: IOException) {
      // The app is ending, or the inspector no longer has it.
    } catch (e: RuntimeException) {
      System.err.println("aglose-bridge: sign-ins: $e")
    }
  }

  /** Whether the app said who is asking. */
  private fun asked(detail: JsonObject) =
    detail.getValue("reqHeaders").jsonArray.any {
      it.jsonArray.first().jsonPrimitive.content.equals("Authorization", ignoreCase = true)
    }

  /**
   * Whether the app is signed in with an account of the Play services plugin's or the emulator's.
   */
  private fun madeUp(app: AgloseApp): Boolean =
    SIGNED_IN.find(answer(app, "google"))?.groupValues?.get(1).let { it != null && it != "none" } ||
      onEmulator(answer(app, AgloseFirebase.PLUGIN))

  /**
   * Whether the plugin says that the app's current user is the emulator's. Its accounts outlive a
   * sign-out, so they count only where R8 renamed what says who the user is.
   */
  private fun onEmulator(answer: String): Boolean {
    if (answer.isEmpty()) return false
    val said = Json.parseToJsonElement(answer).jsonObject
    if (said.string("wiring") != "wired") return false
    return said["signedIn"]?.let { it != JsonNull } ?: said.getValue("users").jsonArray.isNotEmpty()
  }

  private fun answer(app: AgloseApp, command: String) =
    try {
      app.command(command)
    } catch (_: AgloseCommandFailed) {
      "" // The launch does not have that plugin.
    }

  private fun message(detail: JsonObject, code: Long): String {
    val body = Base64.getDecoder().decode(detail.string("respBody").orEmpty())
    val reason = String(body, StandardCharsets.UTF_8).trim().replace(SPACE, " ")
    return "${detail.string("method")} ${detail.string("url").orEmpty().substringBefore('?')} " +
      "answered $code while the app is signed in with a simulated account, whose token nobody " +
      "signed: a server that verifies it refuses it, so signed-in requests fail here" +
      if (reason.isEmpty()) ""
      else ". It said: ${reason.take(MAX_REASON)}${if (reason.length > MAX_REASON) "…" else ""}"
  }

  private companion object {
    const val TAG = "SimulatorSignIn"
    const val MAX_REASON = 300
    val SIGNED_IN = Regex("signed-in=(\\S+)")
    val SPACE = Regex("\\s+")

    fun JsonObject.long(key: String) = this[key]?.jsonPrimitive?.longOrNull
  }
}
