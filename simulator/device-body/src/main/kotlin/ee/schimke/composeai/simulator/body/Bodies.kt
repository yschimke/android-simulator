// Ported from simee's crates/sim-core/src/body/mod.rs and mesh.rs (MIT, Copyright (c) 2024 Jason
// Pearson); see simulator/device-body/NOTICE.
package ee.schimke.composeai.simulator.body

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * One drawable piece of a body's mesh, in the body frame (millimetres), already folded to the hinge
 * angle the mesh was asked for. [color] is linear RGB; [normals] are unit length; [indices] are
 * triangles wound counter-clockwise seen from outside, into this part's own vertices. [uvs] are set
 * on [Role.SCREEN] parts only: u is 0 at the screen's left edge and 1 at its right, v is 0 at its
 * top and 1 at its bottom, so a frame's top row lands at the top.
 */
class MeshPart(
  val role: Role,
  val surface: Surface,
  val color: FloatArray,
  val positions: FloatArray,
  val normals: FloatArray,
  val uvs: FloatArray?,
  val indices: IntArray,
  /** What the part is in detail; [role] is [PartKind.role]. */
  val kind: PartKind = defaultKind(role),
  /** The display a [Role.SCREEN] part shows. */
  val display: Display? = null,
  /** How metallic the part shades, 0 or 1. */
  val metallic: Float = surface.metallic,
  /** How rough the part shades, 0 (a mirror) to 1. */
  val roughness: Float = surface.roughness,
) {
  /** The number of vertices. */
  val vertexCount: Int
    get() = positions.size / 3

  override fun toString(): String = "MeshPart($kind, $surface, ${indices.size / 3} triangles)"

  private companion object {
    fun defaultKind(role: Role): PartKind =
      when (role) {
        Role.GLASS -> PartKind.GLASS
        Role.SHELL -> PartKind.SHELL
        Role.BACK -> PartKind.BACK
        Role.SCREEN -> PartKind.SCREEN
        Role.DETAIL -> PartKind.TRIM
      }
  }
}

/** A body's mesh: its parts, and the box they fill ([min] and [max] corners, mm). */
class Mesh(val parts: List<MeshPart>) {
  val min: FloatArray = FloatArray(3) { Float.POSITIVE_INFINITY }
  val max: FloatArray = FloatArray(3) { Float.NEGATIVE_INFINITY }

  init {
    for (p in parts) {
      for (i in 0 until p.positions.size / 3) {
        for (k in 0..2) {
          min[k] = min(min[k], p.positions[3 * i + k])
          max[k] = max(max[k], p.positions[3 * i + k])
        }
      }
    }
    if (parts.isEmpty()) {
      min.fill(0f)
      max.fill(0f)
    }
  }

  /** The parts of [role]. */
  fun parts(role: Role): List<MeshPart> = parts.filter { it.role == role }

  /** The screen part showing [display], if the body has one. */
  fun screen(display: Display = Display.MAIN): MeshPart? = parts.firstOrNull {
    it.role == Role.SCREEN && it.display == display
  }
}

/**
 * The device bodies the 3D view draws: the table of published devices, generic bodies built round
 * any screen, and the mesh of each.
 */
object Bodies {
  /** How far off a row's screen a requested size may be and still be that row's, pixels. */
  const val SCREEN_TOLERANCE_PX = 2

  /** The shortest a generic body's screen is drawn, mm: a smaller screen is drawn at this size. */
  const val MIN_SCREEN_MM = 10f

  /** The longest a generic body's screen is drawn, mm: a larger screen is drawn at this size. */
  const val MAX_SCREEN_MM = 5000f

  private val generics = HashMap<String, Body>()

  /** Every row of the table: phones, tablets, watches, foldables, TVs and the reference screens. */
  fun all(): List<Body> = Table.rows

  /**
   * The row named [name]: its name, its id or one of its aliases (case is ignored if no exact
   * match).
   */
  fun named(name: String): Body? =
    all().firstOrNull { it.name == name || it.id == name || name in it.aliases }
      ?: all().firstOrNull {
        it.name.equals(name, true) ||
          it.id.equals(name, true) ||
          it.aliases.any { a -> a.equals(name, true) }
      }

  /**
   * The table row whose screen matches widthPx x heightPx (either orientation, small tolerance) for
   * the form factor, else a generic body built round that screen at dpi. round = a round watch
   * face.
   *
   * A row matched the other way round keeps its natural orientation: [quarterTurns] says how to
   * turn it. A generic body is built in the screen's own orientation, so a landscape screen gets a
   * landscape body. A screen too small or too large to draw at [dpi] is drawn at
   * [MIN_SCREEN_MM]..[MAX_SCREEN_MM] instead, at its own aspect.
   */
  fun forScreen(
    widthPx: Int,
    heightPx: Int,
    dpi: Int,
    formFactor: FormFactor,
    round: Boolean = false,
  ): Body {
    val w = max(1, widthPx)
    val h = max(1, heightPx)
    row(w, h, formFactor, round)?.let {
      return it
    }
    var ppi = if (dpi > 0) dpi.toFloat() else 160f
    val short = min(w, h) * MM_PER_INCH / ppi
    if (short < MIN_SCREEN_MM) ppi = min(w, h) * MM_PER_INCH / MIN_SCREEN_MM
    val long = max(w, h) * MM_PER_INCH / ppi
    if (long > MAX_SCREEN_MM) ppi = max(w, h) * MM_PER_INCH / MAX_SCREEN_MM
    // A watch face that isn't round is drawn square-cornered.
    val shape =
      when {
        round -> Shape.ROUND
        formFactor == FormFactor.WATCH -> Shape.RECTANGLE
        else -> Table.referenceShape(Platform.ANDROID, formFactor)
      }
    val id =
      Table.genericId(Platform.ANDROID, formFactor, w, h, ppi, shape, null, Table.HingeSpec())
    synchronized(generics) {
      return generics.getOrPut(id) {
        Table.generic(Platform.ANDROID, formFactor, w, h, ppi, shape, null, Table.HingeSpec())
      }
    }
  }

  /**
   * A book-style foldable built round its two screens: the inner one ([innerPx], unfolded, in its
   * natural orientation) on the front across both panels, the cover one ([outerPx]) on the back of
   * panel 0, both at [dpi]. The simulator's `foldable` device, whose screens no published row has.
   */
  fun foldable(innerPx: Pair<Int, Int>, outerPx: Pair<Int, Int>, dpi: Int): Body {
    val ppi = if (dpi > 0) dpi.toFloat() else 160f
    val (w, h) = innerPx
    val shape = Table.referenceShape(Platform.ANDROID, FormFactor.FOLDABLE)
    val id =
      Table.genericId(
        Platform.ANDROID,
        FormFactor.FOLDABLE,
        w,
        h,
        ppi,
        shape,
        outerPx,
        Table.HingeSpec(),
      )
    synchronized(generics) {
      return generics.getOrPut(id) {
        Table.generic(
          Platform.ANDROID,
          FormFactor.FOLDABLE,
          w,
          h,
          ppi,
          shape,
          outerPx,
          Table.HingeSpec(),
        )
      }
    }
  }

  /**
   * The row of [formFactor] showing a [w] by [h] screen: exact first, then within the tolerance.
   */
  private fun row(w: Int, h: Int, formFactor: FormFactor, round: Boolean): Body? {
    val candidates =
      all().filter {
        it.formFactor == formFactor &&
          (formFactor != FormFactor.WATCH || (it.screen.round == round))
      }
    candidates
      .firstOrNull { it.screenPx == (w to h) || it.screenPx == (h to w) }
      ?.let {
        return it
      }
    fun off(b: Body): Int {
      val (bw, bh) = b.screenPx
      return min(
        max(kotlin.math.abs(bw - w), kotlin.math.abs(bh - h)),
        max(kotlin.math.abs(bh - w), kotlin.math.abs(bw - h)),
      )
    }
    return candidates.filter { off(it) <= SCREEN_TOLERANCE_PX }.minByOrNull(::off)
  }

  /**
   * How many quarter turns counter-clockwise (seen from the front) [body] is drawn at so its screen
   * reads the way a [widthPx] by [heightPx] frame does: 1 when the frame is landscape and the
   * screen portrait or the other way round, else 0. Turned, a screen uv (u, v) samples the frame at
   * (v, 1 - u). The screen is [display] (a foldable's cover screen, say), else the front one.
   */
  fun quarterTurns(body: Body, widthPx: Int, heightPx: Int, display: Display? = null): Int {
    val (sw, sh) = display?.let { body.screen(it)?.px } ?: body.screenPx
    if (sw == sh || widthPx == heightPx) return 0
    return if ((sw > sh) != (widthPx > heightPx)) 1 else 0
  }

  /**
   * The body's mesh with a foldable opened to [hingeDegrees] (180 = open flat, 0 closed screen to
   * screen, above 180 folded back where the hinge allows; clamped to the hinge's range). Panel 0
   * stays put and panel 1 turns about the hinge axis ([HingeAxis.transform]). hingeDegrees: 180 =
   * open flat, only used by foldables.
   */
  fun mesh(body: Body, hingeDegrees: Float = 180f): Mesh {
    val b = MeshBuilder().build(body)
    val turn = body.fold?.hinge?.transform(hingeDegrees)
    val out = mutableListOf<MeshPart>()
    val screens = LinkedHashMap<Display, MutableList<MeshPart>>()
    for (raw in b.parts) {
      val m = if (raw.panel == 1) turn else null
      val part = extract(b, raw, m, body.finish)
      if (raw.kind == PartKind.SCREEN) {
        val d = raw.display ?: Display.MAIN
        val list = screens[d]
        if (list == null) {
          screens[d] = mutableListOf(part)
          out += part
        } else {
          list += part
        }
      } else {
        out += part
      }
    }
    // One part per display: a foldable's inner screen, a half on each panel, is joined into one.
    val joined = out.map { p ->
      if (p.role == Role.SCREEN) {
        val list = screens.getValue(p.display ?: Display.MAIN)
        if (list.size == 1) p else join(list)
      } else p
    }
    return Mesh(joined)
  }

  private fun extract(
    b: MeshBuilder,
    raw: MeshBuilder.RawPart,
    m: FloatArray?,
    finish: Finish,
  ): MeshPart {
    val remap = HashMap<Int, Int>()
    val order = ArrayList<Int>()
    val indices = IntArray(raw.count)
    for (k in 0 until raw.count) {
      val v = b.indices[raw.first + k]
      indices[k] = remap.getOrPut(v) { order.add(v).let { order.size - 1 } }
    }
    val n = order.size
    val positions = FloatArray(3 * n)
    val normals = FloatArray(3 * n)
    val screen = raw.kind == PartKind.SCREEN
    val uvs = if (screen) FloatArray(2 * n) else null
    for ((i, v) in order.withIndex()) {
      val px = b.positions[3 * v]
      val py = b.positions[3 * v + 1]
      val pz = b.positions[3 * v + 2]
      val nx = b.normals[3 * v]
      val ny = b.normals[3 * v + 1]
      val nz = b.normals[3 * v + 2]
      if (m == null) {
        positions[3 * i] = px
        positions[3 * i + 1] = py
        positions[3 * i + 2] = pz
        normals[3 * i] = nx
        normals[3 * i + 1] = ny
        normals[3 * i + 2] = nz
      } else {
        for (k in 0..2) {
          positions[3 * i + k] = m[k] * px + m[4 + k] * py + m[8 + k] * pz + m[12 + k]
          normals[3 * i + k] = m[k] * nx + m[4 + k] * ny + m[8 + k] * nz
        }
        val l =
          sqrt(
            normals[3 * i] * normals[3 * i] +
              normals[3 * i + 1] * normals[3 * i + 1] +
              normals[3 * i + 2] * normals[3 * i + 2],
          )
        for (k in 0..2) normals[3 * i + k] /= l
      }
      if (uvs != null) {
        uvs[2 * i] = b.uvs[2 * v]
        uvs[2 * i + 1] = b.uvs[2 * v + 1]
      }
    }
    val look = Materials.of(raw.kind, finish)
    return MeshPart(
      raw.kind.role,
      look.surface,
      look.color.toArray(),
      positions,
      normals,
      uvs,
      indices,
      raw.kind,
      raw.display,
      look.metallic,
      look.roughness,
    )
  }

  private fun join(list: List<MeshPart>): MeshPart {
    val first = list.first()
    val positions = FloatArray(list.sumOf { it.positions.size })
    val normals = FloatArray(positions.size)
    val uvs = FloatArray(list.sumOf { it.uvs?.size ?: 0 })
    val indices = IntArray(list.sumOf { it.indices.size })
    var v = 0
    var i = 0
    for (p in list) {
      p.positions.copyInto(positions, 3 * v)
      p.normals.copyInto(normals, 3 * v)
      p.uvs?.copyInto(uvs, 2 * v)
      for (x in p.indices) indices[i++] = x + v
      v += p.vertexCount
    }
    return MeshPart(
      first.role,
      first.surface,
      first.color,
      positions,
      normals,
      uvs,
      indices,
      first.kind,
      first.display,
      first.metallic,
      first.roughness,
    )
  }
}

/** What each kind of part is shaded as: simee's desktop palette, or the body's finish. */
internal object Materials {
  class Look(val surface: Surface, val color: Rgb, val metallic: Float, val roughness: Float)

  private fun of(surface: Surface, color: Rgb) =
    Look(surface, color, surface.metallic, surface.roughness)

  private val BLACK_GLASS = Look(Surface.GLASS, Rgb(0.003f, 0.003f, 0.004f), 0f, 0.03f)

  fun of(kind: PartKind, finish: Finish): Look =
    when (kind) {
      PartKind.SHELL,
      PartKind.BUTTON,
      PartKind.CROWN,
      PartKind.BUMP -> of(finish.frame, finish.frameColor)
      PartKind.BACK -> of(finish.back, finish.backColor)
      PartKind.POLISH -> of(Surface.POLISHED, finish.frameColor)
      PartKind.SATIN -> of(Surface.ALUMINUM, finish.frameColor)
      PartKind.LENS_RING -> Look(Surface.POLISHED, Rgb(0.055f, 0.055f, 0.06f), 1f, 0.16f)
      PartKind.GLASS,
      PartKind.LENS,
      PartKind.SCREEN -> BLACK_GLASS
      PartKind.CUTOUT -> Look(Surface.MATTE_GLASS, Rgb(0.001f, 0.001f, 0.0015f), 0f, 0.35f)
      PartKind.RECESS -> Look(Surface.PLASTIC, Rgb(0.004f, 0.004f, 0.005f), 0f, 0.9f)
      PartKind.CAMERA -> Look(Surface.GLASS, Rgb(0.002f, 0.003f, 0.008f), 0f, 0.03f)
      PartKind.FLASH -> Look(Surface.PLASTIC, Rgb(0.80f, 0.74f, 0.56f), 0f, 0.45f)
      PartKind.STRAP -> Look(Surface.PLASTIC, Rgb(0.035f, 0.037f, 0.043f), 0f, 0.7f)
      PartKind.TRIM -> Look(Surface.PLASTIC, Rgb(0.022f, 0.023f, 0.026f), 0f, 0.8f)
      PartKind.STAND -> Look(Surface.ALUMINUM, Rgb(0.20f, 0.20f, 0.21f), 1f, 0.38f)
    }
}
