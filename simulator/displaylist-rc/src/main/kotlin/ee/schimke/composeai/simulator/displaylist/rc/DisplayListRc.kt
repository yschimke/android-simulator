package ee.schimke.composeai.simulator.displaylist.rc

import androidx.compose.remote.core.RcPlatformServices
import androidx.compose.remote.core.operations.RootContentBehavior
import androidx.compose.remote.creation.RemoteComposeWriter
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * A displaylist/1 frame as a Remote Compose document (experimental): each operation as the Remote
 * Compose operation that draws the same, in the document's own pixels (the display's).
 *
 * The two formats differ in a few places, bridged here:
 * - displaylist/1 sets the matrix absolutely; Remote Compose only concatenates. The transcoder
 *   tracks the matrix each save level has and concatenates the difference, as a translation,
 *   rotation, scale and skew.
 * - A `raster` and a `color` are in device pixels: drawn under the matrix's inverse.
 * - A difference clip is a clip to the path inside an enormous rectangle, each contour wound by its
 *   nesting ([Path.outside]).
 * - A `saveLayer` is a save whose alpha multiplies every draw's until its restore, which differs
 *   from a layer where its draws overlap.
 * - A gradient's colors are blended as Android blends them (premultiplied) in steps, as
 *   `displaylist.js` does, and a sweep's start angle turns its stops.
 * - Images are named by [images], as URLs: a document refers to them rather than carrying them,
 *   unless [images] gives an image's PNG ([embedded]: a capture that stands alone).
 *
 * - Letter spacing, which the player's text lacks, places each cluster at the `advances` Android
 *   gave it (left-to-right text only).
 *
 * Not drawn as on Android: text decorations (underline, strike-through, fake bold), letter spacing
 * in right-to-left text, and anything the player itself lacks (the TypeScript player ignores a
 * path's fill rule and a two-point conical gradient).
 */
class DisplayListRc(
  private val images: (String) -> RcImage?,
  /** An app's own font file, by the digest a frame's text names it with (`font`). */
  private val fonts: (String) -> ByteArray? = { null },
) {

  /** [frame] (displaylist/1) as a Remote Compose document's bytes. */
  fun document(frame: JsonObject): ByteArray = Writing(frame).run()

  /** A PNG a document carries, as the writer's platform takes an image. */
  private class Png(val image: RcImage)

  /** The writer's platform: the images it embeds are [Png]s, already encoded. */
  private object Platform : RcPlatformServices by RcPlatformServices.None {
    override fun imageToByteArray(image: Any): ByteArray = (image as Png).image.png!!

    override fun getImageWidth(image: Any): Int = (image as Png).image.width

    override fun getImageHeight(image: Any): Int = (image as Png).image.height

    override fun isAlpha8Image(image: Any): Boolean = false
  }

  private inner class Writing(private val frame: JsonObject) {
    /**
     * Each app font this document embeds, by digest: its font id, which a paint's typeface names.
     */
    private val embeddedFonts = HashMap<String, Int?>()

    /** The id of the embedded font a frame's text names [digest], embedding it the first time. */
    fun font(digest: String): Int? =
      embeddedFonts.getOrPut(digest) { fonts(digest)?.let { w.addFont(it) } }

    /** Each Google Fonts family's name in the document, written once: `google:<Family>`. */
    private val googleFamilies = HashMap<String, Int>()

    fun google(family: String): Int =
      googleFamilies.getOrPut(family) { w.addText("google:$family") }

    private val width = frame.getValue("width").jsonPrimitive.int
    private val height = frame.getValue("height").jsonPrimitive.int
    private val w =
      RemoteComposeWriter(width, height, "display", Platform).apply {
        // The screen whole in whatever box shows it, as the device's picture is: a player sized to
        // its host (the CMP player in a frame) scales it to fit, centred, rather than drawing
        // device pixels one to one. One sized to the document (the TypeScript player's canvas)
        // draws it as before.
        setRootContentBehavior(
          RootContentBehavior.NONE,
          RootContentBehavior.ALIGNMENT_CENTER,
          RootContentBehavior.SIZING_SCALE,
          RootContentBehavior.SCALE_FIT,
        )
      }
    private val pen = Pen(w)
    private val stack = ArrayList<Level>()
    /** The frame's matrix now. */
    private var matrix = Affine.IDENTITY
    /** The writer's matrix: [matrix], or the last invertible one while [matrix] is singular. */
    private var canvas = Affine.IDENTITY
    private var alpha = 1.0
    private val bitmaps = HashMap<String, Int>()

    fun run(): ByteArray {
      for (element in frame.getValue("ops").jsonArray) op(element.jsonArray)
      while (stack.isNotEmpty()) restore()
      return w.encodeToByteArray()
    }

    private fun op(op: JsonArray) {
      val name = op.str(0)
      if (collapsed() && name in LOCAL) {
        // Nothing shows through a singular matrix; an intersecting clip leaves nothing to draw in.
        if (name == "clipRect" || name == "clipPath") {
          if (op.str(if (name == "clipRect") 5 else 2) != "difference")
            inDevice { w.clipRect(0f, 0f, 0f, 0f) }
        }
        return
      }
      when (name) {
        "save" -> save()
        "saveLayer" -> {
          save()
          alpha *= op.num(2) / 255.0
          (op[1] as? JsonArray)?.let { b -> w.clipRect(b.f(0), b.f(1), b.f(2), b.f(3)) }
        }
        "restore" -> restore()
        "matrix" ->
          setMatrix(Affine(op.num(1), op.num(2), op.num(3), op.num(4), op.num(5), op.num(6)))
        "clipRect" -> {
          val (l, t, r, b) = sorted(op.f(1), op.f(2), op.f(3), op.f(4))
          if (op.str(5) == "difference") {
            clipOutside(Path.rect(l, t, r, b))
          } else {
            w.clipRect(l, t, r, b)
          }
        }
        "clipPath" -> {
          val path = Path.parse(op.obj(1).getValue("d").jsonPrimitive.content)
          if (op.str(2) == "difference") {
            clipOutside(path)
          } else {
            w.addClipPath(w.addPathData(path.floats(), winding(op.obj(1))))
          }
        }
        "color" -> {
          val color = op.int(1)
          val blend =
            // drawColor's own mode, source-over, is left out.
            when ((op.getOrNull(2) as? JsonPrimitive)?.content) {
              "clear" -> BLEND_CLEAR
              "src" -> BLEND_SRC
              else -> BLEND_SRC_OVER
            }
          inDevice {
            pen.fill(withAlpha(color), blend)
            w.drawRect(0f, 0f, width.toFloat(), height.toFloat())
          }
          pen.blend(BLEND_SRC_OVER)
        }
        "paint" -> {
          val paint = op.obj(1)
          if (paint["shader"] != null) {
            // A shader is in the matrix's coordinates: under a singular one, nothing.
            if (collapsed()) return
            // drawPaint fills, whatever the paint's style.
            paint(paint, style = STYLE_FILL)
            w.drawRect(-HUGE, -HUGE, HUGE, HUGE)
          } else {
            inDevice {
              pen.fill(withAlpha(paint.color()), BLEND_SRC_OVER)
              w.drawRect(0f, 0f, width.toFloat(), height.toFloat())
            }
          }
        }
        "rect" -> {
          val (l, t, r, b) = sorted(op.f(1), op.f(2), op.f(3), op.f(4))
          shape(op.obj(5), { Path.rect(l, t, r, b) }) { w.drawRect(l, t, r, b) }
        }
        "rrect" -> {
          val (l, t, r, b) = sorted(op.f(1), op.f(2), op.f(3), op.f(4))
          val rx = max(0f, op.f(5))
          val ry = max(0f, op.f(6))
          shape(op.obj(7), { Path.rrect(l, t, r, b, rx, ry) }) {
            w.drawRoundRect(l, t, r, b, rx, ry)
          }
        }
        "oval" -> {
          val (l, t, r, b) = sorted(op.f(1), op.f(2), op.f(3), op.f(4))
          shape(op.obj(5), { Path.oval(l, t, r, b) }) { w.drawOval(l, t, r, b) }
        }
        "arc" -> {
          val (l, t, r, b) = sorted(op.f(1), op.f(2), op.f(3), op.f(4))
          val sector = op[7].jsonPrimitive.boolean && abs(op.f(6)) < 360f
          shape(op.obj(8), { Path.arc(l, t, r, b, op.f(5), op.f(6), sector) }) {
            if (sector) w.drawSector(l, t, r, b, op.f(5), op.f(6))
            else w.drawArc(l, t, r, b, op.f(5), op.f(6))
          }
        }
        "line" -> {
          // A line is only ever stroked, whatever its paint's style.
          val line =
            Path(
              listOf(
                Path.Subpath(
                  op.f(1),
                  op.f(2),
                  listOf(Path.Segment(Path.LINE, floatArrayOf(op.f(3), op.f(4)))),
                  false,
                ),
              ),
            )
          shape(op.obj(5), { line }, STYLE_STROKE) {
            w.drawLine(op.f(1), op.f(2), op.f(3), op.f(4))
          }
        }
        "path" -> {
          val shape = op.obj(1)
          val path = Path.parse(shape.getValue("d").jsonPrimitive.content)
          if (shape["inverse"]?.jsonPrimitive?.booleanOrNull == true) {
            save()
            clipOutside(path)
            paint(op.obj(2))
            w.drawRect(-HUGE, -HUGE, HUGE, HUGE)
            restore()
          } else {
            shape(op.obj(2), { path }) { w.drawPath(w.addPathData(path.floats(), winding(shape))) }
          }
        }
        "text" -> text(op)
        "image" -> image(op)
        "raster" -> raster(op)
      // An operation of a later format: skipped, as a frontend skips one.
      }
    }

    private fun save() {
      w.save()
      stack.add(Level(matrix, canvas, alpha))
    }

    private fun restore() {
      val level = stack.removeLastOrNull() ?: return
      w.restore()
      matrix = level.matrix
      canvas = level.canvas
      alpha = level.alpha
    }

    /**
     * Sets the matrix to [target], concatenating the difference from the writer's. A singular
     * [target] is not written: the writer keeps the last invertible matrix, to come back from, and
     * what would draw under [target] is skipped ([collapsed]).
     */
    private fun setMatrix(target: Affine) {
      matrix = target
      if (target.inverse() == null) return
      concat(canvas.inverse()!! * target)
      canvas = target
    }

    private fun collapsed(): Boolean = matrix.inverse() == null

    private fun concat(m: Affine) {
      if (m.isIdentity()) return
      if (abs(m.e) > EPS || abs(m.f) > EPS) w.translate(m.e.toFloat(), m.f.toFloat())
      val sx = hypot(m.a, m.b)
      if (sx < EPS) {
        w.scale(0f, 0f)
        return
      }
      val theta = atan2(m.b, m.a)
      if (abs(theta) > EPS) w.rotate((theta * 180 / PI).toFloat())
      val skewed = m.c * cos(theta) + m.d * sin(theta)
      val sy = -m.c * sin(theta) + m.d * cos(theta)
      if (abs(sx - 1) > EPS || abs(sy - 1) > EPS) w.scale(sx.toFloat(), sy.toFloat())
      val kx = skewed / sx
      if (abs(kx) > EPS) w.skew(kx.toFloat(), 0f)
    }

    /** Draws [draw] in device pixels, under the current clip. */
    private fun inDevice(draw: () -> Unit) {
      save()
      setMatrix(Affine.IDENTITY)
      draw()
      restore()
    }

    private fun clipOutside(path: Path) {
      w.addClipPath(w.addPathData(Path.outside(path).floats(), WINDING))
    }

    private fun withAlpha(color: Int): Int {
      if (alpha >= 1.0) return color
      val a = ((color ushr 24) * alpha).toInt().coerceIn(0, 255)
      return (a shl 24) or (color and 0xffffff)
    }

    private fun styleOf(paint: JsonObject): Int =
      when (paint["s"]?.jsonPrimitive?.content) {
        "stroke" -> STYLE_STROKE
        "fillStroke" -> STYLE_FILL_AND_STROKE
        else -> STYLE_FILL
      }

    /**
     * Draws a shape with [paint]: [draw] under the matrix, unless it is a hairline (width 0) under
     * a matrix that scales x and y apart or skews. A hairline is one device pixel wide either way,
     * so its [geometry] is then taken into device pixels and stroked there, as `displaylist.js`
     * does.
     */
    private fun shape(
      paint: JsonObject,
      geometry: () -> Path,
      style: Int? = null,
      draw: () -> Unit,
    ) {
      val s = style ?: styleOf(paint)
      val hairline = !((paint.num("w") ?: 0.0) > 0) && s != STYLE_FILL
      if (!hairline || matrix.isSimilarity()) {
        paint(paint, style)
        draw()
        return
      }
      if (s == STYLE_FILL_AND_STROKE) {
        paint(paint, STYLE_FILL)
        draw()
      }
      val device = geometry().mapped(matrix)
      save()
      setMatrix(Affine.IDENTITY)
      paint(paint, STYLE_STROKE)
      w.drawPath(w.addPathData(device.floats(), WINDING))
      restore()
    }

    private fun paint(paint: JsonObject, style: Int? = null) {
      val s = style ?: styleOf(paint)
      // A hairline (width 0) is one device pixel wide.
      val width = paint.num("w") ?: 0.0
      val stroke = if (width > 0) width else 1.0 / max(matrix.scale(), EPS)
      pen.set(
        Pen.State(
          color = withAlpha(paint.color()),
          style = s,
          strokeWidth = stroke.toFloat(),
          cap =
            when (paint["cap"]?.jsonPrimitive?.content) {
              "round" -> 1
              "square" -> 2
              else -> 0
            },
          join =
            when (paint["join"]?.jsonPrimitive?.content) {
              "round" -> 1
              "bevel" -> 2
              else -> 0
            },
          miter = (paint.num("miter") ?: 4.0).toFloat(),
          antiAlias = paint["aa"]?.jsonPrimitive?.booleanOrNull ?: true,
          filter = paint["filter"]?.jsonPrimitive?.booleanOrNull ?: false,
          blend = BLEND_SRC_OVER,
          gradient = (paint["shader"] as? JsonObject)?.let(Gradient::of),
          textSize = (paint.num("size") ?: 12.0).toFloat(),
          typeface = Typeface.of(paint, ::font, ::google),
        ),
      )
    }

    private fun text(op: JsonArray) {
      val string = op.str(1)
      val paint = op.obj(4)
      if (string.isEmpty() || !((paint.num("size") ?: 12.0) > 0)) return
      var x = op.f(2)
      var y = op.f(3)
      val scaleX = paint.num("scaleX")
      val skewX = paint.num("skewX")
      val transformed = scaleX != null || skewX != null
      if (transformed) {
        val target =
          matrix * Affine(scaleX ?: 1.0, 0.0, skewX ?: 0.0, 1.0, x.toDouble(), y.toDouble())
        // A text scale of 0 collapses it, as a singular matrix does: nothing to draw.
        if (target.inverse() == null) return
        save()
        setMatrix(target)
        x = 0f
        y = 0f
      }
      paint(paint)
      val rtl =
        when (op.getOrNull(5)?.jsonPrimitive?.content) {
          "rtl" -> true
          "ltr" -> false
          else -> firstStrongRtl(string)
        }
      val advances = if (rtl) null else advances(paint, string.length)
      if (advances != null) {
        spaced(string, advances, x, y, paint)
        if (transformed) restore()
        return
      }
      when (paint["align"]?.jsonPrimitive?.content) {
        "center" -> w.drawTextAnchored(string, x, y, 0f, Float.NaN, if (rtl) 1 else 0)
        "right" -> w.drawTextAnchored(string, x, y, 1f, Float.NaN, if (rtl) 1 else 0)
        else -> w.drawTextRun(string, 0, string.length, 0, string.length, x, y, rtl)
      }
      if (transformed) restore()
    }

    /**
     * Letter-spaced text, which the player's text lacks: each cluster on its own, at the advances
     * Android gave it, and set in by half the spacing, where Android draws a spaced glyph. Advances
     * are in device space, a text scale included; [text] has put that scale in the matrix, so they
     * are drawn unscaled.
     */
    private fun spaced(
      string: String,
      advances: FloatArray,
      x: Float,
      y: Float,
      paint: JsonObject,
    ) {
      val scaleX = (paint.num("scaleX") ?: 1.0).toFloat()
      val total = advances.sum() / scaleX
      var pen =
        when (paint["align"]?.jsonPrimitive?.content) {
          "center" -> x - total / 2
          "right" -> x - total
          else -> x
        }
      val half = ((paint.num("letterSpacing") ?: 0.0) * (paint.num("size") ?: 12.0) / 2).toFloat()
      var start = 0
      while (start < string.length) {
        // A cluster: a char with an advance and those after it without one.
        var end = start + 1
        while (end < string.length && advances[end] == 0f) end++
        val cluster = string.substring(start, end)
        if (cluster.isNotBlank()) {
          w.drawTextRun(cluster, 0, cluster.length, 0, cluster.length, pen + half, y, false)
        }
        pen += advances.copyOfRange(start, end).sum() / scaleX
        start = end
      }
    }

    private fun bitmap(id: String): Pair<Int, RcImage>? {
      val image = images(id) ?: return null
      val bitmap =
        bitmaps.getOrPut(id) {
          if (image.png != null) w.addBitmap(Png(image))
          else w.addBitmapUrl(image.url, image.width, image.height)
        }
      return bitmap to image
    }

    private fun image(op: JsonArray) {
      val (bitmap, image) = bitmap(op.str(1)) ?: return
      val src = op[2] as? JsonArray
      val dst = op[3].jsonArray
      val paint = op.getOrNull(4) as? JsonObject
      pen.image(
        alpha = withAlpha(paint?.color() ?: -0x1000000) ushr 24,
        filter = paint?.get("filter")?.jsonPrimitive?.booleanOrNull ?: false,
        blend = BLEND_SRC_OVER,
      )
      val whole =
        src == null ||
          (src.f(0) == 0f &&
            src.f(1) == 0f &&
            src.f(2) == image.width.toFloat() &&
            src.f(3) == image.height.toFloat())
      if (whole) {
        w.drawBitmap(bitmap, dst.f(0), dst.f(1), dst.f(2), dst.f(3), "")
      } else {
        w.drawScaledBitmap(
          bitmap,
          src!!.f(0),
          src.f(1),
          src.f(2),
          src.f(3),
          dst.f(0),
          dst.f(1),
          dst.f(2),
          dst.f(3),
          RemoteComposeWriter.IMAGE_SCALE_FILL_BOUNDS,
          1f,
          "",
        )
      }
    }

    private fun raster(op: JsonArray) {
      val (bitmap, _) = bitmap(op.str(5)) ?: return
      val erase = op.getOrNull(6)?.let { (it as? JsonPrimitive)?.content } == "erase"
      inDevice {
        pen.image(
          alpha = withAlpha(-0x1000000) ushr 24,
          filter = false,
          // An erase raster is a mask: its alpha clears what is beneath it.
          blend = if (erase) BLEND_DST_OUT else BLEND_SRC_OVER,
        )
        val x = op.f(1)
        val y = op.f(2)
        w.drawBitmap(bitmap, x, y, x + op.f(3), y + op.f(4), "")
      }
      pen.blend(BLEND_SRC_OVER)
    }
  }

  private class Level(val matrix: Affine, val canvas: Affine, val alpha: Double)

  internal companion object {
    const val HUGE = 1e7f
    /** The operations in the matrix's coordinates, rather than in device pixels. */
    val LOCAL =
      setOf("clipRect", "clipPath", "rect", "rrect", "oval", "arc", "line", "path", "text", "image")
    const val EPS = 1e-9
    const val STYLE_FILL = 0
    const val STYLE_STROKE = 1
    const val STYLE_FILL_AND_STROKE = 2
    const val BLEND_CLEAR = 0
    const val BLEND_SRC = 1
    const val BLEND_SRC_OVER = 3
    const val BLEND_DST_OUT = 8
    const val WINDING = 0
    const val EVEN_ODD = 1

    fun winding(shape: JsonObject): Int =
      if (shape["fill"]?.jsonPrimitive?.content == "evenOdd") EVEN_ODD else WINDING

    fun sorted(l: Float, t: Float, r: Float, b: Float): List<Float> =
      listOf(min(l, r), min(t, b), max(l, r), max(t, b))

    fun firstStrongRtl(string: String): Boolean {
      var i = 0
      while (i < string.length) {
        val cp = string.codePointAt(i)
        when (Character.getDirectionality(cp)) {
          Character.DIRECTIONALITY_RIGHT_TO_LEFT,
          Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> return true
          Character.DIRECTIONALITY_LEFT_TO_RIGHT -> return false
        }
        i += Character.charCount(cp)
      }
      return false
    }
  }
}

/** A 2D affine matrix, as Canvas 2D's DOMMatrix lays it out: x' = a x + c y + e. */
internal data class Affine(
  val a: Double,
  val b: Double,
  val c: Double,
  val d: Double,
  val e: Double,
  val f: Double,
) {
  operator fun times(o: Affine) =
    Affine(
      a * o.a + c * o.b,
      b * o.a + d * o.b,
      a * o.c + c * o.d,
      b * o.c + d * o.d,
      a * o.e + c * o.f + e,
      b * o.e + d * o.f + f,
    )

  fun inverse(): Affine? {
    val det = a * d - b * c
    if (abs(det) < 1e-12) return null
    return Affine(
      d / det,
      -b / det,
      -c / det,
      a / det,
      (c * f - d * e) / det,
      (b * e - a * f) / det,
    )
  }

  fun scale(): Double = sqrt(abs(a * d - b * c))

  /** Whether it scales every direction alike (a rotation, a reflection, a uniform scale). */
  fun isSimilarity(): Boolean =
    (abs(a - d) < 1e-6 && abs(b + c) < 1e-6) || (abs(a + d) < 1e-6 && abs(b - c) < 1e-6)

  fun isIdentity(): Boolean =
    abs(a - 1) < 1e-9 &&
      abs(b) < 1e-9 &&
      abs(c) < 1e-9 &&
      abs(d - 1) < 1e-9 &&
      abs(e) < 1e-6 &&
      abs(f) < 1e-6

  companion object {
    val IDENTITY = Affine(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
  }
}

private fun JsonArray.str(i: Int): String = this[i].jsonPrimitive.content

private fun JsonArray.num(i: Int): Double = this[i].jsonPrimitive.double

private fun JsonArray.f(i: Int): Float = this[i].jsonPrimitive.double.toFloat()

private fun JsonArray.int(i: Int): Int = this[i].jsonPrimitive.long.toInt()

private fun JsonArray.obj(i: Int): JsonObject =
  (getOrNull(i) as? JsonObject) ?: JsonObject(emptyMap())

private fun JsonObject.num(key: String): Double? = this[key]?.jsonPrimitive?.doubleOrNull

/** A letter-spaced text paint's `advances`, one per char of a [length]-char string; else null. */
private fun advances(paint: JsonObject, length: Int): FloatArray? {
  val array = paint["advances"] as? JsonArray ?: return null
  if (array.size != length) return null
  return FloatArray(length) { array[it].jsonPrimitive.doubleOrNull?.toFloat() ?: 0f }
}

internal fun JsonObject.color(): Int = this["c"]?.jsonPrimitive?.long?.toInt() ?: -0x1000000
