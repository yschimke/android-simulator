package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.simulator.sysui.StatusBarDocument
import ee.schimke.composeai.simulator.sysui.StatusBarRenderer
import ee.schimke.composeai.simulator.sysui.StatusBarValues
import ee.schimke.composeai.simulator.world.DeviceStateService
import java.io.File
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface

/**
 * A phone's status bar drawn by the host (`--host-status-bar`, `SIMULATOR_SYSUI_WORLD.md` phase 2):
 * [StatusBarDocument] with the values of the device's [world], composited over the screenshot the
 * app's simulator took. Its own `PhoneSystemUi` keeps the bar's window, so the app's inset, the
 * shade's swipe and the bar's node in `hierarchy` are as before; it paints only the app's status
 * bar colour there.
 *
 * A spike: a plain `screenshot` of the default display (to a `path`, or inline) is composited;
 * others (`vision`, other displays, `jpeg`, the streaming frames) pass through without the bar.
 */
internal class HostStatusBar(private val world: DeviceWorld) : AutoCloseable {
  private var renderer: StatusBarRenderer? = null

  /** [command], a `screenshot`, answered with the bar on it; null to pass it to the app as is. */
  @Synchronized
  fun screenshot(supervisor: SimulatorSupervisor, command: JsonObject): JsonObject? {
    if (command.keys.any { it !in PLAIN }) return null
    // No `statusBar` (a watch, a TV): nothing to draw.
    val status =
      supervisor.ask(buildJsonObject { put("cmd", "statusBar") }, TIMEOUT_MS).getOrNull()
        ?: return null
    val bar = status["statusBar"]?.jsonObject
    // A screen that is off (or dozing with nothing to show) screenshots black, bar and all.
    val dark =
      supervisor.ask(buildJsonObject { put("cmd", "screen") }, TIMEOUT_MS).getOrNull().flag("dark")
    val shot = supervisor.ask(command, TIMEOUT_MS).getOrThrow()
    // The bar is covered while the shade or the lock screen is up: they draw their own row.
    val covered = status.flag("shade") || (status["lockScreen"] as? JsonObject).flag("showing")
    if (bar == null || !bar.flag("visible") || covered || dark) return shot
    val path = (shot["path"] as? JsonPrimitive)?.content
    val encoded =
      if (path != null) File(path).readBytes()
      else Base64.getDecoder().decode((shot["png"] as JsonPrimitive).content)
    val composited = composite(encoded, bar)
    // The app's `digest` is of the pixels without the bar: dropped rather than left stale.
    val answer = shot - "digest"
    return if (path != null) {
      File(path).writeBytes(composited)
      JsonObject(answer)
    } else {
      // Inline, the image is both the generic `data` and `png`.
      val image = JsonPrimitive(Base64.getEncoder().encodeToString(composited))
      JsonObject(
        answer + answer.keys.filter { it == "png" || it == "data" }.associateWith { image },
      )
    }
  }

  private fun composite(png: ByteArray, bar: JsonObject): ByteArray {
    Image.makeFromEncoded(png).use { frame ->
      val heightPx = (bar["heightPx"] as? JsonPrimitive)?.intOrNull ?: return png
      // The bar's own: a cutout's bar is taller than the standard one at the same density.
      val density = (bar["density"] as? JsonPrimitive)?.floatOrNull ?: return png
      // The device's accessibility text size: the bar's text is in sp.
      val fontScale = (bar["fontScale"] as? JsonPrimitive)?.floatOrNull ?: 1f
      // Clear of a cutout, as the app lays its bar out.
      val content = (bar["contentPx"] as? JsonArray)?.let { it.int(0)..it.int(1) } ?: return png
      val renderer =
        renderer?.takeIf {
          it.width == frame.width &&
            it.height == heightPx &&
            it.density == density &&
            it.fontScale == fontScale &&
            it.content == content
        }
          ?: StatusBarRenderer(frame.width, heightPx, density, fontScale, content).also {
            renderer?.close()
            renderer = it
          }
      val values =
        StatusBarValues.of(
          world.deviceState.part(DeviceStateService.BATTERY),
          bar = bar,
          world.deviceState.part(DeviceStateService.CLOCK),
          notifications = world.notifications.notifications().count { it.shown },
          is24Hour = bar.flag("is24Hour"),
          dark = bar.flag("darkIcons"),
        )
      val drawnBar = renderer.render(values)
      val surface = Surface.makeRasterN32Premul(frame.width, frame.height)
      surface.use {
        it.canvas.drawImage(frame, 0f, 0f)
        drawnBar.use { drawn -> it.canvas.drawImage(drawn, 0f, 0f) }
        // The cutout stays over the bar: the app's frame there already has it painted.
        (bar["cutoutsPx"] as? JsonArray)?.forEach { cut ->
          val rect = cut as JsonArray
          it.canvas.save()
          it.canvas.clipRect(
            Rect.makeLTRB(
              rect.int(0).toFloat(),
              rect.int(1).toFloat(),
              rect.int(2).toFloat(),
              rect.int(3).toFloat(),
            ),
          )
          it.canvas.drawImage(frame, 0f, 0f)
          it.canvas.restore()
        }
        return it.makeImageSnapshot().use { image ->
          image.encodeToData(EncodedImageFormat.PNG)!!.bytes
        }
      }
    }
  }

  override fun close() {
    renderer?.close()
  }

  private companion object {
    /**
     * The keys of a screenshot this composites, `device` being the launch's routing key: any other
     * asks for what it does not draw.
     */
    val PLAIN = setOf("cmd", "id", "path", "device")
    const val TIMEOUT_MS = 60_000L

    fun JsonArray.int(index: Int): Int = (this[index] as JsonPrimitive).int

    fun JsonObject?.flag(name: String): Boolean =
      (this?.get(name) as? JsonPrimitive)?.booleanOrNull ?: false
  }
}
