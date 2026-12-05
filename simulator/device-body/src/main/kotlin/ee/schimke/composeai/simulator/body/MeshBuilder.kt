// Ported from simee's crates/sim-core/src/body/mesh.rs (MIT, Copyright (c) 2024 Jason Pearson);
// see simulator/device-body/NOTICE.
package ee.schimke.composeai.simulator.body

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The procedural mesh for a [Body], authored flat (unfolded) in the body's frame: each panel a
 * rounded box (the outline extruded through the body's thickness, its front and back edges rounded
 * over by the bevel), the screens set flush into its faces with their own uvs, and the bump, keys,
 * crown and extra blocks as rounded boxes.
 *
 * A panel's skin is three parts: the cover glass round the front screen (and the front edge too
 * where [Finish.glassWraps]), the band round the sides, and the back (cover glass again where a
 * screen is set into it). The skin and the screens set into it close up into one watertight,
 * outward-facing surface. Triangles wind counter-clockwise seen from outside.
 */
internal class MeshBuilder {
  /** A run of the index buffer: what it draws and which panel it moves with. */
  class RawPart(
    val kind: PartKind,
    val display: Display?,
    val panel: Int,
    val first: Int,
    val count: Int,
    val vertexFirst: Int,
    val vertexCount: Int,
  )

  val positions = FloatBuf()
  val normals = FloatBuf()
  val uvs = FloatBuf()
  val indices = IntBuf()
  val parts = mutableListOf<RawPart>()

  val vertexCount: Int
    get() = positions.size / 3

  fun vertex(p: FloatArray, n: FloatArray, u: Float, v: Float): Int {
    positions.add(p[0], p[1], p[2])
    val l = sqrt(n[0] * n[0] + n[1] * n[1] + n[2] * n[2])
    if (l > 0f) normals.add(n[0] / l, n[1] / l, n[2] / l) else normals.add(0f, 0f, 1f)
    uvs.add(u.coerceIn(0f, 1f), v.coerceIn(0f, 1f))
    return vertexCount - 1
  }

  private fun pos(i: Int) =
    floatArrayOf(positions[3 * i], positions[3 * i + 1], positions[3 * i + 2])

  /** A triangle, unless it has no area (where an outline repeats a point). */
  fun tri(a: Int, b: Int, c: Int) {
    val pa = pos(a)
    val g = cross(sub(pos(b), pa), sub(pos(c), pa))
    if (g[0] * g[0] + g[1] * g[1] + g[2] * g[2] > 1e-14f) indices.add(a, b, c)
  }

  /**
   * A triangle unless two of its corners coincide: one with no area that runs along an edge another
   * face meets (a screen's edge on the body's) stays, so the surface has no seam.
   */
  fun triExact(a: Int, b: Int, c: Int) {
    fun near(x: FloatArray, y: FloatArray) =
      (0..2).sumOf { ((x[it] - y[it]) * (x[it] - y[it])).toDouble() } < 1e-10
    val pa = pos(a)
    val pb = pos(b)
    val pc = pos(c)
    if (!(near(pa, pb) || near(pb, pc) || near(pa, pc))) indices.add(a, b, c)
  }

  fun mark(): Int = indices.size

  fun cut(kind: PartKind, display: Display?, panel: Int, first: Int, end: Int, vertices: Int) {
    if (end > first)
      parts += RawPart(kind, display, panel, first, end - first, vertices, vertexCount - vertices)
  }

  fun part(kind: PartKind, panel: Int, display: Display? = null, build: () -> Unit) {
    val first = mark()
    val vertices = vertexCount
    build()
    cut(kind, display, panel, first, mark(), vertices)
  }

  /** The holes a [slab]'s caps leave for [fill] to close, and a side whose front edge is square. */
  class Faces(val front: RoundRect? = null, val back: RoundRect? = null, val flat: Side? = null)

  /**
   * A closed rounded box in [frame]: [outline0] in the local x/y plane, [depth] along local z
   * (centred), the edges of both caps rounded over by [bevel0] (but for [Faces.flat], where the
   * front goes straight down to the side). Its triangles come in three runs, front cap, band and
   * back cap; it returns where the second and third start.
   */
  fun slab(
    frame: Frame,
    outline0: RoundRect,
    depth: Float,
    bevel0: Float,
    faces: Faces = Faces(),
    wraps: Boolean = false,
  ): IntArray {
    val limit = min(outline0.hx, outline0.hy)
    val bevel = max(min(min(bevel0, depth / 2f), limit - MIN_RADIUS), 0f)
    val outline =
      outline0.copy(radii = FloatArray(4) { max(outline0.radii[it], bevel + MIN_RADIUS) })
    val ringLen = STEPS.points
    val bevelSteps = STEPS.bevel
    // Each ring: inset, z, and how much of its normal points out (xy) and along z.
    val rings = mutableListOf<FloatArray>()
    for (i in 0..bevelSteps) {
      val a = i.toFloat() / bevelSteps * HALF_PI
      val s = sin(a)
      val c = cos(a)
      rings += floatArrayOf(bevel * (1 - s), depth / 2f - bevel * (1 - c), s, c)
    }
    for (i in 0..bevelSteps) {
      val a = i.toFloat() / bevelSteps * HALF_PI
      val s = sin(a)
      val c = cos(a)
      rings += floatArrayOf(bevel * (1 - c), -depth / 2f + bevel * (1 - s), c, -s)
    }
    val flat = flatWeights(faces.flat)
    val square = outline.ring(0f)
    val base = vertexCount
    for ((r, ring) in rings.withIndex()) {
      val (inset, z, out0, along0) = ring
      val pts = outline.ring(inset)
      for (i in 0 until ringLen) {
        // On the front, a flat side drops straight to the side wall instead of rounding over.
        val w = if (r <= bevelSteps) flat[i] else 0f
        fun lerp(a: Float, b: Float) = a + (b - a) * w
        val px = lerp(pts.x[i], square.x[i])
        val py = lerp(pts.y[i], square.y[i])
        val out = if (r == 0) lerp(out0, 0f) else lerp(out0, 1f)
        val along = if (r == 0) lerp(along0, 1f) else lerp(along0, 0f)
        val p = frame.point(px, py, z)
        vertex(p, frame.dir(pts.nx[i] * out, pts.ny[i] * out, along), outline.u(px), outline.v(py))
      }
    }
    fun at(ring: Int, i: Int) = base + ring * ringLen + i % ringLen
    fun walls(from: Int, to: Int) {
      for (ring in from until to) {
        for (i in 0 until ringLen) {
          tri(at(ring, i), at(ring + 1, i), at(ring + 1, i + 1))
          tri(at(ring, i), at(ring + 1, i + 1), at(ring, i + 1))
        }
      }
    }
    cap(frame, outline, at(0, 0), depth / 2f, true, faces.front, faces.flat != null)
    val glass = if (wraps) bevelSteps else 0
    walls(0, glass)
    val band = mark()
    walls(glass, rings.size - 1)
    val back = mark()
    cap(frame, outline, at(rings.size - 1, 0), -depth / 2f, false, faces.back, false)
    return intArrayOf(band, back)
  }

  /**
   * Closes a slab's cap ring ([first] its first vertex): a fan, or the band between it and a hole.
   * [exact] keeps the band's triangles that have no area but lie along the hole's edge.
   */
  private fun cap(
    frame: Frame,
    outline: RoundRect,
    first: Int,
    z: Float,
    front: Boolean,
    hole: RoundRect?,
    exact: Boolean,
  ) {
    val normal = frame.dir(0f, 0f, if (front) 1f else -1f)
    val ringLen = STEPS.points
    fun o(i: Int) = first + i % ringLen
    if (hole != null) {
      val s0 = vertexCount
      val pts = hole.ring(0f)
      for (i in 0 until ringLen) {
        vertex(frame.point(pts.x[i], pts.y[i], z), normal, outline.u(pts.x[i]), outline.v(pts.y[i]))
      }
      fun s(i: Int) = s0 + i % ringLen
      fun t(a: Int, b: Int, c: Int) = if (exact) triExact(a, b, c) else tri(a, b, c)
      for (i in 0 until ringLen) {
        if (front) {
          t(o(i), o(i + 1), s(i + 1))
          t(o(i), s(i + 1), s(i))
        } else {
          t(o(i), s(i + 1), o(i + 1))
          t(o(i), s(i), s(i + 1))
        }
      }
    } else {
      val c =
        vertex(
          frame.point(outline.cx, outline.cy, z),
          normal,
          outline.u(outline.cx),
          outline.v(outline.cy),
        )
      for (i in 0 until ringLen) {
        if (front) tri(c, o(i), o(i + 1)) else tri(c, o(i + 1), o(i))
      }
    }
  }

  /**
   * A flat face over [outline] at local [z], facing local +z ([front]) or -z, with uvs from [uv]
   * (given body positions).
   */
  fun fill(
    frame: Frame,
    outline: RoundRect,
    z: Float,
    front: Boolean,
    uv: (FloatArray) -> FloatArray,
  ) {
    val normal = frame.dir(0f, 0f, if (front) 1f else -1f)
    val center = frame.point(outline.cx, outline.cy, z)
    val cuv = uv(center)
    val c = vertex(center, normal, cuv[0], cuv[1])
    val ringLen = STEPS.points
    val pts = outline.ring(0f)
    for (i in 0 until ringLen) {
      val p = frame.point(pts.x[i], pts.y[i], z)
      val t = uv(p)
      vertex(p, normal, t[0], t[1])
    }
    for (i in 0 until ringLen) {
      val v0 = c + 1 + i
      val v1 = c + 1 + (i + 1) % ringLen
      if (front) tri(c, v0, v1) else tri(c, v1, v0)
    }
  }

  /** The raw mesh for [body], flat (unfolded). */
  fun build(body: Body): MeshBuilder {
    val t = body.depth
    val panels = body.panels()
    val margin = body.bevel + MIN_RADIUS
    for ((pi, panel) in panels.withIndex()) {
      val cx = panel.centerX
      val cy = panel.centerY
      val frame = Frame.at(cx, cy, 0f)
      val shell =
        RoundRect(
          0f,
          0f,
          panel.width / 2f,
          panel.height / 2f,
          panel.radii.toFloatArray(),
          body.corner.exponent,
        )
      // The part of each face's screen on this panel, clear of the edges. A foldable's front screen
      // runs to the hinge: right up to it for one flexible display, else stopping half the gap
      // short.
      val fold = body.fold
      val hingeSide = fold?.hingeSide(pi)
      val flexible = fold != null && fold.screenGap <= 0f
      fun bounds(face: Face): FloatArray {
        val inner =
          floatArrayOf(
            cx - panel.width / 2f + margin,
            cx + panel.width / 2f - margin,
            cy - panel.height / 2f + margin,
            cy + panel.height / 2f - margin,
          )
        if (fold != null && hingeSide != null && face == Face.FRONT) {
          val near = if (flexible) 0f else max(fold.screenGap / 2f, margin)
          val at = fold.hinge.at
          when (hingeSide) {
            Side.RIGHT -> inner[1] = at - near
            Side.LEFT -> inner[0] = at + near
            Side.TOP -> inner[3] = at - near
            Side.BOTTOM -> inner[2] = at + near
          }
        }
        return inner
      }
      val square = if (flexible) hingeSide else null
      fun piece(face: Face): Pair<Screen, RoundRect>? {
        for (s in body.screens.filter { it.face == face }) {
          val sharp = if (face == Face.FRONT) square else null
          val rect = screenPiece(body, s, bounds(face), sharp) ?: continue
          return s to rect.copy(cx = rect.cx - cx, cy = rect.cy - cy)
        }
        return null
      }
      val front = piece(Face.FRONT)
      val back = piece(Face.BACK)
      val faces = Faces(front?.second, back?.second, if (front != null) square else null)
      val first = mark()
      val vertices = vertexCount
      val (band, backCap) = slab(frame, shell, t, body.bevel, faces, body.finish.glassWraps)
      val end = mark()
      cut(PartKind.GLASS, null, pi, first, band, vertices)
      cut(PartKind.SHELL, null, pi, band, backCap, vertices)
      // A back with a screen set into it is cover glass too.
      cut(if (back != null) PartKind.GLASS else PartKind.BACK, null, pi, backCap, end, vertices)
      for ((face, pc) in listOf(Face.FRONT to front, Face.BACK to back)) {
        if (pc == null) continue
        val (s, local) = pc
        val (l, r, bottom, top) = s.rect()
        val z = if (face == Face.FRONT) t / 2f else -t / 2f
        part(PartKind.SCREEN, pi, s.display) {
          fill(frame, local, z, face == Face.FRONT) { p ->
            val u = (p[0] - l) / (r - l)
            floatArrayOf(if (face == Face.FRONT) u else 1f - u, (top - p[1]) / (top - bottom))
          }
        }
      }
    }
    for (s in body.screens) {
      val c = s.cutout ?: continue
      val x = s.centerX + c.centerX
      val y = s.centerY + c.centerY
      val pi = body.panelAt(x, y)
      val p = panels[pi]
      val r = min(c.width, c.height) / 2f
      val world = RoundRect(x, y, c.width / 2f, c.height / 2f, FloatArray(4) { r }, 2f)
      val local = world.copy(cx = x - p.centerX, cy = y - p.centerY)
      val front = s.face == Face.FRONT
      val z = if (front) t / 2f + CUTOUT_LIFT else -t / 2f - CUTOUT_LIFT
      part(PartKind.CUTOUT, pi) {
        fill(Frame.at(p.centerX, p.centerY, 0f), local, z, front) { q ->
          floatArrayOf(world.u(q[0]), world.v(q[1]))
        }
      }
    }
    body.bump?.let { bump ->
      val pi = body.panelAt(bump.centerX, bump.centerY)
      val frame = Frame.back(bump.centerX, bump.centerY, -t / 2f + (EMBED - bump.proud) / 2f)
      val shape =
        RoundRect(
          0f,
          0f,
          bump.width / 2f,
          bump.height / 2f,
          FloatArray(4) { bump.corner.radius },
          bump.corner.exponent,
        )
      val bevel = (0.3f * bump.proud).coerceIn(0.2f, 0.7f)
      part(PartKind.BUMP, pi) { slab(frame, shape, bump.proud + EMBED, bevel) }
    }
    class SideKey(
      val kind: PartKind,
      val side: Side,
      val at: Float,
      val across: Float,
      val along: Float,
      val radius: Float,
      val depth: Float,
      val bevel: Float,
    )
    val keys =
      body.buttons
        .map {
          SideKey(
            PartKind.BUTTON,
            it.side,
            it.at,
            it.width,
            it.length,
            min(it.width, it.length) / 2f,
            it.depth,
            (0.5f * it.depth).coerceIn(0.05f, 0.2f),
          )
        }
        .toMutableList()
    body.crown?.let {
      keys +=
        SideKey(
          PartKind.CROWN,
          it.side,
          it.at,
          it.diameter,
          it.diameter,
          it.diameter / 2f,
          it.length,
          0.4f,
        )
    }
    for (k in keys) {
      val (ox, oy) =
        when (k.side) {
          Side.LEFT -> -body.width / 2f to k.at
          Side.RIGHT -> body.width / 2f to k.at
          Side.TOP -> k.at to body.height / 2f
          Side.BOTTOM -> k.at to -body.height / 2f
        }
      val pi = body.panelAt(ox, oy)
      val p = panels[pi]
      val outline =
        RoundRect(
          p.centerX,
          p.centerY,
          p.width / 2f,
          p.height / 2f,
          p.radii.toFloatArray(),
          body.corner.exponent,
        )
      // Where the band's outline is at the key's middle, and how far it falls away by the key's
      // ends
      // (a round case): the key is sunk that much deeper so its back stays inside.
      val edge = outline.edge(k.side, k.at)
      val sag =
        max(
          edge -
            min(
              outline.edge(k.side, k.at - k.along / 2f),
              outline.edge(k.side, k.at + k.along / 2f),
            ),
          0f,
        )
      fun place(kind: PartKind, grow: Float, proud: Float, bevel: Float) {
        val depth = proud + EMBED + sag
        val mid = edge + (proud - EMBED - sag) / 2f
        val origin =
          when (k.side) {
            Side.LEFT -> floatArrayOf(p.centerX - mid, k.at, 0f)
            Side.RIGHT -> floatArrayOf(p.centerX + mid, k.at, 0f)
            Side.TOP -> floatArrayOf(k.at, p.centerY + mid, 0f)
            Side.BOTTOM -> floatArrayOf(k.at, p.centerY - mid, 0f)
          }
        val shape =
          RoundRect(
            0f,
            0f,
            k.across / 2f + grow,
            k.along / 2f + grow,
            FloatArray(4) { k.radius + grow },
            2f,
          )
        part(kind, pi) { slab(Frame.side(k.side, origin), shape, depth, bevel) }
      }
      // The recess the key is machined into, a hair proud of the side so it shows round the key.
      place(PartKind.RECESS, RECESS, RECESS_LIFT, 0f)
      place(k.kind, 0f, k.depth, k.bevel)
    }
    // Each extra block is a part of its own, on the panel its centre is on.
    for (x in body.extras) {
      val pi = body.panelAt(x.centerX, x.centerY)
      val shape =
        RoundRect(
          0f,
          0f,
          x.width / 2f,
          x.height / 2f,
          FloatArray(4) { x.corner.radius },
          x.corner.exponent,
        )
      part(x.kind, pi) {
        slab(Frame.tilted(x.centerX, x.centerY, x.centerZ, x.tilt), shape, x.depth, x.bevel)
      }
    }
    return this
  }

  companion object {
    /** The smallest corner radius drawn, mm: a square corner is rounded this much. */
    const val MIN_RADIUS = 0.3f
    /** How far a bump, button or crown sinks into the body, mm, so no seam shows where it sits. */
    const val EMBED = 0.3f
    /**
     * How much wider than its key a recess is on every side, mm, and how far it stands off the
     * side.
     */
    const val RECESS = 0.22f
    const val RECESS_LIFT = 0.03f
    /** How far a cutout floats off the screen it sits on, mm (draw it after the screen). */
    const val CUTOUT_LIFT = 0.05f
    /** The smallest piece of a screen drawn, mm. */
    const val MIN_PIECE = 0.001f

    const val HALF_PI = (PI / 2).toFloat()

    /** Points on each rounded corner (ends included) and steps across each rounded-over edge. */
    val STEPS = Steps(16, 6)

    /**
     * The corner radius of the opening a screen is set into, mm, in a body whose outline's corner
     * has [exponent]: a continuous corner reaches further along its edges than the circle it reads
     * as.
     */
    fun openingRadius(s: Screen, exponent: Float): Float =
      when (s.shape) {
        Shape.ROUND -> min(s.width, s.height) / 2f
        Shape.ROUNDED -> s.cornerRadius * reach(exponent)
        Shape.RECTANGLE -> MIN_RADIUS
      }

    /** How much further than a circular corner a superellipse one of [exponent] reaches. */
    private fun reach(exponent: Float): Float =
      if (exponent <= 2f) 1f else (1f - sqrt(0.5f)) / (1f - 0.5f.pow(1f / exponent))

    /**
     * The part of screen [s] inside [bounds] (left, right, bottom, top), in body coordinates: its
     * own corners where they fall inside, small corners where a hinge cuts it, and none on the side
     * [sharp] names where it is cut: there it meets the screen's other half.
     */
    fun screenPiece(body: Body, s: Screen, bounds: FloatArray, sharp: Side?): RoundRect? {
      val (l, r, b, t) = s.rect()
      val cl = max(l, bounds[0])
      val cr = min(r, bounds[1])
      val cb = max(b, bounds[2])
      val ct = min(t, bounds[3])
      if (cr - cl < MIN_PIECE || ct - cb < MIN_PIECE) return null
      val exponent = if (s.shape == Shape.ROUND) 2f else body.corner.exponent
      val radius = openingRadius(s, body.corner.exponent)
      val keepL = cl == l
      val keepR = cr == r
      val keepB = cb == b
      val keepT = ct == t
      fun corner(a: Boolean, c: Boolean) = if (a && c) radius else MIN_RADIUS
      val radii =
        floatArrayOf(
          corner(keepR, keepT),
          corner(keepL, keepT),
          corner(keepL, keepB),
          corner(keepR, keepB),
        )
      val cut =
        when (sharp) {
          Side.RIGHT -> !keepR
          Side.LEFT -> !keepL
          Side.TOP -> !keepT
          Side.BOTTOM -> !keepB
          null -> false
        }
      if (cut && sharp != null) for (k in sideQuadrants(sharp)) radii[k] = 0f
      return RoundRect(
        (cl + cr) / 2f,
        (cb + ct) / 2f,
        (cr - cl) / 2f,
        (ct - cb) / 2f,
        radii,
        exponent,
      )
    }

    /** The two corners (indices into [RoundRect.radii]) on a side. */
    private fun sideQuadrants(side: Side): IntArray =
      when (side) {
        Side.RIGHT -> intArrayOf(0, 3)
        Side.TOP -> intArrayOf(0, 1)
        Side.LEFT -> intArrayOf(1, 2)
        Side.BOTTOM -> intArrayOf(2, 3)
      }

    /**
     * How square the front edge is at each outline point, 0 (rounded over) to 1 (square), for a
     * slab whose front edge on [side] is flat: 1 along the side, easing to 0 round its two corners.
     */
    private fun flatWeights(side: Side?): FloatArray {
      val w = FloatArray(STEPS.points)
      if (side == null) return w
      val at =
        when (side) {
          Side.RIGHT -> 0
          Side.TOP -> 1
          Side.LEFT -> 2
          Side.BOTTOM -> 3
        }
      for (k in 0 until 4) {
        for (j in 0..STEPS.corner) {
          val t = j.toFloat() / STEPS.corner
          if (k == at) w[k * (STEPS.corner + 1) + j] = 1f - t
          else if ((k + 1) % 4 == at) w[k * (STEPS.corner + 1) + j] = t
        }
      }
      return w
    }

    fun cross(a: FloatArray, b: FloatArray) =
      floatArrayOf(a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])

    fun sub(a: FloatArray, b: FloatArray) = floatArrayOf(a[0] - b[0], a[1] - b[1], a[2] - b[2])
  }
}

/**
 * The meshing: points per rounded corner (ends included) and steps across each rounded-over edge.
 */
internal class Steps(val corner: Int, val bevel: Int) {
  /** Points round an outline. */
  val points: Int
    get() = 4 * (corner + 1)
}

/** A local frame: an origin and a right-handed basis, local z the way the part extrudes. */
internal class Frame(
  val origin: FloatArray,
  val ex: FloatArray,
  val ey: FloatArray,
  val ez: FloatArray,
) {
  fun dir(x: Float, y: Float, z: Float) = FloatArray(3) { ex[it] * x + ey[it] * y + ez[it] * z }

  fun point(x: Float, y: Float, z: Float) =
    FloatArray(3) { origin[it] + ex[it] * x + ey[it] * y + ez[it] * z }

  companion object {
    fun at(x: Float, y: Float, z: Float) =
      Frame(
        floatArrayOf(x, y, z),
        floatArrayOf(1f, 0f, 0f),
        floatArrayOf(0f, 1f, 0f),
        floatArrayOf(0f, 0f, 1f),
      )

    /** As [at], leaning back about its x axis by [tilt] radians (local +y tips to -z). */
    fun tilted(x: Float, y: Float, z: Float, tilt: Float): Frame {
      if (tilt == 0f) return at(x, y, z)
      val s = sin(tilt)
      val c = cos(tilt)
      return Frame(
        floatArrayOf(x, y, z),
        floatArrayOf(1f, 0f, 0f),
        floatArrayOf(0f, c, -s),
        floatArrayOf(0f, s, c),
      )
    }

    /** Local z out of the back face. */
    fun back(x: Float, y: Float, z: Float) =
      basis(floatArrayOf(x, y, z), floatArrayOf(0f, 1f, 0f), floatArrayOf(0f, 0f, -1f))

    /** Local z out of a side, local y along it. */
    fun side(side: Side, origin: FloatArray) =
      when (side) {
        Side.LEFT -> basis(origin, floatArrayOf(0f, 1f, 0f), floatArrayOf(-1f, 0f, 0f))
        Side.RIGHT -> basis(origin, floatArrayOf(0f, 1f, 0f), floatArrayOf(1f, 0f, 0f))
        Side.TOP -> basis(origin, floatArrayOf(1f, 0f, 0f), floatArrayOf(0f, 1f, 0f))
        Side.BOTTOM -> basis(origin, floatArrayOf(1f, 0f, 0f), floatArrayOf(0f, -1f, 0f))
      }

    private fun basis(origin: FloatArray, ey: FloatArray, ez: FloatArray) =
      Frame(origin, MeshBuilder.cross(ey, ez), ey, ez)
  }
}

/** Points round an outline and their outward normals in its plane. */
internal class Outline(val x: FloatArray, val y: FloatArray, val nx: FloatArray, val ny: FloatArray)

/**
 * A rounded rectangle in a frame's x/y plane, centred at ([cx], [cy]) with half extents [hx], [hy],
 * each corner a superellipse quadrant of [exponent]; [radii] are top-right, top-left, bottom-left,
 * bottom-right.
 */
internal data class RoundRect(
  val cx: Float,
  val cy: Float,
  val hx: Float,
  val hy: Float,
  val radii: FloatArray,
  val exponent: Float,
) {
  /** The planar u of x across the outline's bounds. */
  fun u(x: Float) = (x - (cx - hx)) / (2f * hx)

  /** The planar v of y down the outline's bounds. */
  fun v(y: Float) = ((cy + hy) - y) / (2f * hy)

  /**
   * The outline shrunk by [inset] about the same corner centres, counter-clockwise from the
   * top-right corner's right end, each point with its outward normal. Corners that meet (a circle)
   * repeat a point; the triangles that makes are dropped.
   */
  fun ring(inset: Float): Outline {
    val steps = MeshBuilder.STEPS
    val n = max(exponent, 1f)
    val limit = min(hx, hy)
    val count = steps.points
    val xs = FloatArray(count)
    val ys = FloatArray(count)
    val nxs = FloatArray(count)
    val nys = FloatArray(count)
    var idx = 0
    for (k in 0 until 4) {
      val qx = QUADRANTS[k][0]
      val qy = QUADRANTS[k][1]
      val r0 = radii[k].coerceIn(0f, max(limit, 0f))
      val ccx = cx + qx * (hx - r0)
      val ccy = cy + qy * (hy - r0)
      val r = max(r0 - inset, 0f)
      for (j in 0..steps.corner) {
        val theta = (k + j.toFloat() / steps.corner) * MeshBuilder.HALF_PI
        // Each corner keeps to its quadrant, and its ends land exactly on the axes, so corners that
        // meet repeat the same point.
        fun snap(v: Float) = if (abs(v) < 1e-6f) 0f else abs(v)
        val s = snap(sin(theta)) * qy
        val co = snap(cos(theta)) * qx
        fun shape(v: Float, e: Float) = sign(v) * abs(v).pow(e)
        val px = shape(co, 2f / n)
        val py = shape(s, 2f / n)
        val gx = shape(co, 2f * (n - 1f) / n)
        val gy = shape(s, 2f * (n - 1f) / n)
        val len = max(hypot(gx, gy), 1e-12f)
        xs[idx] = ccx + r * px
        ys[idx] = ccy + r * py
        nxs[idx] = gx / len
        nys[idx] = gy / len
        idx++
      }
    }
    return Outline(xs, ys, nxs, nys)
  }

  /** How far the outline reaches from its centre toward [side], at [at] along that side. */
  fun edge(side: Side, at: Float): Float {
    val horizontal = side == Side.LEFT || side == Side.RIGHT
    val half = if (horizontal) hx else hy
    val halfAlong = if (horizontal) hy else hx
    val rel = at - if (horizontal) cy else cx
    val limit = min(hx, hy)
    val k =
      when (side) {
        Side.RIGHT -> if (rel >= 0f) 0 else 3
        Side.TOP -> if (rel >= 0f) 0 else 1
        Side.LEFT -> if (rel >= 0f) 1 else 2
        Side.BOTTOM -> if (rel >= 0f) 3 else 2
      }
    val r = radii[k].coerceIn(0f, max(limit, 0f))
    val past = abs(rel) - (halfAlong - r)
    if (past <= 0f || r <= 0f) return half
    val n = max(exponent, 1f)
    val d = min(past / r, 1f)
    return half - r + r * max(1f - d.pow(n), 0f).pow(1f / n)
  }

  override fun equals(other: Any?): Boolean = this === other

  override fun hashCode(): Int = System.identityHashCode(this)

  private companion object {
    /** The corners' quadrants, in the order [radii] lists them (counter-clockwise). */
    val QUADRANTS =
      arrayOf(
        floatArrayOf(1f, 1f),
        floatArrayOf(-1f, 1f),
        floatArrayOf(-1f, -1f),
        floatArrayOf(1f, -1f),
      )
  }
}

/** A growable float buffer. */
internal class FloatBuf {
  private var data = FloatArray(1024)
  var size = 0
    private set

  operator fun get(i: Int) = data[i]

  fun add(vararg v: Float) {
    if (size + v.size > data.size) data = data.copyOf(max(data.size * 2, size + v.size))
    for (x in v) data[size++] = x
  }
}

/** A growable int buffer. */
internal class IntBuf {
  private var data = IntArray(1024)
  var size = 0
    private set

  operator fun get(i: Int) = data[i]

  fun add(vararg v: Int) {
    if (size + v.size > data.size) data = data.copyOf(max(data.size * 2, size + v.size))
    for (x in v) data[size++] = x
  }
}
