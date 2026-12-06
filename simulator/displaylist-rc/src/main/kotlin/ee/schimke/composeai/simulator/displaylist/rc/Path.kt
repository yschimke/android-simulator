package ee.schimke.composeai.simulator.displaylist.rc

/**
 * A displaylist/1 path (SVG path data with absolute `M`, `L`, `Q`, `C` and `Z`) as Remote Compose
 * path data: each segment's verb (as a NaN float) with the point it starts from and its own points.
 */
internal class Path(val subpaths: List<Subpath>) {
  class Segment(val verb: Int, val points: FloatArray) {
    val endX: Float
      get() = points[points.size - 2]

    val endY: Float
      get() = points[points.size - 1]
  }

  class Subpath(val x: Float, val y: Float, val segments: List<Segment>, val closed: Boolean) {
    /**
     * The polygon [area] and [contains] go by: its curves flattened, each to [STEPS] points along
     * it, so a point is inside as the curve, not its control points, has it.
     */
    private fun polygon(): Pair<List<Float>, List<Float>> {
      val xs = ArrayList<Float>()
      val ys = ArrayList<Float>()
      xs += x
      ys += y
      for (s in segments) {
        val p = s.points
        val x0 = xs.last()
        val y0 = ys.last()
        when {
          s.verb == QUADRATIC && p.size == 4 ->
            for (k in 1..STEPS) {
              val t = k.toFloat() / STEPS
              val u = 1 - t
              xs += u * u * x0 + 2 * u * t * p[0] + t * t * p[2]
              ys += u * u * y0 + 2 * u * t * p[1] + t * t * p[3]
            }
          s.verb == CUBIC && p.size == 6 ->
            for (k in 1..STEPS) {
              val t = k.toFloat() / STEPS
              val u = 1 - t
              xs += u * u * u * x0 + 3 * u * u * t * p[0] + 3 * u * t * t * p[2] + t * t * t * p[4]
              ys += u * u * u * y0 + 3 * u * u * t * p[1] + 3 * u * t * t * p[3] + t * t * t * p[5]
            }
          else -> {
            xs += s.endX
            ys += s.endY
          }
        }
      }
      return xs to ys
    }

    /** Whether ([px], [py]) is inside its [polygon], by the even-odd rule. */
    fun contains(px: Float, py: Float): Boolean {
      val (xs, ys) = polygon()
      var inside = false
      for (i in xs.indices) {
        val j = (i + xs.size - 1) % xs.size
        if (
          (ys[i] > py) != (ys[j] > py) &&
            px < (xs[j] - xs[i]) * (py - ys[i]) / (ys[j] - ys[i]) + xs[i]
        ) {
          inside = !inside
        }
      }
      return inside
    }

    /**
     * Whether this contour lies inside [other], the two not crossing (as a simplified path's do):
     * judged at the first of its points that is not on [other]'s outline, where they may touch.
     */
    fun within(other: Subpath): Boolean {
      val (xs, ys) = polygon()
      val (ox, oy) = other.polygon()
      fun onOutline(px: Float, py: Float) =
        ox.indices.any { i ->
          val j = (i + 1) % ox.size
          val dx = ox[j] - ox[i]
          val dy = oy[j] - oy[i]
          val length = dx * dx + dy * dy
          val t = if (length == 0f) 0f else ((px - ox[i]) * dx + (py - oy[i]) * dy) / length
          val cx = ox[i] + t.coerceIn(0f, 1f) * dx - px
          val cy = oy[i] + t.coerceIn(0f, 1f) * dy - py
          cx * cx + cy * cy < 1e-6f
        }
      val probes =
        xs.indices.map { xs[it] to ys[it] } +
          xs.indices.map {
            (xs[it] + xs[(it + 1) % xs.size]) / 2 to (ys[it] + ys[(it + 1) % ys.size]) / 2
          }
      val probe = probes.firstOrNull { (x, y) -> !onOutline(x, y) } ?: return false
      return other.contains(probe.first, probe.second)
    }

    /** Twice its signed area: its winding's sign. */
    fun area(): Double {
      val (xs, ys) = polygon()
      var sum = 0.0
      for (i in xs.indices) {
        val j = (i + 1) % xs.size
        sum += xs[i].toDouble() * ys[j] - xs[j].toDouble() * ys[i]
      }
      return sum
    }

    fun reversed(): Subpath {
      if (segments.isEmpty()) return this
      val out = ArrayList<Segment>()
      for (k in segments.indices.reversed()) {
        val s = segments[k]
        val startX = if (k == 0) x else segments[k - 1].endX
        val startY = if (k == 0) y else segments[k - 1].endY
        val controls = s.points.copyOfRange(0, s.points.size - 2)
        val reversed = FloatArray(s.points.size)
        val pairs = controls.size / 2
        for (i in 0 until pairs) {
          reversed[2 * i] = controls[2 * (pairs - 1 - i)]
          reversed[2 * i + 1] = controls[2 * (pairs - 1 - i) + 1]
        }
        reversed[reversed.size - 2] = startX
        reversed[reversed.size - 1] = startY
        out += Segment(s.verb, reversed)
      }
      return Subpath(segments.last().endX, segments.last().endY, out, closed)
    }
  }

  /** This path with every point through [m]: an affine map keeps lines and Béziers as they are. */
  fun mapped(m: Affine): Path {
    fun map(points: FloatArray) =
      FloatArray(points.size).also { out ->
        for (i in points.indices step 2) {
          val x = points[i].toDouble()
          val y = points[i + 1].toDouble()
          out[i] = (m.a * x + m.c * y + m.e).toFloat()
          out[i + 1] = (m.b * x + m.d * y + m.f).toFloat()
        }
      }
    return Path(
      subpaths.map { sub ->
        val start = map(floatArrayOf(sub.x, sub.y))
        Subpath(
          start[0],
          start[1],
          sub.segments.map { Segment(it.verb, map(it.points)) },
          sub.closed,
        )
      },
    )
  }

  fun floats(): FloatArray {
    val out = ArrayList<Float>()
    for (sub in subpaths) {
      out += verb(MOVE)
      out += sub.x
      out += sub.y
      var px = sub.x
      var py = sub.y
      for (s in sub.segments) {
        out += verb(s.verb)
        out += px
        out += py
        for (v in s.points) out += v
        px = s.endX
        py = s.endY
      }
      if (sub.closed) out += verb(CLOSE)
    }
    return out.toFloatArray()
  }

  companion object {
    const val MOVE = 10
    const val LINE = 11
    const val QUADRATIC = 12
    const val CUBIC = 14
    const val CLOSE = 15
    /** The points a curve is flattened to, for containment and area. */
    const val STEPS = 16

    private fun verb(code: Int): Float = Float.fromBits(0xff800000.toInt() or code)

    private val TOKEN = Regex("[MLQCZmlqcz]|[-+]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][-+]?\\d+)?")

    fun parse(d: String): Path {
      val subpaths = ArrayList<Subpath>()
      var startX = 0f
      var startY = 0f
      var segments = ArrayList<Segment>()
      var open = false
      var closed = false
      var lastX = 0f
      var lastY = 0f
      fun finish() {
        if (open) subpaths += Subpath(startX, startY, segments, closed)
        segments = ArrayList()
        open = false
        closed = false
      }
      val tokens = TOKEN.findAll(d).map { it.value }.toList()
      var i = 0
      var command = 'M'
      fun number(): Float = tokens[i++].toFloat()
      while (i < tokens.size) {
        val token = tokens[i]
        if (token[0].isLetter()) {
          command = token[0].uppercaseChar()
          i++
          if (command == 'Z') {
            closed = true
            // Drawing goes on from the subpath's start, a subpath of its own.
            val (x, y) = startX to startY
            finish()
            lastX = x
            lastY = y
            continue
          }
        }
        if (command == 'Z') {
          i++
          continue
        }
        when (command) {
          'M' -> {
            finish()
            startX = number()
            startY = number()
            lastX = startX
            lastY = startY
            open = true
            // Further pairs are lines.
            command = 'L'
          }
          'L',
          'Q',
          'C' -> {
            if (!open) {
              startX = lastX
              startY = lastY
              open = true
            }
            val count =
              when (command) {
                'L' -> 2
                'Q' -> 4
                else -> 6
              }
            val points = FloatArray(count) { number() }
            val verb =
              when (command) {
                'L' -> LINE
                'Q' -> QUADRATIC
                else -> CUBIC
              }
            segments += Segment(verb, points)
            lastX = points[count - 2]
            lastY = points[count - 1]
          }
          else -> i++
        }
      }
      finish()
      return Path(subpaths)
    }

    fun rect(l: Float, t: Float, r: Float, b: Float): Path =
      Path(
        listOf(
          Subpath(
            l,
            t,
            listOf(
              Segment(LINE, floatArrayOf(r, t)),
              Segment(LINE, floatArrayOf(r, b)),
              Segment(LINE, floatArrayOf(l, b)),
            ),
            true,
          ),
        ),
      )

    /** An ellipse quarter by quarter from angle [from] (radians), centred ([cx], [cy]). */
    private fun quarters(
      cx: Float,
      cy: Float,
      rx: Float,
      ry: Float,
      from: Double,
      sweep: Double,
    ): List<Segment> {
      val n =
        maxOf(1, kotlin.math.ceil(kotlin.math.abs(sweep) / (kotlin.math.PI / 2) - 1e-6).toInt())
      val step = sweep / n
      val k = (4.0 / 3.0 * kotlin.math.tan(step / 4)).toFloat()
      val out = ArrayList<Segment>()
      var a0 = from
      repeat(n) {
        val a1 = a0 + step
        val c0 = kotlin.math.cos(a0).toFloat()
        val s0 = kotlin.math.sin(a0).toFloat()
        val c1 = kotlin.math.cos(a1).toFloat()
        val s1 = kotlin.math.sin(a1).toFloat()
        out +=
          Segment(
            CUBIC,
            floatArrayOf(
              cx + rx * (c0 - k * s0),
              cy + ry * (s0 + k * c0),
              cx + rx * (c1 + k * s1),
              cy + ry * (s1 - k * c1),
              cx + rx * c1,
              cy + ry * s1,
            ),
          )
        a0 = a1
      }
      return out
    }

    fun oval(l: Float, t: Float, r: Float, b: Float): Path {
      val cx = (l + r) / 2
      val cy = (t + b) / 2
      return Path(
        listOf(
          Subpath(r, cy, quarters(cx, cy, (r - l) / 2, (b - t) / 2, 0.0, 2 * kotlin.math.PI), true),
        ),
      )
    }

    fun rrect(l: Float, t: Float, r: Float, b: Float, rx: Float, ry: Float): Path {
      val x = minOf(rx, (r - l) / 2)
      val y = minOf(ry, (b - t) / 2)
      if (x <= 0f || y <= 0f) return rect(l, t, r, b)
      val half = kotlin.math.PI / 2
      val segments = ArrayList<Segment>()
      segments += Segment(LINE, floatArrayOf(r - x, t))
      segments += quarters(r - x, t + y, x, y, -half, half)
      segments += Segment(LINE, floatArrayOf(r, b - y))
      segments += quarters(r - x, b - y, x, y, 0.0, half)
      segments += Segment(LINE, floatArrayOf(l + x, b))
      segments += quarters(l + x, b - y, x, y, half, half)
      segments += Segment(LINE, floatArrayOf(l, t + y))
      segments += quarters(l + x, t + y, x, y, 2 * half, half)
      return Path(listOf(Subpath(l + x, t, segments, true)))
    }

    /** An arc of the oval in ([l], [t], [r], [b]), in degrees as Android takes them. */
    fun arc(
      l: Float,
      t: Float,
      r: Float,
      b: Float,
      start: Float,
      sweep: Float,
      center: Boolean,
    ): Path {
      val cx = (l + r) / 2
      val cy = (t + b) / 2
      val rx = (r - l) / 2
      val ry = (b - t) / 2
      val from = Math.toRadians(start.toDouble())
      val by = Math.toRadians(sweep.toDouble().coerceIn(-360.0, 360.0))
      val x0 = cx + rx * kotlin.math.cos(from).toFloat()
      val y0 = cy + ry * kotlin.math.sin(from).toFloat()
      val curve = quarters(cx, cy, rx, ry, from, by)
      return if (center) {
        Path(listOf(Subpath(cx, cy, listOf(Segment(LINE, floatArrayOf(x0, y0))) + curve, true)))
      } else {
        Path(listOf(Subpath(x0, y0, curve, false)))
      }
    }

    /**
     * Everything but [path], under the nonzero rule: an enormous rectangle, and each of [path]'s
     * subpaths winding the other way (a player may not keep a clip's even-odd rule).
     */
    fun outside(path: Path): Path {
      val h = DisplayListRc.HUGE
      val bounds = rect(-h, -h, h, h).subpaths.single()
      val sign = bounds.area() > 0
      val subpaths = path.subpaths.map { Subpath(it.x, it.y, it.segments, true) }
      return Path(
        listOf(bounds) +
          subpaths.map { sub ->
            // A contour inside an even number of others bounds what the path fills: wound against
            // the bounds, it cancels them. One inside an odd number (a hole, around an island)
            // winds with them, so that what it holds is outside the path again.
            val depth = subpaths.count { it !== sub && sub.within(it) }
            val against = depth % 2 == 0
            if (((sub.area() > 0) == sign) == against) sub.reversed() else sub
          },
      )
    }
  }
}
