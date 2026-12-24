package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.desktop.DesktopInput
import ee.schimke.composeai.cli.simulator.desktop.DesktopLaunch
import ee.schimke.composeai.cli.simulator.desktop.DesktopWindow
import ee.schimke.composeai.cli.simulator.desktop.KeyMapping
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import kotlin.math.roundToInt
import kotlin.system.exitProcess
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * The simulator's own [DesktopWindow] over an app of [bridge]: frames from [frames], and mouse and
 * keys sent back as the control channel's commands.
 */
internal class AgloseWindow(
  private val bridge: AgloseBridge,
  frames: File,
  title: String,
  /**
   * Whether the device takes the window's size; one that is not a phone or a tablet keeps its own.
   */
  private val resizes: Boolean = true,
) : DesktopInput {
  private class Request(
    val command: JsonObject,
    val done: (JsonObject?, String?) -> Unit = { _, _ -> },
  )

  private val requests = LinkedBlockingQueue<Request>()
  /** The panel's at the start, in points: the device's dp, or what its own pixels take up. */
  private val size: Pair<Int, Int> = run {
    val info = bridge.reply(buildJsonObject { put("cmd", "info") })["result"] as? JsonObject
    val display = info?.get("display") as? JsonObject
    fun side(dp: String, px: String) =
      if (resizes) display?.int(dp)
      else display?.int(px)?.let { (it / DesktopLaunch.hostScale()).roundToInt() }
    (side("widthDp", "width") ?: WIDTH_DP) to (side("heightDp", "height") ?: HEIGHT_DP)
  }
  private val window = DesktopWindow(frames, title, size.first, size.second, this)

  fun show() {
    window.show()
    window.showStats = true
    // The device takes the window's size, as the simulator's own does once it is ready.
    val size = window.panelSizeDp()
    if (size.width > 0 && size.height > 0) resize(size.width, size.height, window.dpi)
    // Off the event thread: a command takes a turn of the app's loop.
    thread(isDaemon = true, name = "aglose-window-input") {
      while (true) {
        var next = requests.take()
        // Moves that piled up: the last one is where the finger is.
        while (next.isMove() && requests.peek()?.isMove() == true) next = requests.take()
        val reply = bridge.reply(next.command)
        if ((reply["ok"] as? JsonPrimitive)?.booleanOrNull == true) {
          next.done(reply["result"] as? JsonObject, null)
        } else {
          val error = (reply["error"] as? JsonPrimitive)?.contentOrNull
          System.err.println("aglose-bridge: ${next.command}: $error")
          next.done(null, error)
        }
      }
    }
  }

  private fun Request.isMove() = command["action"] == MOVE

  private fun send(cmd: String, fields: JsonObjectBuilder.() -> Unit) {
    requests +=
      Request(
        buildJsonObject {
          put("cmd", cmd)
          fields()
        },
      )
  }

  override fun request(command: JsonObject, done: (JsonObject?, String?) -> Unit) {
    requests += Request(command, done)
  }

  /** Not queued behind the touches: it asks nothing of the app. */
  override fun logcat(since: Int, tail: Int?, generation: Int?): JsonObject? =
    bridge
      .reply(
        buildJsonObject {
          put("cmd", "logcat")
          put("since", since)
          tail?.let { put("tail", it) }
          generation?.let { put("generation", it) }
        },
      )["result"]
      as? JsonObject

  override fun touch(action: String, x: Int, y: Int) =
    send("touch") {
      put("action", action)
      put("x", x)
      put("y", y)
    }

  override fun longPress(x: Int, y: Int) =
    send("longPress") {
      put("x", x)
      put("y", y)
    }

  override fun scroll(x: Int, y: Int, vscroll: Double, hscroll: Double) {
    if (vscroll == 0.0) return
    send("scroll") {
      put("x", x)
      put("y", y)
      put("vscroll", vscroll)
    }
  }

  override fun text(text: String) = send("text") { put("text", text) }

  override fun key(key: KeyMapping.Key) =
    send("key") {
      put("key", key.name)
      if (key.meta.isNotEmpty()) put("meta", JsonArray(key.meta.map(::JsonPrimitive)))
    }

  override fun resize(widthDp: Int, heightDp: Int, dpi: Int) {
    if (!resizes) return
    send("resize") {
      put("widthDp", widthDp)
      put("heightDp", heightDp)
      put("density", "${dpi}dpi")
    }
  }

  override fun rotate() = send("rotate") { put("value", "right") }

  override fun focusGained() {}

  override fun closing() {
    // Off the event thread: the app has up to 10 s to end.
    thread(name = "aglose-window-close") {
      bridge.close()
      exitProcess(0)
    }
  }

  private companion object {
    val MOVE = JsonPrimitive("move")
    const val WIDTH_DP = 411
    const val HEIGHT_DP = 891
  }
}
