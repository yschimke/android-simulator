package ee.schimke.composeai.cli.simulator.desktop

import java.awt.geom.Path2D
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * A vector drawable's `android:pathData`, SVG path syntax, as a Java2D path: every command of `M L
 * H V C S Q T A Z` in both cases, with numbers as Android's parser takes them (`1.5.5` is two
 * numbers, a `-` starts the next one, an arc's flags may run into the numbers after them).
 */
internal object PathData {

  fun parse(data: String): Path2D.Float {
    val path = Path2D.Float()
    val s = Scanner(data)
    var cx = 0f
    var cy = 0f
    var startX = 0f
    var startY = 0f
    // The last control point, for S/s and T/t.
    var ctrlX = 0f
    var ctrlY = 0f
    var prev = ' '
    var command = ' '
    var started = false
    while (true) {
      s.skipSeparators()
      if (s.done) break
      val c = s.peek()
      if (c.isLetter()) {
        command = c
        s.next()
      } else if (command == ' ') {
        break // numbers with no command: malformed
      }
      val rel = command.isLowerCase()
      val ox = if (rel) cx else 0f
      val oy = if (rel) cy else 0f
      fun ensureStarted() {
        if (!started) {
          path.moveTo(cx, cy)
          started = true
        }
      }
      when (command.uppercaseChar()) {
        'M' -> {
          cx = ox + s.number()
          cy = oy + s.number()
          path.moveTo(cx, cy)
          started = true
          startX = cx
          startY = cy
          // Further pairs after a move are lines.
          command = if (rel) 'l' else 'L'
        }
        'L' -> {
          ensureStarted()
          cx = ox + s.number()
          cy = oy + s.number()
          path.lineTo(cx, cy)
        }
        'H' -> {
          ensureStarted()
          cx = ox + s.number()
          path.lineTo(cx, cy)
        }
        'V' -> {
          ensureStarted()
          cy = oy + s.number()
          path.lineTo(cx, cy)
        }
        'C' -> {
          ensureStarted()
          val x1 = ox + s.number()
          val y1 = oy + s.number()
          ctrlX = ox + s.number()
          ctrlY = oy + s.number()
          cx = ox + s.number()
          cy = oy + s.number()
          path.curveTo(x1, y1, ctrlX, ctrlY, cx, cy)
        }
        'S' -> {
          ensureStarted()
          val reflect = prev.uppercaseChar() == 'C' || prev.uppercaseChar() == 'S'
          val x1 = if (reflect) 2 * cx - ctrlX else cx
          val y1 = if (reflect) 2 * cy - ctrlY else cy
          ctrlX = ox + s.number()
          ctrlY = oy + s.number()
          cx = ox + s.number()
          cy = oy + s.number()
          path.curveTo(x1, y1, ctrlX, ctrlY, cx, cy)
        }
        'Q' -> {
          ensureStarted()
          ctrlX = ox + s.number()
          ctrlY = oy + s.number()
          cx = ox + s.number()
          cy = oy + s.number()
          path.quadTo(ctrlX, ctrlY, cx, cy)
        }
        'T' -> {
          ensureStarted()
          val reflect = prev.uppercaseChar() == 'Q' || prev.uppercaseChar() == 'T'
          ctrlX = if (reflect) 2 * cx - ctrlX else cx
          ctrlY = if (reflect) 2 * cy - ctrlY else cy
          cx = ox + s.number()
          cy = oy + s.number()
          path.quadTo(ctrlX, ctrlY, cx, cy)
        }
        'A' -> {
          ensureStarted()
          val rx = s.number()
          val ry = s.number()
          val rotation = s.number()
          val large = s.flag()
          val sweep = s.flag()
          val x = ox + s.number()
          val y = oy + s.number()
          arc(path, cx, cy, rx, ry, rotation, large, sweep, x, y)
          cx = x
          cy = y
        }
        'Z' -> {
          if (started) path.closePath()
          cx = startX
          cy = startY
          // A new subpath starts at the closed one's start.
          path.moveTo(cx, cy)
        }
        else -> break
      }
      prev = command
      if (command.uppercaseChar() == 'Z') command = ' '
    }
    return path
  }

  /** Appends an SVG elliptical arc from ([x0], [y0]) to ([x], [y]) as cubic curves. */
  private fun arc(
    path: Path2D.Float,
    x0: Float,
    y0: Float,
    rxIn: Float,
    ryIn: Float,
    rotationDeg: Float,
    large: Boolean,
    sweep: Boolean,
    x: Float,
    y: Float,
  ) {
    if (x0 == x && y0 == y) return
    var rx = abs(rxIn.toDouble())
    var ry = abs(ryIn.toDouble())
    if (rx == 0.0 || ry == 0.0) {
      path.lineTo(x, y)
      return
    }
    val phi = rotationDeg * PI / 180
    val cosPhi = cos(phi)
    val sinPhi = sin(phi)
    val dx = (x0 - x) / 2.0
    val dy = (y0 - y) / 2.0
    val x1p = cosPhi * dx + sinPhi * dy
    val y1p = -sinPhi * dx + cosPhi * dy
    val lambda = (x1p * x1p) / (rx * rx) + (y1p * y1p) / (ry * ry)
    if (lambda > 1) {
      rx *= sqrt(lambda)
      ry *= sqrt(lambda)
    }
    val num = rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p
    val den = rx * rx * y1p * y1p + ry * ry * x1p * x1p
    var coef = if (den == 0.0) 0.0 else sqrt(maxOf(0.0, num / den))
    if (large == sweep) coef = -coef
    val cxp = coef * rx * y1p / ry
    val cyp = -coef * ry * x1p / rx
    val centerX = cosPhi * cxp - sinPhi * cyp + (x0 + x) / 2.0
    val centerY = sinPhi * cxp + cosPhi * cyp + (y0 + y) / 2.0
    fun angle(ux: Double, uy: Double, vx: Double, vy: Double): Double {
      val dot = ux * vx + uy * vy
      val len = sqrt(ux * ux + uy * uy) * sqrt(vx * vx + vy * vy)
      val a = acos((dot / len).coerceIn(-1.0, 1.0))
      return if (ux * vy - uy * vx < 0) -a else a
    }
    val theta1 = angle(1.0, 0.0, (x1p - cxp) / rx, (y1p - cyp) / ry)
    var delta = angle((x1p - cxp) / rx, (y1p - cyp) / ry, (-x1p - cxp) / rx, (-y1p - cyp) / ry)
    if (!sweep && delta > 0) delta -= 2 * PI
    if (sweep && delta < 0) delta += 2 * PI
    val segments = ceil(abs(delta) / (PI / 2)).toInt().coerceAtLeast(1)
    val step = delta / segments
    val t = 4.0 / 3.0 * tan(step / 4)
    var a = theta1
    for (i in 0 until segments) {
      val cosA = cos(a)
      val sinA = sin(a)
      val cosB = cos(a + step)
      val sinB = sin(a + step)
      fun px(ex: Double, ey: Double) = (centerX + rx * ex * cosPhi - ry * ey * sinPhi).toFloat()
      fun py(ex: Double, ey: Double) = (centerY + rx * ex * sinPhi + ry * ey * cosPhi).toFloat()
      path.curveTo(
        px(cosA - t * sinA, sinA + t * cosA),
        py(cosA - t * sinA, sinA + t * cosA),
        px(cosB + t * sinB, sinB - t * cosB),
        py(cosB + t * sinB, sinB - t * cosB),
        px(cosB, sinB),
        py(cosB, sinB),
      )
      a += step
    }
  }

  private class Scanner(val s: String) {
    var i = 0
    val done: Boolean
      get() = i >= s.length

    fun peek(): Char = s[i]

    fun next(): Char = s[i++]

    fun skipSeparators() {
      while (i < s.length && (s[i].isWhitespace() || s[i] == ',')) i++
    }

    fun flag(): Boolean {
      skipSeparators()
      if (done) throw IllegalArgumentException("a path's arc ends early")
      return when (next()) {
        '0' -> false
        '1' -> true
        else -> throw IllegalArgumentException("an arc flag is 0 or 1")
      }
    }

    fun number(): Float {
      skipSeparators()
      val start = i
      if (i < s.length && (s[i] == '-' || s[i] == '+')) i++
      var dot = false
      var digits = false
      while (i < s.length) {
        val c = s[i]
        when {
          c.isDigit() -> digits = true
          c == '.' && !dot -> dot = true
          (c == 'e' || c == 'E') && digits -> {
            i++
            if (i < s.length && (s[i] == '-' || s[i] == '+')) i++
            while (i < s.length && s[i].isDigit()) i++
            break
          }
          else -> break
        }
        i++
      }
      if (!digits) throw IllegalArgumentException("expected a number at $start in a path")
      return s.substring(start, i).toFloat()
    }
  }
}
