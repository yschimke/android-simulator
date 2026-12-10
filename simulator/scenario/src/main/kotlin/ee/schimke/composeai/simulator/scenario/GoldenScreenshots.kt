package ee.schimke.composeai.simulator.scenario

import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.max
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Golden screenshots for a scenario's `expect: { frame.matchesGolden: … }`: the step's frame is
 * compared with a PNG kept beside the scenario (`goldens/<scenario>/<name>.png` by default), within
 * a per-channel tolerance and a share of pixels allowed to differ, with masked regions left out.
 *
 * A golden that does not exist yet is recorded from the frame and the assertion fails, so a first
 * run in CI never passes silently; `--update-goldens` writes every golden from the run and passes.
 * A mismatch writes `<name>.diff.png` (the golden dimmed, differing pixels magenta) and
 * `<name>.golden.png` (the golden it was checked against) into the report directory's `goldens/`.
 */
object GoldenScreenshots {

  /** Where goldens are read and written, and whether this run rewrites them. */
  data class Context(
    /** The directory holding this scenario's goldens; null where files are not read. */
    val dir: File?,
    /** Rewrite each golden from the run instead of comparing. */
    val update: Boolean = false,
    /** Where diff images go: the run's report directory. */
    val reportDir: File,
  )

  /** A rectangle, in device pixels, left out of the comparison. */
  data class Mask(val x: Int, val y: Int, val width: Int, val height: Int) {
    fun contains(px: Int, py: Int): Boolean =
      px >= x && py >= y && px < x + width && py < y + height
  }

  data class Options(
    /** The golden's name: `<name>.png` in the golden directory. */
    val name: String,
    /** The largest per-channel difference (0–255) that still counts as the same pixel. */
    val tolerance: Int = 0,
    /** The share of compared pixels (0–1) that may differ. */
    val maxDiffRatio: Double = 0.0,
    /** Or a count of pixels that may differ; whichever allows more wins when both are given. */
    val maxDiffPixels: Int = 0,
    val masks: List<Mask> = emptyList(),
  ) {
    companion object {
      /**
       * `frame.matchesGolden: home` or `{ name: home, tolerance: 8, maxDiffRatio: 0.001,
       * maxDiffPixels: 20, mask: [{ x: 0, y: 0, width: 1080, height: 63 }] }`; [fallbackName] (the
       * step's `snapshot`) stands in for a missing name.
       */
      fun parse(spec: JsonElement, fallbackName: String?): Options {
        val obj = spec as? JsonObject
        val name =
          (if (obj != null) (obj["name"] as? JsonPrimitive)?.contentOrNull
            else (spec as? JsonPrimitive)?.contentOrNull)
            ?.takeIf { it.isNotBlank() } ?: fallbackName?.takeIf { it.isNotBlank() }
        require(name != null) {
          "frame.matchesGolden needs a name (or a snapshot on the same step)"
        }
        require(name.matches(SAFE_NAME)) {
          "frame.matchesGolden name '$name' may use only letters, digits, '.', '_' and '-'"
        }
        if (obj == null) return Options(name)
        val tolerance = (obj["tolerance"] as? JsonPrimitive)?.intOrNull ?: 0
        require(tolerance in 0..255) { "frame.matchesGolden tolerance must be 0..255" }
        val ratio = (obj["maxDiffRatio"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
        require(ratio in 0.0..1.0) { "frame.matchesGolden maxDiffRatio must be 0..1" }
        val pixels = (obj["maxDiffPixels"] as? JsonPrimitive)?.intOrNull ?: 0
        require(pixels >= 0) { "frame.matchesGolden maxDiffPixels must be 0 or more" }
        val masks =
          when (val m = obj["mask"]) {
            null -> emptyList()
            is JsonArray -> m.map { parseMask(it) }
            else -> listOf(parseMask(m))
          }
        return Options(name, tolerance, ratio, pixels, masks)
      }

      private fun parseMask(el: JsonElement): Mask {
        val o =
          el as? JsonObject ?: throw IllegalArgumentException("a mask is { x, y, width, height }")
        fun int(k: String): Int =
          (o[k] as? JsonPrimitive)?.intOrNull
            ?: throw IllegalArgumentException("a mask needs an integer '$k'")
        return Mask(int("x"), int("y"), int("width"), int("height"))
      }
    }
  }

  data class Comparison(
    val sameSize: Boolean,
    val comparedPixels: Int,
    val diffPixels: Int,
    val maxChannelDelta: Int,
    /** The golden dimmed to grey with each differing pixel magenta; null when sizes differ. */
    val diffImage: BufferedImage?,
  ) {
    val diffRatio: Double
      get() = if (comparedPixels == 0) 0.0 else diffPixels.toDouble() / comparedPixels
  }

  data class Outcome(
    val passed: Boolean,
    val actual: String,
    val detail: String,
    val goldenFile: File?,
    val diffFile: File? = null,
  )

  private val SAFE_NAME = Regex("[A-Za-z0-9._-]+")

  /** Compares [actual] with [golden] pixel by pixel under [options]' tolerance and masks. */
  fun compare(actual: BufferedImage, golden: BufferedImage, options: Options): Comparison {
    if (actual.width != golden.width || actual.height != golden.height) {
      return Comparison(
        sameSize = false,
        comparedPixels = max(actual.width * actual.height, golden.width * golden.height),
        diffPixels = max(actual.width * actual.height, golden.width * golden.height),
        maxChannelDelta = 255,
        diffImage = null,
      )
    }
    val diff = BufferedImage(golden.width, golden.height, BufferedImage.TYPE_INT_ARGB)
    var compared = 0
    var differing = 0
    var maxDelta = 0
    for (y in 0 until golden.height) {
      for (x in 0 until golden.width) {
        val g = golden.getRGB(x, y)
        if (options.masks.any { it.contains(x, y) }) {
          diff.setRGB(x, y, MASKED)
          continue
        }
        compared++
        val a = actual.getRGB(x, y)
        val delta = channelDelta(a, g)
        if (delta > maxDelta) maxDelta = delta
        if (delta > options.tolerance) {
          differing++
          diff.setRGB(x, y, MAGENTA)
        } else {
          diff.setRGB(x, y, dimmed(g))
        }
      }
    }
    return Comparison(true, compared, differing, maxDelta, diff)
  }

  /** Whether [comparison] is within [options]' allowance. */
  fun withinAllowance(comparison: Comparison, options: Options): Boolean {
    if (!comparison.sameSize) return false
    if (comparison.diffPixels == 0) return true
    val byRatio = comparison.diffRatio <= options.maxDiffRatio
    val byCount = comparison.diffPixels <= options.maxDiffPixels
    return byRatio || byCount
  }

  /** Checks [frame] against its golden in [context], recording or rewriting it as needed. */
  fun check(frame: BufferedImage, options: Options, context: Context): Outcome {
    val dir =
      context.dir
        ?: return Outcome(
          passed = false,
          actual = "no golden directory",
          detail =
            "goldens are read from files beside the scenario, which this runner does not read",
          goldenFile = null,
        )
    val goldenFile = File(dir, "${options.name}.png")
    if (context.update || !goldenFile.isFile) {
      goldenFile.parentFile?.mkdirs()
      ImageIO.write(frame, "png", goldenFile)
      return if (context.update) {
        Outcome(true, "updated", "wrote golden $goldenFile", goldenFile)
      } else {
        Outcome(
          passed = false,
          actual = "recorded",
          detail =
            "no golden at $goldenFile: recorded it from this run; check it in, or rerun with " +
              "--update-goldens to accept every new frame",
          goldenFile = goldenFile,
        )
      }
    }
    val golden =
      ImageIO.read(goldenFile)
        ?: return Outcome(
          false,
          "unreadable golden",
          "$goldenFile is not a readable PNG",
          goldenFile,
        )
    val comparison = compare(frame, golden, options)
    val passed = withinAllowance(comparison, options)
    val actual =
      if (!comparison.sameSize) "size ${frame.width}x${frame.height}"
      else
        "diffPixels=${comparison.diffPixels} diffRatio=" +
          "%.5f".format(java.util.Locale.ROOT, comparison.diffRatio) +
          " maxChannelDelta=${comparison.maxChannelDelta}"
    if (passed) {
      return Outcome(true, actual, "matches golden ${goldenFile.name}", goldenFile)
    }
    val outDir = File(context.reportDir, "goldens").apply { mkdirs() }
    goldenFile.copyTo(File(outDir, "${options.name}.golden.png"), overwrite = true)
    val diffFile =
      comparison.diffImage?.let { img ->
        File(outDir, "${options.name}.diff.png").also { ImageIO.write(img, "png", it) }
      }
    val detail =
      if (!comparison.sameSize) {
        "frame is ${frame.width}x${frame.height}, golden ${goldenFile.name} is " +
          "${golden.width}x${golden.height}"
      } else {
        "${comparison.diffPixels} of ${comparison.comparedPixels} pixels differ from " +
          "${goldenFile.name} by more than ${options.tolerance}" +
          (diffFile?.let { "; diff: $it" } ?: "")
      }
    return Outcome(false, actual, detail, goldenFile, diffFile)
  }

  private fun channelDelta(a: Int, b: Int): Int {
    var m = 0
    for (shift in intArrayOf(24, 16, 8, 0)) {
      val d = abs(((a ushr shift) and 0xFF) - ((b ushr shift) and 0xFF))
      if (d > m) m = d
    }
    return m
  }

  private fun dimmed(argb: Int): Int {
    val r = (argb shr 16) and 0xFF
    val g = (argb shr 8) and 0xFF
    val b = argb and 0xFF
    val grey = (r * 30 + g * 59 + b * 11) / 100
    val v = 160 + grey * 95 / 255
    return (0xFF shl 24) or (v shl 16) or (v shl 8) or v
  }

  private const val MAGENTA = 0xFFFF00FF.toInt()
  private const val MASKED = 0xFF4080FF.toInt()
}
