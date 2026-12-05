package ee.schimke.composeai.simulator.scenario

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.GradientPaint
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** Output directory layout for Play Store screenshots. */
enum class StoreLayout {
  /** `fastlane/metadata/android/<locale>/images/<deviceDir>/<name>.png` */
  FASTLANE,

  /** `play/listings/<locale>/graphics/<deviceDir>/<name>.png` (Gradle Play Publisher) */
  GPP;

  companion object {
    fun parse(raw: String?): StoreLayout =
      when (raw?.trim()?.lowercase()) {
        null,
        "",
        "fastlane" -> FASTLANE
        "gpp",
        "play",
        "gradle-play-publisher" -> GPP
        else ->
          throw IllegalArgumentException("unknown store layout '$raw' (expected fastlane or gpp)")
      }
  }
}

/** Play Store device class: directory name in fastlane/GPP and canonical canvas dimensions. */
enum class StoreDeviceClass(
  val fastlaneDir: String,
  val gppDir: String,
  val targetWidth: Int,
  val targetHeight: Int,
  val round: Boolean = false,
) {
  PHONE("phoneScreenshots", "phone-screenshots", 1080, 1920),
  SEVEN_INCH("sevenInchScreenshots", "seven-inch-screenshots", 1200, 1920),
  TEN_INCH("tenInchScreenshots", "ten-inch-screenshots", 1600, 2560),
  WEAR("wearScreenshots", "wear-screenshots", 450, 450, round = true),
  TV("tvScreenshots", "tv-screenshots", 1920, 1080),
  AUTO("autoScreenshots", "auto-screenshots", 1280, 720);

  companion object {
    fun fromDevice(device: String?, width: Int = 0, height: Int = 0): StoreDeviceClass {
      return when (device?.trim()?.lowercase()) {
        "phone",
        "foldable",
        "foldable-folded" -> PHONE
        "tablet7",
        "seveninch",
        "7inch",
        "7-inch" -> SEVEN_INCH
        "tablet",
        "tablet10",
        "teninch",
        "10inch",
        "10-inch",
        "desktop" -> TEN_INCH
        "wear",
        "watch" -> WEAR
        "tv" -> TV
        "auto",
        "car" -> AUTO
        null,
        "" -> {
          if (width > 0 && height > 0 && width == height && width <= 600) WEAR
          else if (width >= 1000 && width > height) TEN_INCH else PHONE
        }
        else -> PHONE
      }
    }
  }
}

/** Configuration for a scenario's `store:` section (or CLI store screenshot flags). */
data class StoreConfig(
  val layout: StoreLayout = StoreLayout.FASTLANE,
  val outDir: File? = null,
  val frame: Boolean = true,
  val background: Color = Color(0x1A, 0x1C, 0x1E),
  val captionColor: Color = Color.WHITE,
  /** `locale -> (shotName -> caption)`. */
  val captions: Map<String, Map<String, String>> = emptyMap(),
  val demoState: Boolean = true,
) {
  /** Resolves the output root directory given [baseOutDir] (the scenario/matrix report root). */
  fun resolveOutRoot(baseOutDir: File): File =
    outDir
      ?: when (layout) {
        StoreLayout.FASTLANE -> File(baseOutDir, "fastlane/metadata/android")
        StoreLayout.GPP -> File(baseOutDir, "play/listings")
      }

  companion object {
    fun parse(obj: JsonObject?, baseDir: File?, files: Boolean): StoreConfig {
      if (obj == null) return StoreConfig()
      val layout = StoreLayout.parse((obj["layout"] as? JsonPrimitive)?.contentOrNull)
      val outDir =
        (obj["out"] as? JsonPrimitive)
          ?.contentOrNull
          ?.takeIf { it.isNotBlank() }
          ?.let { raw ->
            require(files) { "store.out names a file path, which this runner does not allow" }
            val f = File(raw)
            if (f.isAbsolute || baseDir == null) f else File(baseDir, raw)
          }
      val frame = (obj["frame"] as? JsonPrimitive)?.booleanOrNull ?: true
      val background =
        parseColor((obj["background"] as? JsonPrimitive)?.contentOrNull) ?: Color(0x1A, 0x1C, 0x1E)
      val captionColor =
        parseColor((obj["captionColor"] as? JsonPrimitive)?.contentOrNull) ?: Color.WHITE
      val demoState = (obj["demoState"] as? JsonPrimitive)?.booleanOrNull ?: true
      val captions = parseCaptions(obj["captions"], baseDir, files)
      return StoreConfig(
        layout = layout,
        outDir = outDir,
        frame = frame,
        background = background,
        captionColor = captionColor,
        captions = captions,
        demoState = demoState,
      )
    }

    private fun parseCaptions(
      el: kotlinx.serialization.json.JsonElement?,
      baseDir: File?,
      files: Boolean,
    ): Map<String, Map<String, String>> {
      return when (el) {
        null -> emptyMap()
        is JsonObject -> captionsFromObject(el)
        is JsonPrimitive -> {
          val raw = el.contentOrNull ?: return emptyMap()
          require(files) { "store.captions names a file, which this runner does not read" }
          val file =
            File(raw).let { if (it.isAbsolute || baseDir == null) it else File(baseDir, raw) }
          require(file.isFile) { "store.captions file not found: $file" }
          val text = file.readText()
          val obj =
            if (
              file.extension.equals("json", ignoreCase = true) || text.trimStart().startsWith("{")
            ) {
              Json.parseToJsonElement(text).jsonObject
            } else {
              ScenarioRunner.parseYamlObject(text)
            }
          captionsFromObject(obj)
        }
        else -> throw IllegalArgumentException("store.captions must be a file path or locale map")
      }
    }

    private fun captionsFromObject(obj: JsonObject): Map<String, Map<String, String>> {
      val out = LinkedHashMap<String, Map<String, String>>()
      for ((locale, value) in obj) {
        val shots = value as? JsonObject ?: continue
        val map = LinkedHashMap<String, String>()
        for ((shot, text) in shots) {
          (text as? JsonPrimitive)?.contentOrNull?.let { map[shot] = it }
        }
        out[locale] = map
      }
      return out
    }

    internal fun parseColor(hex: String?): Color? {
      if (hex.isNullOrBlank()) return null
      val clean = hex.trim().removePrefix("#")
      return runCatching {
        when (clean.length) {
          6 -> Color(clean.toInt(16))
          8 -> {
            val v = clean.toLong(16)
            Color(
              ((v shr 16) and 0xFF).toInt(),
              ((v shr 8) and 0xFF).toInt(),
              (v and 0xFF).toInt(),
              ((v shr 24) and 0xFF).toInt(),
            )
          }
          else -> null
        }
      }
        .getOrNull()
    }
  }
}

/** Renders and writes Play Store screenshots in fastlane or Gradle Play Publisher layouts. */
object StoreScreenshots {

  /** Computes the destination PNG file for [shotName] under [outRoot]. */
  fun outputFile(
    outRoot: File,
    layout: StoreLayout,
    locale: String,
    deviceClass: StoreDeviceClass,
    shotName: String,
  ): File {
    val safeShot = shotName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "shot" }
    val cleanLocale = locale.ifBlank { "en-US" }
    val rel =
      when (layout) {
        StoreLayout.FASTLANE -> "$cleanLocale/images/${deviceClass.fastlaneDir}/$safeShot.png"
        StoreLayout.GPP -> "$cleanLocale/graphics/${deviceClass.gppDir}/$safeShot.png"
      }
    return File(outRoot, rel)
  }

  /** Looks up the localized caption for [shotName] in [locale], preferring [inlineCaption]. */
  fun resolveCaption(
    captions: Map<String, Map<String, String>>,
    locale: String,
    shotName: String,
    inlineCaption: String? = null,
  ): String? {
    if (!inlineCaption.isNullOrBlank()) return inlineCaption
    if (captions.isEmpty()) return null
    val normalized = locale.replace('_', '-')
    captions[normalized]?.get(shotName)?.let {
      return it
    }
    captions.entries
      .firstOrNull { it.key.replace('_', '-').equals(normalized, ignoreCase = true) }
      ?.value
      ?.get(shotName)
      ?.let {
        return it
      }
    val lang = normalized.substringBefore('-')
    captions[lang]?.get(shotName)?.let {
      return it
    }
    captions["default"]?.get(shotName)?.let {
      return it
    }
    captions["en-US"]?.get(shotName)?.let {
      return it
    }
    captions["en"]?.get(shotName)?.let {
      return it
    }
    return null
  }

  /**
   * Composes a Play Store image: optionally renders [screenshot] inside a clean device frame with
   * an optional localized [caption] above it.
   */
  fun compose(
    screenshot: BufferedImage,
    deviceClass: StoreDeviceClass,
    frame: Boolean,
    caption: String?,
    background: Color = Color(0x1A, 0x1C, 0x1E),
    captionColor: Color = Color.WHITE,
  ): BufferedImage {
    if (!frame && caption.isNullOrBlank()) return screenshot

    val landscapeShot = screenshot.width > screenshot.height
    val canvasW =
      if (landscapeShot && deviceClass.targetWidth < deviceClass.targetHeight)
        deviceClass.targetHeight
      else deviceClass.targetWidth
    val canvasH =
      if (landscapeShot && deviceClass.targetWidth < deviceClass.targetHeight)
        deviceClass.targetWidth
      else deviceClass.targetHeight

    val out = BufferedImage(canvasW, canvasH, BufferedImage.TYPE_INT_ARGB)
    val g = out.createGraphics()
    try {
      g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
      g.setRenderingHint(
        RenderingHints.KEY_TEXT_ANTIALIASING,
        RenderingHints.VALUE_TEXT_ANTIALIAS_ON,
      )
      g.setRenderingHint(
        RenderingHints.KEY_INTERPOLATION,
        RenderingHints.VALUE_INTERPOLATION_BICUBIC,
      )
      g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)

      // Subtle vertical gradient background.
      val topColor = background
      val bottomColor =
        Color(
          (background.red * 0.82).roundToInt().coerceIn(0, 255),
          (background.green * 0.82).roundToInt().coerceIn(0, 255),
          (background.blue * 0.82).roundToInt().coerceIn(0, 255),
        )
      g.paint = GradientPaint(0f, 0f, topColor, 0f, canvasH.toFloat(), bottomColor)
      g.fillRect(0, 0, canvasW, canvasH)

      var topMargin = (canvasH * 0.06).roundToInt()
      val sideMargin = (canvasW * 0.08).roundToInt()
      val bottomMargin = (canvasH * 0.06).roundToInt()

      if (!caption.isNullOrBlank()) {
        val captionHeight = drawCaption(g, caption, canvasW, topMargin, sideMargin, captionColor)
        topMargin += captionHeight + (canvasH * 0.035).roundToInt()
      }

      val availW = (canvasW - sideMargin * 2).coerceAtLeast(64)
      val availH = (canvasH - topMargin - bottomMargin).coerceAtLeast(64)
      val bezel = if (frame) (min(availW, availH) * 0.032).roundToInt().coerceIn(8, 36) else 0
      val innerAvailW = (availW - bezel * 2).coerceAtLeast(32)
      val innerAvailH = (availH - bezel * 2).coerceAtLeast(32)

      val scale =
        min(
          innerAvailW.toDouble() / screenshot.width.coerceAtLeast(1),
          innerAvailH.toDouble() / screenshot.height.coerceAtLeast(1),
        )
      val drawW = (screenshot.width * scale).roundToInt().coerceAtLeast(1)
      val drawH = (screenshot.height * scale).roundToInt().coerceAtLeast(1)
      val drawX = (canvasW - drawW) / 2
      val drawY = topMargin + (availH - (drawH + bezel * 2)) / 2 + bezel

      if (frame) {
        val outerX = (drawX - bezel).toDouble()
        val outerY = (drawY - bezel).toDouble()
        val outerW = (drawW + bezel * 2).toDouble()
        val outerH = (drawH + bezel * 2).toDouble()

        if (deviceClass.round) {
          val shadow = Ellipse2D.Double(outerX, outerY + bezel * 0.4, outerW, outerH)
          g.color = Color(0, 0, 0, 90)
          g.fill(shadow)

          val outer = Ellipse2D.Double(outerX, outerY, outerW, outerH)
          g.color = Color(0x11, 0x12, 0x14)
          g.fill(outer)
          g.color = Color(255, 255, 255, 45)
          g.stroke = BasicStroke(2f)
          g.draw(outer)

          val inner =
            Ellipse2D.Double(drawX.toDouble(), drawY.toDouble(), drawW.toDouble(), drawH.toDouble())
          g.clip = inner
          g.drawImage(screenshot, drawX, drawY, drawW, drawH, null)
        } else {
          val outerArc = (min(outerW, outerH) * 0.11).coerceIn(20.0, 96.0)
          val innerArc = (outerArc - bezel * 1.1).coerceAtLeast(8.0)

          val shadow =
            RoundRectangle2D.Double(
              outerX,
              outerY + bezel * 0.45,
              outerW,
              outerH,
              outerArc,
              outerArc,
            )
          g.color = Color(0, 0, 0, 90)
          g.fill(shadow)

          val outer = RoundRectangle2D.Double(outerX, outerY, outerW, outerH, outerArc, outerArc)
          g.color = Color(0x11, 0x12, 0x14)
          g.fill(outer)
          g.color = Color(255, 255, 255, 45)
          g.stroke = BasicStroke(2f)
          g.draw(outer)

          val inner =
            RoundRectangle2D.Double(
              drawX.toDouble(),
              drawY.toDouble(),
              drawW.toDouble(),
              drawH.toDouble(),
              innerArc,
              innerArc,
            )
          g.clip = inner
          g.drawImage(screenshot, drawX, drawY, drawW, drawH, null)
        }
      } else {
        g.drawImage(screenshot, drawX, drawY, drawW, drawH, null)
      }
    } finally {
      g.dispose()
    }
    return out
  }

  /** Writes [image] to [destination], creating parent directories. */
  fun writePng(image: BufferedImage, destination: File): File {
    destination.absoluteFile.parentFile?.mkdirs()
    ImageIO.write(image, "png", destination)
    return destination
  }

  /** Best-effort demo state for clean store screenshots: 100% battery, Wi-Fi, 12:00 clock. */
  fun applyDemoState(transport: ScenarioRunner.Transport, device: String?) {
    fun trySend(cmd: String, body: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) {
      runCatching {
        transport.send(
          buildJsonObject {
            put("cmd", cmd)
            device?.let { put("device", it) }
            body()
          },
        )
      }
    }
    trySend("battery") {
      put("level", 100)
      put("charging", false)
    }
    trySend("network") { put("mode", "wifi") }
    trySend("clock") {
      put("time", "2026-06-01T12:00:00Z")
      put("frozen", true)
    }
  }

  private fun drawCaption(
    g: Graphics2D,
    caption: String,
    canvasW: Int,
    topY: Int,
    sideMargin: Int,
    color: Color,
  ): Int {
    val fontSize = (canvasW * 0.052).roundToInt().coerceIn(22, 68)
    g.font = Font(Font.SANS_SERIF, Font.BOLD, fontSize)
    g.color = color
    val fm = g.fontMetrics
    val maxWidth = (canvasW - sideMargin * 2).coerceAtLeast(100)
    val lines = wrapLines(caption, fm, maxWidth)
    val lineHeight = (fm.height * 1.15).roundToInt()
    var y = topY + fm.ascent
    for (line in lines) {
      val lineW = fm.stringWidth(line)
      g.drawString(line, (canvasW - lineW) / 2, y)
      y += lineHeight
    }
    return lines.size * lineHeight
  }

  private fun wrapLines(text: String, fm: java.awt.FontMetrics, maxWidth: Int): List<String> {
    val out = mutableListOf<String>()
    for (paragraph in text.lines()) {
      val words = paragraph.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
      if (words.isEmpty()) continue
      val current = StringBuilder(words.first())
      for (word in words.drop(1)) {
        val candidate = "$current $word"
        if (fm.stringWidth(candidate) <= maxWidth) {
          current.append(' ').append(word)
        } else {
          out += current.toString()
          current.clear().append(word)
        }
      }
      out += current.toString()
    }
    return out
  }
}
