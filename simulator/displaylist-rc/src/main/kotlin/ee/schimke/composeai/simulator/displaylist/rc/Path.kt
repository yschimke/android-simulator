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
            val depth = subpaths.count { it !== sub && it.contains(sub.x, sub.y) }
            val against = depth % 2 == 0
            if (((sub.area() > 0) == sign) == against) sub.reversed() else sub
          },
      )
    }
  }
}
