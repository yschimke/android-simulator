package ee.schimke.composeai.simulator.displaylist.rc

import androidx.compose.remote.creation.RcPaint
import androidx.compose.remote.creation.RemoteComposeWriter
import kotlin.math.PI
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * The document's paint: a Remote Compose paint carries over from one draw to the next, so only what
 * a draw changes is written before it.
 */
internal class Pen(private val writer: RemoteComposeWriter) {
  data class State(
    val color: Int,
    val style: Int,
    val strokeWidth: Float,
    val cap: Int,
    val join: Int,
    val miter: Float,
    val antiAlias: Boolean,
    val filter: Boolean,
    val blend: Int,
    val gradient: Gradient?,
    val textSize: Float,
    val typeface: Typeface,
  )

  private var last: State? = null

  fun set(state: State) {
    val was = last
    val paint = writer.rcPaint
    var changed = false
    fun <T> differs(get: (State) -> T): Boolean =
      (was == null || get(was) != get(state)).also { if (it) changed = true }
    if (differs { it.color }) paint.setColor(state.color)
    if (differs { it.style }) paint.setStyle(state.style)
    if (differs { it.strokeWidth }) paint.setStrokeWidth(state.strokeWidth)
    if (differs { it.cap }) paint.setStrokeCap(state.cap)
    if (differs { it.join }) paint.setStrokeJoin(state.join)
    if (differs { it.miter }) paint.setStrokeMiter(state.miter)
    if (differs { it.antiAlias }) paint.setAntiAlias(state.antiAlias)
    if (differs { it.filter }) paint.setFilterBitmap(state.filter)
    if (differs { it.blend }) paint.setBlendMode(state.blend)
    if (differs { it.gradient }) {
      val gradient = state.gradient
      if (gradient == null) paint.setShader(0) else gradient.applyTo(paint)
    }
    if (differs { it.textSize }) paint.setTextSize(state.textSize)
    if (differs { it.typeface }) state.typeface.applyTo(paint)
    if (changed) paint.commit()
    last = state
  }

  /** A plain fill of [color]. */
  fun fill(color: Int, blend: Int) =
    set(
      (last ?: DEFAULT).copy(
        color = color,
        style = DisplayListRc.STYLE_FILL,
        gradient = null,
        blend = blend,
      ),
    )

  /** A bitmap's paint: only its alpha, filtering and blend count. */
  fun image(alpha: Int, filter: Boolean, blend: Int) =
    set(
      (last ?: DEFAULT).copy(color = alpha shl 24, gradient = null, filter = filter, blend = blend),
    )

  fun blend(blend: Int) {
    val was = last ?: return
    if (was.blend != blend) set(was.copy(blend = blend))
  }

  companion object {
    val DEFAULT =
      State(
        color = -0x1000000,
        style = DisplayListRc.STYLE_FILL,
        strokeWidth = 1f,
        cap = 0,
        join = 0,
        miter = 4f,
        antiAlias = true,
        filter = false,
        blend = DisplayListRc.BLEND_SRC_OVER,
        gradient = null,
        textSize = 12f,
        typeface = Typeface(0, 400, false),
      )
  }
}

/**
 * A text paint's typeface, as Remote Compose names one: a generic family, an embedded font's id, or
 * the id of a family's name (`google:<Family>`), a weight, italic.
 */
internal data class Typeface(val type: Int, val weight: Int, val italic: Boolean) {
  fun applyTo(paint: RcPaint) {
    paint.setTypeface(type, weight, italic)
  }

  companion object {
    /**
     * [paint]'s typeface: the Google Fonts family it names (`google`), by [google]'s id for its
     * name, which a player fetches; the app's own font it names (`font`), embedded by [font]; else
     * the generic family it names.
     */
    fun of(
      paint: JsonObject,
      font: (String) -> Int? = { null },
      google: (String) -> Int? = { null },
    ): Typeface =
      Typeface(
        paint["google"]?.jsonPrimitive?.content?.let(google)
          ?: paint["font"]?.jsonPrimitive?.content?.let(font)
          ?: when (paint["family"]?.jsonPrimitive?.content) {
            "serif" -> RcPaint.FONT_TYPE_SERIF
            "monospace" -> RcPaint.FONT_TYPE_MONOSPACE
            null -> RcPaint.FONT_TYPE_DEFAULT
            else -> RcPaint.FONT_TYPE_SANS_SERIF
          },
        paint["weight"]?.jsonPrimitive?.doubleOrNull?.toInt() ?: 400,
        paint["italic"]?.jsonPrimitive?.booleanOrNull ?: false,
      )
  }
}

/**
 * A displaylist/1 gradient (clamped) as a Remote Compose one. Its colors are blended as Android
 * blends them, premultiplied, in [STEPS] steps between stops of different alpha (a player's canvas
 * blends them unpremultiplied); a sweep's start angle turns its stops, as Remote Compose's sweep
 * starts at 0; a radial gradient from a circle inside the end one, both on one center, starts its
 * stops at the inner circle.
 */
internal data class Gradient(
  val kind: Int,
  val points: List<Float>,
  val colors: List<Int>,
  val stops: List<Float>,
) {
  fun applyTo(paint: RcPaint) {
    val c = colors.toIntArray()
    val s = stops.toFloatArray()
    val p = points
    when (kind) {
      LINEAR -> paint.setLinearGradient(p[0], p[1], p[2], p[3], c, s, CLAMP)
      RADIAL -> paint.setRadialGradient(p[0], p[1], p[2], c, s, CLAMP)
      RADIAL2 -> paint.setRadialGradient(p[0], p[1], p[2], p[3], p[4], p[5], c, s, CLAMP)
      else -> paint.setSweepGradient(p[0], p[1], c, s)
    }
  }

  companion object {
    const val LINEAR = 0
    const val RADIAL = 1
    const val SWEEP = 2
    const val RADIAL2 = 3
    const val CLAMP = 0
    const val STEPS = 16

    fun of(shader: JsonObject): Gradient? {
      val p = shader["p"]?.jsonArray?.map { it.jsonPrimitive.double.toFloat() } ?: return null
      val colors = shader["colors"]?.jsonArray?.map { it.jsonPrimitive.long.toInt() } ?: return null
      if (colors.isEmpty()) return null
      val n = colors.size
      val stops =
        shader["stops"]?.jsonArray?.map { it.jsonPrimitive.double.toFloat() }
          ?: List(n) { if (n == 1) 0f else it.toFloat() / (n - 1) }
      var (c, s) = premultiplied(colors, stops)
      return when (shader["t"]?.jsonPrimitive?.content) {
        "linear" -> Gradient(LINEAR, p.take(4), c, s)
        "radial" -> {
          val (x0, y0, r0) = p
          val (x1, y1, r1) = p.drop(3)
          if (x0 == x1 && y0 == y1 && r1 > 0 && r0 in 0f..r1) {
            val k = r0 / r1
            Gradient(RADIAL, listOf(x1, y1, r1), c, s.map { k + it * (1 - k) })
          } else {
            Gradient(RADIAL2, p.take(6), c, s)
          }
        }
        "sweep" -> {
          val turn = ((p[2] / (2 * PI)) % 1.0).let { if (it < 0) it + 1 else it }.toFloat()
          if (turn > 1e-6f && turn < 1 - 1e-6f) {
            val turned = turned(c, s, turn)
            c = turned.first
            s = turned.second
          }
          Gradient(SWEEP, p.take(2), c, s)
        }
        else -> null
      }
    }

    private fun channels(color: Int): FloatArray =
      floatArrayOf(
        ((color ushr 24) and 255).toFloat(),
        ((color ushr 16) and 255).toFloat(),
        ((color ushr 8) and 255).toFloat(),
        (color and 255).toFloat(),
      )

    private fun argb(c: FloatArray): Int {
      fun ch(v: Float) = Math.round(v).coerceIn(0, 255)
      return (ch(c[0]) shl 24) or (ch(c[1]) shl 16) or (ch(c[2]) shl 8) or ch(c[3])
    }

    /** [from] to [to] at [t], blended premultiplied. */
    private fun premulMix(from: Int, to: Int, t: Float): Int {
      val f = channels(from)
      val g = channels(to)
      val a = f[0] + (g[0] - f[0]) * t
      if (a == 0f) return 0
      fun ch(j: Int) = (f[j] * f[0] + (g[j] * g[0] - f[j] * f[0]) * t) / a
      return argb(floatArrayOf(a, ch(1), ch(2), ch(3)))
    }

    private fun premultiplied(colors: List<Int>, stops: List<Float>): Pair<List<Int>, List<Float>> {
      val c = ArrayList<Int>()
      val s = ArrayList<Float>()
      for (i in colors.indices) {
        c += colors[i]
        s += stops[i]
        if (i + 1 < colors.size && (colors[i] ushr 24) != (colors[i + 1] ushr 24)) {
          for (k in 1 until STEPS) {
            val t = k.toFloat() / STEPS
            c += premulMix(colors[i], colors[i + 1], t)
            s += stops[i] + (stops[i + 1] - stops[i]) * t
          }
        }
      }
      return c to s
    }

    /** The color at [t] of a gradient, between its stops (clamped). */
    private fun at(colors: List<Int>, stops: List<Float>, t: Float): Int {
      if (t <= stops.first()) return colors.first()
      for (i in 1 until stops.size) {
        if (t <= stops[i]) {
          val span = stops[i] - stops[i - 1]
          val u = if (span <= 0f) 1f else (t - stops[i - 1]) / span
          val f = channels(colors[i - 1])
          val g = channels(colors[i])
          return argb(FloatArray(4) { f[it] + (g[it] - f[it]) * u })
        }
      }
      return colors.last()
    }

    /** A sweep's stops, from an angle [turn] of a turn on: what was at 0 is now at [turn]. */
    private fun turned(
      givenColors: List<Int>,
      givenStops: List<Float>,
      turn: Float,
    ): Pair<List<Int>, List<Float>> {
      // Stops short of 0 and 1 hold their end colors to them: the jump from the last color to the
      // first stays at the seam, which turns with the rest.
      val colors = ArrayList(givenColors)
      val stops = ArrayList(givenStops)
      if (stops.first() > 0f) {
        colors.add(0, colors.first())
        stops.add(0, 0f)
      }
      if (stops.last() < 1f) {
        colors += colors.last()
        stops += 1f
      }
      val seam = at(colors, stops, 1 - turn)
      val c = arrayListOf(seam)
      val s = arrayListOf(0f)
      for (i in stops.indices) {
        if (stops[i] >= 1 - turn) {
          c += colors[i]
          s += stops[i] + turn - 1
        }
      }
      for (i in stops.indices) {
        if (stops[i] < 1 - turn) {
          c += colors[i]
          s += stops[i] + turn
        }
      }
      c += seam
      s += 1f
      return c to s
    }
  }
}
