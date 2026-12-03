package ee.schimke.composeai.simulator.service

import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Each app's startup screen, per device: the first settled frame of a fresh session, a few seconds
 * after it went live ([SimulatorSessions.onStartupFrame]), scaled down for the index page.
 *
 * Layout under [root]: `<appId>/<device>.png` and its `<appId>/<device>.json` ([Meta]). A shot is
 * replaced when a session of another version boots, or when it is older than [refreshMillis];
 * otherwise the first one stands, so a visitor's later taps never change it. Writes happen on one
 * background thread, off the frame path.
 */
class SimulatorStartupShots(
  private val root: File,
  private val maxHeightPx: Int = 480,
  private val refreshMillis: Long = TimeUnit.DAYS.toMillis(7),
  private val clock: () -> Long = System::currentTimeMillis,
  private val onLog: (String) -> Unit = System.err::println,
) : AutoCloseable {
  @Serializable data class Meta(val version: String? = null, val takenAtEpochMillis: Long)

  private val metas = ConcurrentHashMap<String, Meta>()
  private val pending = ConcurrentHashMap.newKeySet<String>()
  private val executor = Executors.newSingleThreadExecutor { r ->
    Thread(r, "simulator-startup-shots").apply {
      isDaemon = true
      priority = Thread.MIN_PRIORITY
    }
  }

  /** Whether a frame of [appId] at [version] on [device] would be kept. */
  fun wants(appId: String, version: String?, device: SimulatorDevice): Boolean {
    if (!SimulatorAppRegistry.isAppId(appId)) return false
    val meta = meta(appId, device) ?: return true
    return meta.version != version || clock() - meta.takenAtEpochMillis > refreshMillis
  }

  /** Keep [frame] as [appId]'s startup screen on its device, if [wants] it. Returns at once. */
  fun offer(appId: String, version: String?, frame: SimulatorSessions.Frame) {
    val device = frame.device
    if (!wants(appId, version, device)) return
    val key = key(appId, device)
    if (!pending.add(key)) return
    runCatching {
      executor.execute {
        try {
          store(appId, version, frame)
        } catch (e: Exception) {
          onLog("simulator startup shot: $appId ${device.id}: ${e.message ?: e}")
        } finally {
          pending.remove(key)
        }
      }
    }
      .onFailure { pending.remove(key) }
  }

  /** When each device's shot of [appId] was taken, by device id; empty when there is none. */
  fun taken(appId: String): Map<String, Long> =
    SimulatorDevice.entries
      .mapNotNull { d -> meta(appId, d)?.let { d.id to it.takenAtEpochMillis } }
      .toMap()

  /** [appId]'s startup screen on [device], as PNG bytes; null when there is none. */
  fun png(appId: String, device: SimulatorDevice): ByteArray? {
    if (!SimulatorAppRegistry.isAppId(appId)) return null
    val file = File(File(root, appId), "${device.id}.png")
    return if (file.isFile) runCatching { file.readBytes() }.getOrNull() else null
  }

  internal fun store(appId: String, version: String?, frame: SimulatorSessions.Frame) {
    val bytes = Base64.getDecoder().decode(frame.pngBase64)
    val image = ImageIO.read(bytes.inputStream()) ?: error("not an image (${frame.codec})")
    val png = encode(scale(image))
    val dir = File(root, appId).apply { mkdirs() }
    val meta = Meta(version, clock())
    write(File(dir, "${frame.device.id}.png"), png)
    write(
      File(dir, "${frame.device.id}.json"),
      META_JSON.encodeToString(Meta.serializer(), meta).toByteArray(),
    )
    metas[key(appId, frame.device)] = meta
  }

  private fun scale(image: BufferedImage): BufferedImage {
    if (image.height <= maxHeightPx) return image
    val h = maxHeightPx
    val w = (image.width.toLong() * h / image.height).toInt().coerceAtLeast(1)
    val out = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
    val g = out.createGraphics()
    try {
      g.setRenderingHint(
        RenderingHints.KEY_INTERPOLATION,
        RenderingHints.VALUE_INTERPOLATION_BICUBIC,
      )
      g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
      g.drawImage(image, 0, 0, w, h, null)
    } finally {
      g.dispose()
    }
    return out
  }

  private fun encode(image: BufferedImage): ByteArray =
    ByteArrayOutputStream().use { out ->
      check(ImageIO.write(image, "png", out)) { "no PNG writer" }
      out.toByteArray()
    }

  private fun write(file: File, bytes: ByteArray) {
    val tmp = File(file.parentFile, ".${file.name}.tmp")
    tmp.writeBytes(bytes)
    Files.move(
      tmp.toPath(),
      file.toPath(),
      StandardCopyOption.REPLACE_EXISTING,
      StandardCopyOption.ATOMIC_MOVE,
    )
  }

  private fun meta(appId: String, device: SimulatorDevice): Meta? =
    metas[key(appId, device)]
      ?: run {
        val file = File(File(root, appId), "${device.id}.json")
        if (!file.isFile || !File(file.parentFile, "${device.id}.png").isFile) return null
        runCatching { META_JSON.decodeFromString(Meta.serializer(), file.readText()) }
          .getOrNull()
          ?.also { metas[key(appId, device)] = it }
      }

  private fun key(appId: String, device: SimulatorDevice) = "$appId/${device.id}"

  override fun close() {
    executor.shutdownNow()
  }
}

private val META_JSON = Json { ignoreUnknownKeys = true }
