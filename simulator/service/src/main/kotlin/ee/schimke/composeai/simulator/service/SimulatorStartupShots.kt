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
 * Each app's startup screen, per display: the first settled frame of a fresh session, a few seconds
 * after it went live ([SimulatorSessions.onStartupFrame]), scaled down for the index page and for
 * the viewer to show in the frame of the display it is about to start.
 *
 * One shot per [SimulatorDeviceProfile] in [SimulatorDeviceProfile.ALL]: a tablet's startup screen
 * is not the phone's stretched to fit. A display sized to a visitor's own screen (`fit-…`) is never
 * kept.
 *
 * Layout under [root]: `<appId>/<name>.png` and its `<appId>/<name>.json` ([Meta]), where the name
 * ([name]) is the device's id for its default display and the profile's id for any other. A shot is
 * replaced when a session of another version boots, or when it is older than [refreshMillis];
 * otherwise the first one stands, so a visitor's later taps never change it. Writes happen on one
 * background thread, off the frame path.
 */
class SimulatorStartupShots(
  private val root: File,
  private val maxHeightPx: Int = 800,
  private val refreshMillis: Long = TimeUnit.DAYS.toMillis(7),
  private val clock: () -> Long = System::currentTimeMillis,
  private val onLog: (String) -> Unit = System.err::println,
) : AutoCloseable {
  /**
   * [profile] is the display the shot shows. A shot kept before it was recorded has none, and
   * showed what was then its device's default: for a phone the small phone ([LEGACY_DEFAULTS]).
   */
  @Serializable
  data class Meta(
    val version: String? = null,
    val takenAtEpochMillis: Long,
    val profile: String? = null,
  )

  private val metas = ConcurrentHashMap<String, Meta>()
  private val pending = ConcurrentHashMap.newKeySet<String>()
  private val executor = Executors.newSingleThreadExecutor { r ->
    Thread(r, "simulator-startup-shots").apply {
      isDaemon = true
      priority = Thread.MIN_PRIORITY
    }
  }

  /** Whether a frame of [appId] at [version] on [device], showing [profile], would be kept. */
  fun wants(
    appId: String,
    version: String?,
    device: SimulatorDevice,
    profile: SimulatorDeviceProfile = SimulatorDeviceProfile.default(device),
  ): Boolean {
    if (!SimulatorAppRegistry.isAppId(appId)) return false
    val name = name(device, profile) ?: return false
    // One on its way to disk is as good as kept: a pass does not boot the app again for it.
    if (key(appId, name) in pending) return false
    val meta = meta(appId, name) ?: return true
    return !shows(meta, device, profile) ||
      meta.version != version ||
      clock() - meta.takenAtEpochMillis > refreshMillis
  }

  /**
   * Keep [frame] as [appId]'s startup screen on [profile], its device's display, if [wants] it.
   * Returns at once.
   */
  fun offer(
    appId: String,
    version: String?,
    frame: SimulatorSessions.Frame,
    profile: SimulatorDeviceProfile = SimulatorDeviceProfile.default(frame.device),
  ) {
    val device = frame.device
    if (!wants(appId, version, device, profile)) return
    val name = name(device, profile) ?: return
    val key = key(appId, name)
    if (!pending.add(key)) return
    runCatching {
      executor.execute {
        try {
          store(appId, version, frame, profile)
        } catch (e: Exception) {
          onLog("simulator startup shot: $appId $name: ${e.message ?: e}")
        } finally {
          pending.remove(key)
        }
      }
    }
      .onFailure { pending.remove(key) }
  }

  /**
   * When each device's shot of [appId] on its default display was taken, by device id; empty when
   * there is none. What the index shows.
   */
  fun taken(appId: String): Map<String, Long> =
    SimulatorDevice.entries
      .mapNotNull { d ->
        meta(appId, d.id)
          ?.takeIf { shows(it, d, SimulatorDeviceProfile.default(d)) }
          ?.let { d.id to it.takenAtEpochMillis }
      }
      .toMap()

  /** When each of [appId]'s shots was taken, by [name], every display's; empty when none. */
  fun shots(appId: String): Map<String, Long> =
    SimulatorDeviceProfile.ALL.mapNotNull { p ->
        val name = name(p.device, p) ?: return@mapNotNull null
        meta(appId, name)?.takeIf { shows(it, p.device, p) }?.let { name to it.takenAtEpochMillis }
      }
      .toMap()

  /** [appId]'s startup screen on [device]'s [profile], as PNG bytes; null when there is none. */
  fun png(
    appId: String,
    device: SimulatorDevice,
    profile: SimulatorDeviceProfile = SimulatorDeviceProfile.default(device),
  ): ByteArray? {
    if (!SimulatorAppRegistry.isAppId(appId)) return null
    val name = name(device, profile) ?: return null
    // A shot of another display kept under this name (the default's, before it changed) is none.
    if (meta(appId, name)?.let { shows(it, device, profile) } == false) return null
    val file = File(File(root, appId), "$name.png")
    return if (file.isFile) runCatching { file.readBytes() }.getOrNull() else null
  }

  internal fun store(
    appId: String,
    version: String?,
    frame: SimulatorSessions.Frame,
    profile: SimulatorDeviceProfile = SimulatorDeviceProfile.default(frame.device),
  ) {
    val name = requireNotNull(name(frame.device, profile)) { "no shot of ${profile.id} is kept" }
    val bytes = Base64.getDecoder().decode(frame.pngBase64)
    val image = ImageIO.read(bytes.inputStream()) ?: error("not an image (${frame.codec})")
    val png = encode(scale(image))
    val dir = File(root, appId).apply { mkdirs() }
    val meta = Meta(version, clock(), profile.id)
    write(File(dir, "$name.png"), png)
    write(File(dir, "$name.json"), META_JSON.encodeToString(Meta.serializer(), meta).toByteArray())
    metas[key(appId, name)] = meta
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

  private fun meta(appId: String, name: String): Meta? =
    metas[key(appId, name)]
      ?: run {
        val file = File(File(root, appId), "$name.json")
        if (!file.isFile || !File(file.parentFile, "$name.png").isFile) return null
        runCatching { META_JSON.decodeFromString(Meta.serializer(), file.readText()) }
          .getOrNull()
          ?.also { metas[key(appId, name)] = it }
      }

  private fun key(appId: String, name: String) = "$appId/$name"

  /** Whether [meta]'s shot is of [profile]: one kept before profiles were recorded may not be. */
  private fun shows(meta: Meta, device: SimulatorDevice, profile: SimulatorDeviceProfile): Boolean =
    (meta.profile ?: LEGACY_DEFAULTS[device] ?: SimulatorDeviceProfile.default(device).id) ==
      profile.id

  override fun close() {
    executor.shutdownNow()
  }

  companion object {
    /**
     * Each device's default display when shots did not record theirs, where it has changed since:
     * the phone's was the small phone, now `phone-small`.
     */
    private val LEGACY_DEFAULTS = mapOf(SimulatorDevice.PHONE to "phone-small")

    /**
     * The file name [device]'s shot on [profile] is kept under: the device's id for its default
     * display (as before there was one per display), else the profile's id. Null for a profile that
     * is not [device]'s or not one of [SimulatorDeviceProfile.ALL], which is never kept.
     */
    fun name(device: SimulatorDevice, profile: SimulatorDeviceProfile): String? =
      when {
        profile.device != device || profile !in SimulatorDeviceProfile.ALL -> null
        profile == SimulatorDeviceProfile.default(device) -> device.id
        else -> profile.id
      }

    /**
     * The device and display a shot's [name] stands for: a device's id for its default display,
     * else a profile's id. Null for neither.
     */
    fun named(name: String): Pair<SimulatorDevice, SimulatorDeviceProfile>? {
      SimulatorDevice.of(name)?.let {
        return it to SimulatorDeviceProfile.default(it)
      }
      val profile = SimulatorDeviceProfile.ALL.firstOrNull { it.id == name } ?: return null
      return profile.device to profile
    }
  }
}

private val META_JSON = Json { ignoreUnknownKeys = true }
