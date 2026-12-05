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
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** Output directory layout for Play Store screenshots. */
enum class StoreLayout {
  /** `fastlane/metadata/android/<locale>/images/<deviceDir>/<name>.png` */
  FASTLANE,

  /**
   * `<module>/src/<variant>/play/listings/<locale>/graphics/<deviceDir>/<name>.png` (Gradle Play
   * Publisher / AGPP, `com.github.triplet.play`).
   */
  GPP;

  /** Default output root under a project directory [projectDir]. */
  fun defaultProjectOutRoot(
    projectDir: File,
    module: String = "app",
    variant: String = "main",
  ): File =
    when (this) {
      FASTLANE -> File(projectDir, "fastlane/metadata/android")
      GPP -> File(projectDir, "$module/src/$variant/play/listings")
    }

  companion object {
    fun parse(raw: String?): StoreLayout =
      when (raw?.trim()?.lowercase()) {
        null,
        "",
        "fastlane" -> FASTLANE
        "gpp",
        "agpp",
        "play",
        "gradle-play-publisher" -> GPP
        else ->
          throw IllegalArgumentException(
            "unknown store layout '$raw' (expected fastlane, gpp, or agpp)",
          )
      }

    /** Infers the layout of an existing store directory tree, or null if ambiguous. */
    fun detect(root: File): StoreLayout? {
      if (root.isDirectory) {
        val children = root.listFiles()?.filter { it.isDirectory }.orEmpty()
        if (children.any { File(it, "images").isDirectory }) return FASTLANE
        if (children.any { File(it, "graphics").isDirectory }) return GPP
      }
      val normalized = root.path.replace('\\', '/').lowercase()
      return when {
        "fastlane/metadata" in normalized -> FASTLANE
        "play/listings" in normalized -> GPP
        else -> null
      }
    }
  }
}

/**
 * Play Store device class: directory names in fastlane `supply` and Gradle Play Publisher (AGPP),
 * canonical canvas dimensions, and Google Play Console form-factor requirements.
 */
enum class StoreDeviceClass(
  val fastlaneDir: String,
  val gppDir: String,
  val targetWidth: Int,
  val targetHeight: Int,
  val round: Boolean = false,
  /** Whether device framing is enabled by default when `store.frame` is omitted. */
  val defaultFrame: Boolean = true,
  /** Whether Google Play permits device frames and marketing captions on this form factor. */
  val allowsFrame: Boolean = true,
  /** Minimum pixel length of either side accepted by Google Play. */
  val minSide: Int = 320,
  /** Maximum pixel length of either side accepted by Google Play. */
  val maxSide: Int = 3840,
  /** Maximum `longSide / shortSide` ratio accepted by Google Play (1.0 = exact 1:1 square). */
  val maxAspectRatio: Double = 2.0,
  /** Minimum screenshots Google Play requires when publishing on this form factor. */
  val minCount: Int = 0,
  /** Maximum screenshots Google Play accepts per locale for this form factor. */
  val maxCount: Int = 8,
) {
  PHONE("phoneScreenshots", "phone-screenshots", 1080, 1920, minCount = 2),
  SEVEN_INCH("sevenInchScreenshots", "tablet-screenshots", 1200, 1920),
  TEN_INCH("tenInchScreenshots", "large-tablet-screenshots", 1600, 2560),
  /**
   * Wear OS (Play Store WO-G5): 1:1 square, >= 384x384, circular crop on a solid black (`#000000`)
   * 24-bit opaque background, UI-only with no device frame, extra text, or transparency.
   */
  WEAR(
    fastlaneDir = "wearScreenshots",
    gppDir = "wear-screenshots",
    targetWidth = 454,
    targetHeight = 454,
    round = true,
    defaultFrame = false,
    allowsFrame = false,
    minSide = 384,
    maxSide = 3840,
    maxAspectRatio = 1.0,
    minCount = 1,
  ),
  TV(
    fastlaneDir = "tvScreenshots",
    gppDir = "tv-screenshots",
    targetWidth = 1920,
    targetHeight = 1080,
    defaultFrame = false,
    allowsFrame = false,
    minCount = 1,
  ),
  AUTO(
    fastlaneDir = "autoScreenshots",
    gppDir = "auto-screenshots",
    targetWidth = 1280,
    targetHeight = 720,
    defaultFrame = false,
    allowsFrame = false,
    minCount = 1,
  ),
  XR(
    fastlaneDir = "xrScreenshots",
    gppDir = "xr-screenshots",
    targetWidth = 2048,
    targetHeight = 1280,
    defaultFrame = false,
    allowsFrame = false,
    minCount = 4,
  );

  fun dirName(layout: StoreLayout): String =
    when (layout) {
      StoreLayout.FASTLANE -> fastlaneDir
      StoreLayout.GPP -> gppDir
    }

  companion object {
    fun fromDevice(device: String?, width: Int = 0, height: Int = 0): StoreDeviceClass {
      return when (device?.trim()?.lowercase()) {
        "phone",
        "foldable",
        "foldable-folded" -> PHONE
        "tablet7",
        "seveninch",
        "seven_inch",
        "7inch",
        "7-inch" -> SEVEN_INCH
        "tablet",
        "tablet10",
        "teninch",
        "ten_inch",
        "10inch",
        "10-inch",
        "desktop",
        "chromebook" -> TEN_INCH
        "wear",
        "watch",
        "wearos",
        "wear-os" -> WEAR
        "tv",
        "android-tv" -> TV
        "auto",
        "car",
        "automotive" -> AUTO
        "xr",
        "android-xr" -> XR
        null,
        "" -> {
          if (width > 0 && height > 0 && width == height && width <= 600) WEAR
          else if (width >= 1000 && width > height) TEN_INCH else PHONE
        }
        else -> PHONE
      }
    }

    /** Matches a fastlane or GPP screenshot subdirectory name back to its [StoreDeviceClass]. */
    fun fromDirName(dirName: String): StoreDeviceClass? =
      entries.firstOrNull {
        it.fastlaneDir.equals(dirName, ignoreCase = true) ||
          it.gppDir.equals(dirName, ignoreCase = true)
      }
        ?: when (dirName.lowercase()) {
          "seven-inch-screenshots" -> SEVEN_INCH
          "ten-inch-screenshots" -> TEN_INCH
          else -> null
        }
  }
}

/** Configuration for a scenario's `store:` section (or CLI store screenshot flags). */
data class StoreConfig(
  val layout: StoreLayout = StoreLayout.FASTLANE,
  val outDir: File? = null,
  /**
   * Explicit device framing override, or `null` to use each form factor's Play-compliant default
   * (`true` for phone/tablets, `false` for Wear OS/TV/Auto/XR).
   */
  val frame: Boolean? = null,
  val background: Color = Color(0x1A, 0x1C, 0x1E),
  val captionColor: Color = Color.WHITE,
  /** `locale -> (shotName -> caption)`. */
  val captions: Map<String, Map<String, String>> = emptyMap(),
  val demoState: Boolean = true,
  /** When true, prune stale image files from updated screenshot directories. */
  val clean: Boolean = false,
  /** Optional Android module name for GPP/AGPP layout (default `app`). */
  val module: String? = null,
  /** Optional Android source-set variant for GPP/AGPP layout (default `main`). */
  val variant: String? = null,
) {
  /** Resolves the output root directory given [baseOutDir] (the scenario/matrix report root). */
  fun resolveOutRoot(baseOutDir: File): File =
    outDir
      ?: when (layout) {
        StoreLayout.FASTLANE -> File(baseOutDir, "fastlane/metadata/android")
        StoreLayout.GPP ->
          if (!module.isNullOrBlank()) {
            File(baseOutDir, "$module/src/${variant?.ifBlank { null } ?: "main"}/play/listings")
          } else {
            File(baseOutDir, "play/listings")
          }
      }

  /**
   * Resolves whether framing is enabled for [deviceClass], honoring [shotOverride] then [frame].
   */
  fun effectiveFrame(deviceClass: StoreDeviceClass, shotOverride: Boolean? = null): Boolean =
    shotOverride ?: frame ?: deviceClass.defaultFrame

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
      val frame = (obj["frame"] as? JsonPrimitive)?.booleanOrNull
      val background =
        parseColor((obj["background"] as? JsonPrimitive)?.contentOrNull) ?: Color(0x1A, 0x1C, 0x1E)
      val captionColor =
        parseColor((obj["captionColor"] as? JsonPrimitive)?.contentOrNull) ?: Color.WHITE
      val demoState = (obj["demoState"] as? JsonPrimitive)?.booleanOrNull ?: true
      val clean = (obj["clean"] as? JsonPrimitive)?.booleanOrNull ?: false
      val module = (obj["module"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
      val variant = (obj["variant"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
      val captions = parseCaptions(obj["captions"], baseDir, files)
      return StoreConfig(
        layout = layout,
        outDir = outDir,
        frame = frame,
        background = background,
        captionColor = captionColor,
        captions = captions,
        demoState = demoState,
        clean = clean,
        module = module,
        variant = variant,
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

/**
 * Renders, validates, and syncs Play Store screenshots in fastlane `supply` and Gradle Play
 * Publisher (AGPP) layouts.
 */
object StoreScreenshots {

  /** Maximum screenshot file size accepted by Google Play Console (8 MB). */
  const val MAX_FILE_BYTES: Long = 8L * 1024L * 1024L

  enum class IssueSeverity {
    ERROR,
    WARNING,
  }

  data class ValidationIssue(
    val severity: IssueSeverity,
    val file: File?,
    val message: String,
  ) {
    fun toJson(): JsonObject = buildJsonObject {
      put("severity", severity.name.lowercase())
      file?.let { put("file", it.path) }
      put("message", message)
    }
  }

  data class ValidationReport(
    val root: File,
    val layout: StoreLayout,
    val checkedFiles: Int,
    val issues: List<ValidationIssue>,
  ) {
    val ok: Boolean
      get() = issues.none { it.severity == IssueSeverity.ERROR }

    val errors: List<ValidationIssue>
      get() = issues.filter { it.severity == IssueSeverity.ERROR }

    val warnings: List<ValidationIssue>
      get() = issues.filter { it.severity == IssueSeverity.WARNING }

    fun toJson(): JsonObject = buildJsonObject {
      put("ok", ok)
      put("root", root.absolutePath)
      put("layout", layout.name.lowercase())
      put("checkedFiles", checkedFiles)
      put("errorCount", errors.size)
      put("warningCount", warnings.size)
      put("issues", buildJsonArray { issues.forEach { add(it.toJson()) } })
    }
  }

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
   * Composes a Google Play-compliant 24-bit opaque RGB image ([BufferedImage.TYPE_INT_RGB], no
   * alpha channel) for [deviceClass]:
   * - **Wear OS (`round = true`, `frame = false`)**: 1:1 square (>= 384px) with the watch UI
   *   circular-cropped onto a solid `#000000` black background, no device frame or caption.
   * - **UI-only form factors (TV, Auto, XR) or unframed phone/tablet**: flattened to 24-bit opaque
   *   RGB with dimensions clamped into Google Play's `[minSide, maxSide]` bounds.
   * - **Framed phone/tablet (`frame = true` or captioned)**: renders [screenshot] inside a clean
   *   device frame with an optional localized [caption] above it on a 24-bit opaque canvas.
   */
  fun compose(
    screenshot: BufferedImage,
    deviceClass: StoreDeviceClass,
    frame: Boolean = deviceClass.defaultFrame,
    caption: String? = null,
    background: Color = Color(0x1A, 0x1C, 0x1E),
    captionColor: Color = Color.WHITE,
  ): BufferedImage {
    // Wear OS Play Store requirement (WO-G5): 1:1 square, circular crop over solid opaque black
    // background, no bezel/frame, no extra text, no alpha channel.
    if (deviceClass.round && !frame) {
      return composeWearCircularOnBlack(screenshot, deviceClass)
    }

    val effectiveCaption = if (deviceClass.allowsFrame) caption else null
    if (!frame && effectiveCaption.isNullOrBlank()) {
      return flattenToOpaqueRgb(screenshot, deviceClass)
    }

    val landscapeShot = screenshot.width > screenshot.height
    val canvasW =
      if (landscapeShot && deviceClass.targetWidth < deviceClass.targetHeight)
        deviceClass.targetHeight
      else deviceClass.targetWidth
    val canvasH =
      if (landscapeShot && deviceClass.targetWidth < deviceClass.targetHeight)
        deviceClass.targetWidth
      else deviceClass.targetHeight

    val out = BufferedImage(canvasW, canvasH, BufferedImage.TYPE_INT_RGB)
    val g = out.createGraphics()
    try {
      applyQualityHints(g)

      // Subtle vertical gradient background (opaque 24-bit RGB).
      val topColor = Color(background.red, background.green, background.blue)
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

      if (!effectiveCaption.isNullOrBlank()) {
        val captionHeight =
          drawCaption(g, effectiveCaption, canvasW, topMargin, sideMargin, captionColor)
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
          g.color = Color.BLACK
          g.fill(inner)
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
          g.color = Color.BLACK
          g.fill(inner)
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

  /**
   * Wear OS Play Store format: 1:1 square 24-bit opaque RGB PNG with a solid `#000000` black
   * background behind the circular display crop.
   */
  private fun composeWearCircularOnBlack(
    screenshot: BufferedImage,
    deviceClass: StoreDeviceClass,
  ): BufferedImage {
    val size =
      if (
        screenshot.width == screenshot.height &&
          screenshot.width in deviceClass.minSide..deviceClass.maxSide
      ) {
        screenshot.width
      } else {
        max(max(screenshot.width, screenshot.height), deviceClass.targetWidth)
          .coerceIn(deviceClass.minSide, deviceClass.maxSide)
      }
    val out = BufferedImage(size, size, BufferedImage.TYPE_INT_RGB)
    val g = out.createGraphics()
    try {
      applyQualityHints(g)
      // Solid opaque black behind the circular crop.
      g.color = Color.BLACK
      g.fillRect(0, 0, size, size)

      // Circular crop matching the round watch display.
      val circle = Ellipse2D.Double(0.0, 0.0, size.toDouble(), size.toDouble())
      g.clip = circle

      // Center-crop / scale the watch image to fill the inscribed circle cleanly.
      val scale =
        max(
          size.toDouble() / screenshot.width.coerceAtLeast(1),
          size.toDouble() / screenshot.height.coerceAtLeast(1),
        )
      val drawW = (screenshot.width * scale).roundToInt().coerceAtLeast(1)
      val drawH = (screenshot.height * scale).roundToInt().coerceAtLeast(1)
      val drawX = (size - drawW) / 2
      val drawY = (size - drawH) / 2
      g.drawImage(screenshot, drawX, drawY, drawW, drawH, null)
    } finally {
      g.dispose()
    }
    return out
  }

  /** Flattens [screenshot] to 24-bit opaque RGB and clamps dimensions into Play Store bounds. */
  private fun flattenToOpaqueRgb(
    screenshot: BufferedImage,
    deviceClass: StoreDeviceClass,
  ): BufferedImage {
    var w = screenshot.width.coerceAtLeast(1)
    var h = screenshot.height.coerceAtLeast(1)
    val shortSide = min(w, h)
    val longSide = max(w, h)
    val scale =
      when {
        shortSide < deviceClass.minSide -> deviceClass.minSide.toDouble() / shortSide
        longSide > deviceClass.maxSide -> deviceClass.maxSide.toDouble() / longSide
        else -> 1.0
      }
    if (scale != 1.0) {
      w = (w * scale).roundToInt().coerceIn(deviceClass.minSide, deviceClass.maxSide)
      h = (h * scale).roundToInt().coerceIn(deviceClass.minSide, deviceClass.maxSide)
    }
    val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
    val g = out.createGraphics()
    try {
      applyQualityHints(g)
      g.color = Color.BLACK
      g.fillRect(0, 0, w, h)
      g.drawImage(screenshot, 0, 0, w, h, null)
    } finally {
      g.dispose()
    }
    return out
  }

  private fun applyQualityHints(g: Graphics2D) {
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
    g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
  }

  /** Writes [image] to [destination] as a 24-bit opaque PNG, creating parent directories. */
  fun writePng(image: BufferedImage, destination: File): File {
    destination.absoluteFile.parentFile?.mkdirs()
    val opaque =
      if (image.colorModel.hasAlpha()) {
        BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB).also { rgb ->
          val g = rgb.createGraphics()
          try {
            g.color = Color.BLACK
            g.fillRect(0, 0, image.width, image.height)
            g.drawImage(image, 0, 0, null)
          } finally {
            g.dispose()
          }
        }
      } else {
        image
      }
    ImageIO.write(opaque, "png", destination)
    return destination
  }

  /**
   * Deletes stale screenshot image files in [dir] that are not in [keepFiles]. Returns the list of
   * deleted files.
   */
  fun cleanStale(dir: File, keepFiles: Set<File>): List<File> {
    if (!dir.isDirectory) return emptyList()
    val keepCanonical = keepFiles.map { it.canonicalFile }.toSet()
    val deleted = mutableListOf<File>()
    for (file in dir.listFiles().orEmpty()) {
      if (!file.isFile) continue
      val ext = file.extension.lowercase()
      if (ext !in IMAGE_EXTENSIONS) continue
      if (file.canonicalFile !in keepCanonical) {
        if (file.delete()) deleted += file
      }
    }
    return deleted
  }

  /** Validates a single screenshot [file] against Google Play's rules for [deviceClass]. */
  fun validateImage(file: File, deviceClass: StoreDeviceClass): List<ValidationIssue> {
    val issues = mutableListOf<ValidationIssue>()
    if (!file.isFile) {
      issues += ValidationIssue(IssueSeverity.ERROR, file, "screenshot file not found")
      return issues
    }
    val sizeBytes = file.length()
    if (sizeBytes > MAX_FILE_BYTES) {
      issues +=
        ValidationIssue(
          IssueSeverity.ERROR,
          file,
          "file size ${sizeBytes / (1024 * 1024)} MB exceeds Google Play's 8 MB limit",
        )
    }
    val image =
      runCatching { ImageIO.read(file) }.getOrNull()
        ?: run {
          issues += ValidationIssue(IssueSeverity.ERROR, file, "unreadable image file")
          return issues
        }
    if (image.colorModel.hasAlpha()) {
      issues +=
        ValidationIssue(
          IssueSeverity.ERROR,
          file,
          "image has an alpha channel; Google Play requires 24-bit PNG (no alpha) or JPEG",
        )
    }
    val w = image.width
    val h = image.height
    if (w < deviceClass.minSide || h < deviceClass.minSide) {
      issues +=
        ValidationIssue(
          IssueSeverity.ERROR,
          file,
          "${w}x${h} is smaller than ${deviceClass.name}'s minimum ${deviceClass.minSide}px",
        )
    }
    if (w > deviceClass.maxSide || h > deviceClass.maxSide) {
      issues +=
        ValidationIssue(
          IssueSeverity.ERROR,
          file,
          "${w}x${h} exceeds ${deviceClass.name}'s maximum ${deviceClass.maxSide}px",
        )
    }
    val shortSide = min(w, h).coerceAtLeast(1)
    val longSide = max(w, h)
    val ratio = longSide.toDouble() / shortSide.toDouble()
    if (ratio > deviceClass.maxAspectRatio + 1e-6) {
      val expected =
        if (deviceClass.maxAspectRatio == 1.0) "1:1 square"
        else "<= ${deviceClass.maxAspectRatio}:1"
      issues +=
        ValidationIssue(
          IssueSeverity.ERROR,
          file,
          "${w}x${h} has aspect ratio ${"%.2f".format(ratio)}:1; ${deviceClass.name} requires $expected",
        )
    }
    if (deviceClass == StoreDeviceClass.WEAR) {
      val tolerance = if (file.extension.lowercase() in setOf("jpg", "jpeg")) 8 else 0
      val corners = listOf(0 to 0, (w - 1) to 0, 0 to (h - 1), (w - 1) to (h - 1))
      val nonBlackCorner = corners.firstOrNull { (cx, cy) ->
        val rgb = image.getRGB(cx, cy)
        val r = (rgb shr 16) and 0xFF
        val gr = (rgb shr 8) and 0xFF
        val b = rgb and 0xFF
        r > tolerance || gr > tolerance || b > tolerance
      }
      if (nonBlackCorner != null) {
        issues +=
          ValidationIssue(
            IssueSeverity.ERROR,
            file,
            "Wear OS screenshot corner (${nonBlackCorner.first}, ${nonBlackCorner.second}) is not solid black (#000000); Play Store requires a solid black background behind the circular crop",
          )
      }
    }
    return issues
  }

  /**
   * Validates an entire fastlane (`fastlane/metadata/android`) or GPP (`play/listings`) directory
   * tree against Google Play Console form-factor rules.
   */
  fun validateDirectory(
    root: File,
    layout: StoreLayout = StoreLayout.detect(root) ?: StoreLayout.FASTLANE,
  ): ValidationReport {
    val issues = mutableListOf<ValidationIssue>()
    var checked = 0
    if (!root.isDirectory) {
      issues += ValidationIssue(IssueSeverity.ERROR, root, "store directory does not exist")
      return ValidationReport(root, layout, 0, issues)
    }
    val containerName =
      when (layout) {
        StoreLayout.FASTLANE -> "images"
        StoreLayout.GPP -> "graphics"
      }
    val localeDirs = root.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }.orEmpty()
    for (localeDir in localeDirs) {
      val mediaDir = File(localeDir, containerName)
      if (!mediaDir.isDirectory) continue
      val deviceDirs =
        mediaDir.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }.orEmpty()
      for (deviceDir in deviceDirs) {
        val deviceClass = StoreDeviceClass.fromDirName(deviceDir.name) ?: continue
        val expectedDir = deviceClass.dirName(layout)
        if (!deviceDir.name.equals(expectedDir, ignoreCase = false)) {
          issues +=
            ValidationIssue(
              IssueSeverity.ERROR,
              deviceDir,
              "directory '${deviceDir.name}' does not match ${layout.name} expected name '$expectedDir'",
            )
        }
        val images =
          deviceDir
            .listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in IMAGE_EXTENSIONS }
            ?.sortedBy { it.name }
            .orEmpty()
        if (images.size > deviceClass.maxCount) {
          issues +=
            ValidationIssue(
              IssueSeverity.ERROR,
              deviceDir,
              "${images.size} screenshots in ${localeDir.name}/${deviceDir.name} exceeds Google Play's maximum of ${deviceClass.maxCount}",
            )
        } else if (images.isNotEmpty() && images.size < deviceClass.minCount) {
          issues +=
            ValidationIssue(
              IssueSeverity.WARNING,
              deviceDir,
              "${images.size} screenshot(s) in ${localeDir.name}/${deviceDir.name}; Google Play requires at least ${deviceClass.minCount} for ${deviceClass.name}",
            )
        }
        for (img in images) {
          checked++
          issues += validateImage(img, deviceClass)
        }
      }
    }
    return ValidationReport(root, layout, checked, issues)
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

  private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg")
}
