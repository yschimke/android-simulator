// Ports the relevant checks of simee's crates/sim-core/src/body/tests.rs and watch.rs (MIT,
// Copyright (c) 2024 Jason Pearson); see simulator/device-body/NOTICE.
package ee.schimke.composeai.simulator.body

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BodiesTest {

  private fun close(a: Float, b: Float, tolerance: Float) = abs(a - b) <= tolerance

  /** The generic bodies the checks run over besides the table: odd sizes, landscape, tiny, huge. */
  private fun generics(): List<Body> =
    listOf(
      Bodies.forScreen(1, 1, 420, FormFactor.PHONE),
      Bodies.forScreen(333, 777, 420, FormFactor.PHONE),
      Bodies.forScreen(2400, 1000, 420, FormFactor.PHONE),
      Bodies.forScreen(5000, 3, 420, FormFactor.PHONE),
      Bodies.forScreen(3, 5000, 0, FormFactor.TABLET),
      Bodies.forScreen(1700, 1100, 320, FormFactor.TABLET),
      Bodies.forScreen(1000, 1000, 420, FormFactor.FOLDABLE),
      Bodies.forScreen(1080, 2640, 420, FormFactor.FOLDABLE),
      Bodies.forScreen(20, 20, 420, FormFactor.FOLDABLE),
      Bodies.forScreen(300, 300, 320, FormFactor.WATCH, round = true),
      Bodies.forScreen(300, 360, 320, FormFactor.WATCH),
      Bodies.forScreen(10, 10, 320, FormFactor.WATCH, round = true),
      Bodies.forScreen(1366, 768, 160, FormFactor.TV),
      Bodies.forScreen(30, 4000, 160, FormFactor.TV),
      Bodies.forScreen(1920, 720, 160, FormFactor.CAR),
      Bodies.forScreen(500, 500, 420, FormFactor.PHONE, round = true),
    )

  private fun bodies(): List<Body> = Bodies.all() + generics()

  private fun bounds(p: MeshPart): Pair<FloatArray, FloatArray> {
    val lo = FloatArray(3) { Float.MAX_VALUE }
    val hi = FloatArray(3) { -Float.MAX_VALUE }
    for (i in p.indices) {
      for (k in 0..2) {
        lo[k] = minOf(lo[k], p.positions[3 * i + k])
        hi[k] = maxOf(hi[k], p.positions[3 * i + k])
      }
    }
    return lo to hi
  }

  /**
   * The volume the parts enclose if, with positions welded, every directed edge is run as often one
   * way as the other (closed and consistently wound); null with the first edge that isn't.
   */
  private fun closedVolume(parts: List<MeshPart>): Pair<Double, String?> {
    val ids = HashMap<Triple<Long, Long, Long>, Int>()
    val edges = HashMap<Pair<Int, Int>, Int>()
    var volume = 0.0
    val o =
      parts.first().let { p -> DoubleArray(3) { p.positions[3 * p.indices[0] + it].toDouble() } }
    for (p in parts) {
      for (t in 0 until p.indices.size / 3) {
        val v = IntArray(3) { p.indices[3 * t + it] }
        val id =
          IntArray(3) {
            val q = v[it]
            val key =
              Triple(
                Math.round(p.positions[3 * q] * 1000.0),
                Math.round(p.positions[3 * q + 1] * 1000.0),
                Math.round(p.positions[3 * q + 2] * 1000.0),
              )
            ids.getOrPut(key) { ids.size }
          }
        if (id[0] == id[1] || id[1] == id[2] || id[0] == id[2]) continue
        for ((a, b) in listOf(id[0] to id[1], id[1] to id[2], id[2] to id[0])) {
          edges[a to b] = (edges[a to b] ?: 0) + 1
        }
        val q = Array(3) { j -> DoubleArray(3) { k -> p.positions[3 * v[j] + k] - o[k] } }
        volume +=
          (q[0][0] * (q[1][1] * q[2][2] - q[1][2] * q[2][1]) +
            q[0][1] * (q[1][2] * q[2][0] - q[1][0] * q[2][2]) +
            q[0][2] * (q[1][0] * q[2][1] - q[1][1] * q[2][0])) / 6.0
      }
    }
    for ((e, n) in edges) {
      val back = edges[e.second to e.first] ?: 0
      if (n != back) return volume to "edge $e used $n times, back $back"
    }
    return volume to null
  }

  private fun checkMesh(b: Body, m: Mesh, flat: Boolean) {
    val id = b.id
    assertTrue(m.parts.isNotEmpty(), id)
    for (p in m.parts) {
      val n = p.vertexCount
      assertEquals(p.positions.size, p.normals.size, id)
      assertEquals(0, p.indices.size % 3, "$id ${p.kind}")
      assertTrue(p.indices.all { it in 0 until n }, "$id ${p.kind}: indices in range")
      assertEquals(3, p.color.size)
      for (i in 0 until n) {
        val l =
          sqrt(p.normals[3 * i].pow(2) + p.normals[3 * i + 1].pow(2) + p.normals[3 * i + 2].pow(2))
        assertTrue(abs(l - 1f) < 1e-4f, "$id ${p.kind}: unit normals ($l)")
      }
      assertEquals(p.role == Role.SCREEN, p.uvs != null, "$id ${p.kind}: uvs on screens only")
      p.uvs?.let { uv -> assertTrue(uv.all { it in 0f..1f }, "$id: uvs in 0..1") }
      assertEquals(p.kind.role, p.role)
      // Each triangle winds the way its normals face.
      for (t in 0 until p.indices.size / 3) {
        val (a, b2, c) = IntArray(3) { p.indices[3 * t + it] }
        val pa = FloatArray(3) { p.positions[3 * a + it] }
        val ab = FloatArray(3) { p.positions[3 * b2 + it] - pa[it] }
        val ac = FloatArray(3) { p.positions[3 * c + it] - pa[it] }
        val g = MeshBuilder.cross(ab, ac)
        if (g[0] * g[0] + g[1] * g[1] + g[2] * g[2] < 1e-12f) continue
        val avg =
          FloatArray(3) { p.normals[3 * a + it] + p.normals[3 * b2 + it] + p.normals[3 * c + it] }
        assertTrue(
          g[0] * avg[0] + g[1] * avg[1] + g[2] * avg[2] > 0f,
          "$id ${p.kind}: a triangle faces in",
        )
      }
    }
    // The skin and the screens set into it close up, and face out.
    val skin = m.parts.filter { it.role != Role.DETAIL }
    val (v, err) = closedVolume(skin)
    assertNull(err, "$id skin")
    val slab = b.panels().sumOf { (it.width * it.height * b.depth).toDouble() }
    assertTrue(v > 0.6 * slab && v <= slab * 1.001, "$id: skin volume $v of $slab")
    // Every solid detail is closed and faces out.
    for (p in m.parts.filter { it.role == Role.DETAIL && it.kind != PartKind.CUTOUT }) {
      val (dv, derr) = closedVolume(listOf(p))
      assertNull(derr, "$id ${p.kind}")
      assertTrue(dv > 0, "$id ${p.kind} faces out")
    }
    // Exactly one screen part per display, each uv spanning 0..1, v 0 at the top.
    for (s in b.screens) {
      val parts = m.parts.filter { it.role == Role.SCREEN && it.display == s.display }
      assertEquals(1, parts.size, "$id ${s.display}")
      val p = parts[0]
      val uv = p.uvs!!
      for (k in 0..1) {
        val vals = (0 until p.vertexCount).map { uv[2 * it + k] }
        assertTrue(
          vals.min() < 1e-4f && vals.max() > 1f - 1e-4f,
          "$id ${s.display}: uv $k spans ${vals.min()}..${vals.max()}",
        )
      }
      if (flat) {
        val top = (0 until p.vertexCount).maxBy { p.positions[3 * it + 1] }
        assertTrue(uv[2 * top + 1] < 1e-4f, "$id: v is 0 at the top")
        val left = (0 until p.vertexCount).minBy { p.positions[3 * it] }
        val u = uv[2 * left]
        assertTrue(
          if (s.face == Face.FRONT) u < 1e-4f else u > 1f - 1e-4f,
          "$id: u at the left edge is $u",
        )
        val (lo, hi) = bounds(p)
        val r = s.rect()
        assertTrue(
          close(lo[0], r[0], 1e-3f) && close(hi[0], r[1], 1e-3f),
          "$id ${s.display}: face is the rect",
        )
        assertTrue(
          close(lo[1], r[2], 1e-3f) && close(hi[1], r[3], 1e-3f),
          "$id ${s.display}: face is the rect",
        )
        val z = if (s.face == Face.FRONT) b.depth / 2f else -b.depth / 2f
        assertTrue(
          close(lo[2], z, 1e-4f) && close(hi[2], z, 1e-4f),
          "$id ${s.display}: on its face",
        )
      }
    }
    assertEquals(b.screens.size, m.parts.count { it.role == Role.SCREEN }, id)
  }

  @Test
  fun meshesAreWellFormed() {
    for (b in bodies()) {
      val m = Bodies.mesh(b)
      checkMesh(b, m, flat = true)
      // The front screen lies at screen.z, the rect the API reports.
      val front = m.screen(if (b.fold != null) Display.INNER else Display.MAIN)
      assertNotNull(front, b.id)
      val (lo, hi) = bounds(front)
      assertTrue(close(lo[2], b.screen.z, 1e-4f) && close(hi[2], b.screen.z, 1e-4f), b.id)
      assertTrue(
        close(hi[0] - lo[0], b.screen.width, 1e-3f) && close(hi[1] - lo[1], b.screen.height, 1e-3f),
        b.id,
      )
      // The bounds hold every part.
      for (k in 0..2) assertTrue(m.min[k] <= lo[k] && m.max[k] >= hi[k], b.id)
    }
  }

  @Test
  fun foldedMeshesAreWellFormed() {
    for (b in bodies().filter { it.fold != null }) {
      val h = b.fold!!.hinge
      for (angle in listOf(h.min, 90f, h.max, 270f)) checkMesh(
        b,
        Bodies.mesh(b, angle),
        flat = false,
      )
    }
  }

  @Test
  fun forScreenFindsThePixel9() {
    val b = Bodies.forScreen(1080, 2424, 420, FormFactor.PHONE)
    assertEquals("pixel_9", b.id)
    assertEquals("Pixel 9", b.name)
    assertEquals(1080 to 2424, b.screenPx)
    assertEquals(0, Bodies.quarterTurns(b, 1080, 2424))
    // Either orientation, and a pixel or two off.
    val turned = Bodies.forScreen(2424, 1080, 420, FormFactor.PHONE)
    assertEquals("pixel_9", turned.id)
    assertEquals(1, Bodies.quarterTurns(turned, 2424, 1080))
    assertEquals("pixel_9", Bodies.forScreen(1081, 2423, 420, FormFactor.PHONE).id)
    assertTrue(!Bodies.forScreen(1090, 2424, 420, FormFactor.PHONE).published)
    assertEquals("pixel_tablet", Bodies.forScreen(2560, 1600, 320, FormFactor.TABLET).id)
    assertEquals("pixel_fold", Bodies.forScreen(2208, 1840, 420, FormFactor.FOLDABLE).id)
    assertEquals(
      "wearos_large_round",
      Bodies.forScreen(454, 454, 320, FormFactor.WATCH, round = true).id,
    )
    // No table row is a rectangular watch: one is built round its screen.
    assertTrue(!Bodies.forScreen(402, 476, 320, FormFactor.WATCH).published)
    assertEquals("tv_1080p", Bodies.forScreen(1920, 1080, 320, FormFactor.TV).id)
    assertEquals(Bodies.named("Pixel 9"), Bodies.named("pixel_9"))
    assertNull(Bodies.named("no such phone"))
    // The same screen gives the same generic body.
    val g = Bodies.forScreen(777, 1333, 400, FormFactor.PHONE)
    assertTrue(g === Bodies.forScreen(777, 1333, 400, FormFactor.PHONE))
  }

  @Test
  fun genericBodiesAreBuiltRoundTheScreenInItsOrientation() {
    val portrait = Bodies.forScreen(1000, 2000, 400, FormFactor.PHONE)
    assertTrue(!portrait.published && portrait.height > portrait.width)
    assertTrue(close(portrait.screen.width, 1000 * MM_PER_INCH / 400f, 1e-3f))
    assertEquals(1000 to 2000, portrait.screenPx)
    for (ff in
      listOf(
        FormFactor.PHONE,
        FormFactor.TABLET,
        FormFactor.FOLDABLE,
        FormFactor.TV,
        FormFactor.CAR,
        FormFactor.WATCH,
      )) {
      val b = Bodies.forScreen(2000, 900, 320, ff)
      assertTrue(b.width > b.height, "$ff: a landscape screen gets a landscape body")
      assertTrue(b.screen.width > b.screen.height, "$ff")
      assertEquals(0, Bodies.quarterTurns(b, 2000, 900))
      assertTrue(
        b.screen.width < b.width && b.screen.height < b.height,
        "$ff: the screen is inside the body",
      )
    }
    // Bezels: thin and even on a phone.
    val r = portrait.screens[0].rect()
    assertTrue(
      close(r[0] + portrait.width / 2f, 3f, 1e-3f) && close(portrait.height / 2f - r[3], 3f, 1e-3f),
    )
    // A tiny screen is drawn big enough to see; a round watch is a disk.
    val tiny = Bodies.forScreen(1, 1, 420, FormFactor.PHONE)
    assertTrue(close(tiny.screen.width, Bodies.MIN_SCREEN_MM, 1e-3f))
    val round = Bodies.forScreen(300, 300, 320, FormFactor.WATCH, round = true)
    assertTrue(round.screen.round && close(round.width, round.height, 1e-4f))
  }

  @Test
  fun aRoundScreenIsADiskWithItsSquaresUvs() {
    val b = Bodies.named("wearos_large_round")!!
    assertTrue(b.screen.round)
    val p = Bodies.mesh(b).screen()!!
    val r = b.screen.width / 2f
    for (i in 0 until p.vertexCount) {
      val x = p.positions[3 * i]
      val y = p.positions[3 * i + 1]
      assertTrue(hypot(x, y) <= r + 1e-3f)
      assertTrue(
        close(p.uvs!![2 * i], x / (2 * r) + 0.5f, 1e-4f) &&
          close(p.uvs[2 * i + 1], 0.5f - y / (2 * r), 1e-4f),
      )
    }
  }

  @Test
  fun pixelPhonesAndTheTabletAreRowsWithGooglesDimensions() {
    data class Row(
      val id: String,
      val size: List<Float>,
      val px: Pair<Int, Int>,
      val inches: Float,
      val lenses: Int,
    )
    val rows =
      listOf(
        Row("pixel_9", listOf(72f, 152.8f, 8.5f), 1080 to 2424, 6.3f, 2),
        Row("pixel_9_pro", listOf(72f, 152.8f, 8.5f), 1280 to 2856, 6.3f, 3),
        Row("pixel_9_pro_xl", listOf(76.6f, 162.8f, 8.5f), 1344 to 2992, 6.8f, 3),
        Row("pixel_8", listOf(70.8f, 150.5f, 8.9f), 1080 to 2400, 6.2f, 2),
        Row("pixel_8_pro", listOf(76.5f, 162.6f, 8.8f), 1344 to 2992, 6.7f, 3),
      )
    for (row in rows) {
      val b = Bodies.named(row.id)!!
      assertEquals(row.size, listOf(b.width, b.height, b.depth), row.id)
      assertEquals(row.px, b.screenPx)
      assertTrue(b.published)
      val s = b.screen(Display.MAIN)!!
      assertTrue(
        close(s.diagonalInches(), row.inches, 0.06f),
        "${row.id}: ${s.diagonalInches()} in",
      )
      assertEquals(CutoutKind.PUNCH_HOLE, s.cutout?.kind)
      val bar = b.bump!!
      assertTrue(
        bar.width > 0.6f * b.width && bar.width <= b.width && bar.centerY > 0.25f * b.height,
        row.id,
      )
      assertTrue(bar.proud >= 2f)
      assertEquals(row.lenses, b.extras.count { it.kind == PartKind.CAMERA }, row.id)
      assertEquals(1, b.extras.count { it.kind == PartKind.LENS })
      assertEquals(1, b.extras.count { it.kind == PartKind.FLASH })
      val top = -b.depth / 2f - bar.proud
      for (x in b.extras) {
        assertTrue(
          abs(x.centerX - bar.centerX) + x.width / 2f <= bar.width / 2f,
          "${row.id}: ${x.kind} is on the bar",
        )
        assertTrue(
          abs(x.centerY - bar.centerY) + x.height / 2f <= bar.height / 2f,
          "${row.id}: ${x.kind} is on the bar",
        )
        assertTrue(
          x.centerZ - x.depth / 2f <= top + 1e-3f,
          "${row.id}: ${x.kind} reaches the bar's face",
        )
      }
      assertEquals(
        listOf("power" to Side.RIGHT, "volume" to Side.RIGHT),
        b.buttons.map { it.name to it.side },
      )
    }
    val tablet = Bodies.named("pixel_tablet")!!
    assertEquals(listOf(258f, 169f, 8.1f), listOf(tablet.width, tablet.height, tablet.depth))
    assertTrue(close(tablet.screens[0].diagonalInches(), 10.95f, 0.06f))
  }

  @Test
  fun modernPhonesHaveThinEvenBezels() {
    for (id in
      listOf(
        "iPhone-17-Pro",
        "iPhone-17-Pro-Max",
        "iPhone-17",
        "iPhone-Air",
        "iPhone-16-Pro",
        "pixel_9",
        "pixel_9_pro",
        "pixel_9_pro_xl",
      )) {
      val b = Bodies.named(id)!!
      val (l, r, bottom, top) = b.screens[0].rect()
      val margins =
        listOf(l + b.width / 2f, b.width / 2f - r, bottom + b.height / 2f, b.height / 2f - top)
      assertTrue(margins.max() - margins.min() < 0.45f, "$id: bezels $margins are even")
      val border = margins.min() - b.bevel
      assertTrue(border in 1f..2.2f, "$id: $border mm of black border")
      assertTrue(margins.max() < 3.7f, id)
    }
  }

  @Test
  fun aContinuousCornerReadsAsTheCircularOneItStandsFor() {
    val c = Corner.continuous(10f)
    assertEquals(3f, c.exponent)
    assertTrue(close(c.radius, 10f * Corner.CONTINUOUS_REACH, 1e-5f) && c.radius > 14f)
    val superellipse = c.radius * (1f - 0.5f.pow(1f / 3f))
    val circle = 10f * (1f - sqrt(0.5f))
    assertTrue(abs(superellipse - circle) < 1e-3f)
    assertEquals(Corner(4f, 2f), Corner.round(4f))
    for (id in
      listOf(
        "iPhone-17-Pro",
        "pixel_9",
        "iPad-Pro-11-inch-M4",
        "pixel_tablet",
        "Apple-Watch-Series-10-46mm",
      )) {
      assertEquals(3f, Bodies.named(id)!!.corner.exponent, id)
    }
    assertEquals(2f, Bodies.named("wearos_large_round")!!.corner.exponent)
  }

  @Test
  fun aPanelsSkinIsCoverGlassABandAndABack() {
    val phone = Bodies.named("pixel_9")!!
    val m = Bodies.mesh(phone)
    assertEquals(
      listOf(PartKind.GLASS, PartKind.SHELL, PartKind.BACK, PartKind.SCREEN),
      m.parts.take(4).map { it.kind },
    )
    fun frontReach(b: Body): Float {
      val glass = Bodies.mesh(b).parts.first { it.role == Role.GLASS }
      return b.depth / 2f - bounds(glass).first[2]
    }
    assertTrue(abs(frontReach(phone)) < 1e-4f, "flat glass")
    val watch = Bodies.named("Apple-Watch-Series-10-46mm")!!
    assertTrue(watch.finish.glassWraps && close(frontReach(watch), watch.bevel, 1e-3f))
    // A back with a cover screen set into it is cover glass too.
    val fold = Bodies.mesh(Bodies.named("pixel_fold")!!)
    assertEquals(
      listOf(
        PartKind.GLASS,
        PartKind.SHELL,
        PartKind.GLASS,
        PartKind.SCREEN,
        PartKind.SCREEN,
        PartKind.GLASS,
        PartKind.SHELL,
        PartKind.BACK,
      ),
      fold.parts.take(8).map { it.kind },
    )
    assertEquals(Surface.TITANIUM, Bodies.named("iPhone-16-Pro")!!.finish.frame)
    assertEquals(Surface.MATTE_GLASS, Bodies.named("pixel_9_pro")!!.finish.back)
    assertEquals(Colors.PIXEL_9[0].finish, phone.finish)
    for (b in Bodies.all()) {
      val f = b.finish
      assertTrue((f.frameColor.toArray() + f.backColor.toArray()).all { it in 0f..1f }, b.id)
    }
  }

  @Test
  fun keysAreMachinedIntoTheBandWhereItsOutlineIs() {
    for (b in bodies()) {
      val m = Bodies.mesh(b)
      val keys =
        m.parts.withIndex().filter {
          it.value.kind == PartKind.BUTTON || it.value.kind == PartKind.CROWN
        }
      assertEquals(b.buttons.size + (if (b.crown != null) 1 else 0), keys.size, b.id)
      for ((i, key) in keys) {
        val recess = m.parts[i - 1]
        assertEquals(PartKind.RECESS, recess.kind, "${b.id}: a recess under each key")
        val (klo, khi) = bounds(key)
        val (rlo, rhi) = bounds(recess)
        assertEquals(
          2,
          (0..2).count { rlo[it] < klo[it] - 0.1f && rhi[it] > khi[it] + 0.1f },
          "${b.id}: the recess shows round its key",
        )
      }
    }
    val phone = Bodies.named("iPhone-17-Pro")!!
    val side =
      Bodies.mesh(phone).parts.filter { it.kind == PartKind.BUTTON }.maxOf { bounds(it).second[0] }
    assertTrue(abs(side - (phone.width / 2f + 0.35f)) < 1e-3f, "$side")
    // On a round case the key starts at the circle, not at its bounding box.
    val round = Bodies.named("wearos_large_round")!!
    val key = round.buttons[0]
    val r = round.width / 2f
    fun at(y: Float) = sqrt(r * r - y * y)
    val part = Bodies.mesh(round).parts.first { it.kind == PartKind.BUTTON }
    val (lo, hi) = bounds(part)
    assertTrue(abs(hi[0] - (at(key.at) + key.depth)) < 0.02f, "outer face at ${hi[0]}")
    assertTrue(hi[0] < r)
    assertTrue(lo[0] < at(abs(key.at) + key.length / 2f))
  }

  private fun apply(m: FloatArray, p: FloatArray) =
    FloatArray(3) { m[it] * p[0] + m[4 + it] * p[1] + m[8 + it] * p[2] + m[12 + it] }

  /** Two panels either side of the hinge, a hinge that closes and opens through its range. */
  private fun checkFold(b: Body, vertical: Boolean, min: Float, max: Float) {
    val id = b.id
    val f = b.fold!!
    assertTrue(
      f.hinge.vertical == vertical && f.hinge.min == min && f.hinge.max == max,
      "$id: ${f.hinge}",
    )
    val (p0, p1) = f.panels
    val t = b.depth
    fun along(p: Panel) = if (vertical) p.centerX else p.centerY
    assertTrue(along(p0) < f.hinge.at && along(p1) > f.hinge.at, id)
    assertEquals(if (vertical) Side.RIGHT else Side.TOP, f.hingeSide(0))
    fun onAxis(z: Float) =
      if (vertical) floatArrayOf(p1.centerX, 0f, z) else floatArrayOf(0f, p1.centerY, z)
    val a = if (vertical) 0 else 1
    if (max >= HingeAxis.FLAT) {
      val flat = f.hinge.transform(HingeAxis.FLAT)
      val ident = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
      assertTrue(flat.indices.all { abs(flat[it] - ident[it]) < 1e-6f }, "$id: flat")
    }
    val closed = f.hinge.transform(min)
    val q = apply(closed, onAxis(t / 2f))
    assertTrue(
      abs(q[a] - (2 * f.hinge.at - along(p1))) < 1e-3f && abs(q[2] - t / 2f) < 1e-3f,
      "$id: closed",
    )
    assertTrue(
      abs(apply(closed, onAxis(-t / 2f))[2] - 1.5f * t) < 1e-3f,
      "$id: panel 1's back is on top",
    )
    if (max > 180f) {
      val back = apply(f.hinge.transform(max), onAxis(-t / 2f))
      assertTrue(abs(back[2] + t / 2f) < 1e-3f, "$id: folded back, the backs meet")
    }
    val up = apply(f.hinge.transform(90f.coerceIn(min, max)), onAxis(t / 2f))
    assertTrue(up[2] > t && abs(up[a] - f.hinge.at) < 1e-3f, "$id: half open")
  }

  @Test
  fun foldablesHaveTwoPanelsAndAHinge() {
    checkFold(Bodies.named("pixel_fold")!!, true, 0f, 180f)
    checkFold(Bodies.named("surface_duo")!!, true, 0f, 360f)
    checkFold(Bodies.named("iPhone-Duo")!!, true, 0f, 180f)
    val pf = Bodies.named("pixel_fold")!!
    val outer = pf.screen(Display.OUTER)!!
    assertEquals(Face.BACK, outer.face)
    assertEquals(0, pf.panelAt(outer.centerX, outer.centerY))
    // Two real screens keep the hinge's width between them: 84 px at 401 ppi.
    val duo = Bodies.named("surface_duo")!!
    assertTrue(close(duo.fold!!.screenGap, 84f * MM_PER_INCH / 401f, 1e-4f))
    val gapPart = Bodies.mesh(duo).screen(Display.INNER)!!
    val xs = (0 until gapPart.vertexCount).map { gapPart.positions[3 * it] }
    assertTrue(
      xs.none { abs(it) < duo.fold!!.screenGap / 2f - 1e-3f },
      "no screen in the hinge's gap",
    )
  }

  @Test
  fun aFlexibleInnerScreenBendsAtTheHinge() {
    val b = Bodies.named("pixel_fold")!!
    // Closed, the screen's halves face each other: panel 1's half lies face down on panel 0's.
    val m = Bodies.mesh(b, 0f)
    val s = m.screen(Display.INNER)!!
    val zs = (0 until s.vertexCount).map { s.positions[3 * it + 2] }
    assertTrue(zs.all { close(it, b.depth / 2f, 1e-3f) }, "both halves at the front face")
    val down = (0 until s.vertexCount).count { s.normals[3 * it + 2] < -0.99f }
    val up = (0 until s.vertexCount).count { s.normals[3 * it + 2] > 0.99f }
    assertTrue(down > 0 && up > 0)
    // Closed, the body is panel 0's footprint and at least two thicknesses deep.
    assertTrue(m.max[2] - m.min[2] > 2 * b.depth - 1e-3f)
    assertTrue(m.max[0] <= 1f, "panel 1 folded over onto panel 0's side: ${m.max[0]}")
    // An out-of-range angle is clamped.
    assertEquals(Bodies.mesh(b, 180f).max.toList(), Bodies.mesh(b, 400f).max.toList())
  }

  @Test
  fun theIphoneDuoInnerScreenLiesOnItsSide() {
    val b = Bodies.named("iPhone-Duo")!!
    val s = b.screen(Display.INNER)!!
    assertEquals(2853 to 2007, s.px)
    assertTrue(close(s.width / s.height, 2853f / 2007f, 1e-4f))
    assertEquals(1398 to 2034, b.screen(Display.OUTER)!!.px)
  }

  @Test
  fun watchesHaveABandLugsAndACrown() {
    val watches = bodies().filter { it.formFactor == FormFactor.WATCH }
    assertTrue(watches.size >= 15)
    for (b in watches) {
      val band = b.extras.filter { it.kind == PartKind.STRAP }
      assertEquals(2 * (1 + Watches.BAND_SEGMENTS), band.size, b.id)
      assertTrue(
        b.extras.take(band.size).all { it.kind == PartKind.STRAP },
        "${b.id}: the band comes first",
      )
      assertNotNull(b.crown, b.id)
      for ((sign, end) in
        listOf(
          1f to band.subList(0, band.size / 2),
          -1f to band.subList(band.size / 2, band.size),
        )) {
        assertEquals(0f, end[0].tilt)
        var last = 0f
        for (x in end.drop(1)) {
          val lean = sign * x.tilt
          assertTrue(lean > last && lean < Math.PI / 2)
          last = lean
        }
        assertTrue(
          sign * end.last().centerY > b.height / 2f + 15f,
          "${b.id}: the band goes well past the case",
        )
      }
      // The lug reaches into the case's outline at its edges.
      val lug = b.extras[0]
      val inner = lug.centerY - lug.height / 2f
      val outline = b.height / 2f - Watches.edgeInset(b.width, b.corner, lug.width / 2f)
      assertTrue(inner < outline - 1f, "${b.id}: lug starts at $inner, the outline is at $outline")
      val crystal = b.extras.first { it.kind == PartKind.LENS }
      assertTrue(crystal.centerZ < 0f && crystal.centerX == 0f && crystal.centerY == 0f)
    }
    fun width(id: String) = Bodies.named(id)!!.extras[1].width
    assertEquals(19f, width("Apple-Watch-Series-10-42mm"))
    assertEquals(19f, width("Apple-Watch-SE-40mm-2nd-generation"))
    assertEquals(21f, width("Apple-Watch-Series-10-46mm"))
    assertEquals(21f, width("Apple-Watch-Ultra-3-49mm"))
    val ultra = Bodies.named("Apple-Watch-Ultra-2-49mm")!!
    assertTrue(!ultra.finish.glassWraps && ultra.finish.frame == Surface.TITANIUM)
    assertTrue(ultra.buttons.any { it.name == "action" })
    // A round Wear OS watch has its side button below the crown.
    for (id in listOf("wearos_small_round", "wearos_large_round", "wearos_xl_round")) {
      val w = Bodies.named(id)!!
      val crown = w.crown!!
      val key = w.buttons.first { it.name == "button" }
      assertTrue(key.at + key.length / 2f < crown.at - crown.diameter / 2f, id)
      assertTrue(
        w.screen.round &&
          close(w.width, w.height, 1e-3f) &&
          close(w.corner.radius, w.width / 2f, 1e-3f),
      )
    }
  }

  @Test
  fun iphonesCarryTheirIslands() {
    val pro = Bodies.named("iPhone-17-Pro")!!
    val island = pro.screens[0].cutout!!
    assertEquals(CutoutKind.ISLAND, island.kind)
    // 125 x 36.667 points at 3 px a point and 460 ppi.
    assertTrue(close(island.width, 125f * 3f * MM_PER_INCH / 460f, 1e-3f))
    assertTrue(Bodies.named("iPhone-18-Pro")!!.screens[0].cutout!!.width < island.width)
    assertEquals(CutoutKind.NOTCH, Bodies.named("iPhone-16e")!!.screens[0].cutout!!.kind)
    assertNull(Bodies.named("iPhone-SE-3rd-generation")!!.screens[0].cutout)
    // The cutout floats just off the screen.
    val cut = Bodies.mesh(pro).parts.first { it.kind == PartKind.CUTOUT }
    assertTrue(close(bounds(cut).first[2], pro.screen.z + MeshBuilder.CUTOUT_LIFT, 1e-4f))
  }

  @Test
  fun aFrontClickAtTheViewCentreLandsAtTheScreenCentre() {
    for (b in
      listOf(Bodies.named("pixel_9")!!, Bodies.forScreen(2000, 900, 320, FormFactor.TABLET))) {
      val scene = DeviceScene(b, Orbit.FRONT)
      val (u, v) = scene.pick(400.0, 300.0, 800, 600)!!
      assertTrue(abs(u - 0.5) < 0.01 && abs(v - 0.5) < 0.01, "${b.id}: $u, $v")
      // A click at the view's corner misses a portrait phone's screen.
      assertNull(DeviceScene(b, Orbit.FRONT).pick(0.0, 0.0, 800, 600))
    }
  }

  @Test
  fun aFoldableShowsTheFrameOnlyFlatOrShut() {
    val fold = Bodies.named("Pixel 9 Pro Fold")!!
    val hinge = fold.fold!!.hinge
    assertEquals(Display.INNER, DeviceScene(fold).lit?.display)
    assertEquals(Display.OUTER, DeviceScene(fold, hingeDegrees = hinge.min).lit?.display)
    assertNull(DeviceScene(fold, hingeDegrees = 110f).lit)
    assertNull(DeviceScene(fold, hingeDegrees = 110f).pick(400.0, 300.0, 800, 600))
    // The dual-screen device has no cover screen: shut, nothing shows.
    val duo = Bodies.named("Dual-screen (Surface Duo-style)")!!
    assertNull(DeviceScene(duo, hingeDegrees = duo.fold!!.hinge.min).lit)
  }

  @Test
  fun aShutFoldableIsPickedOnItsCoverScreenFromBehind() {
    val fold = Bodies.named("Pixel 9 Pro Fold")!!
    val shut = fold.fold!!.hinge.min
    val behind = Orbit.FRONT.turned(180f, 0f)
    // Framed on the shut body: its cover screen fills the middle of the view.
    val (u, v) = DeviceScene(fold, behind, shut).pick(400.0, 300.0, 800, 600)!!
    assertTrue(abs(u - 0.5) < 0.02 && abs(v - 0.5) < 0.02, "$u, $v")
    // Left of centre as seen is left of the frame: the cover screen reads upright from behind.
    assertTrue(DeviceScene(fold, behind, shut).pick(370.0, 300.0, 800, 600)!!.first < 0.5)
    // From the front a shut foldable's cover screen faces away.
    assertNull(DeviceScene(fold, Orbit.FRONT, shut).pick(400.0, 300.0, 800, 600))
    // A landscape frame on the cover screen turns the other way, so it reads upright from behind.
    val turns = Bodies.quarterTurns(fold, 2424, 1080, Display.OUTER)
    assertEquals(1, turns)
    val turned = DeviceScene(fold, behind, shut, turns)
    assertEquals(-1, turned.turnSign)
    val (tu, tv) = turned.pick(400.0, 300.0, 800, 600)!!
    assertTrue(abs(tu - 0.5) < 0.02 && abs(tv - 0.5) < 0.02, "$tu, $tv")
    // Seen upright, right of centre is right of the frame, and above centre is its top.
    assertTrue(turned.pick(450.0, 300.0, 800, 600)!!.first > 0.5)
    assertTrue(turned.pick(400.0, 280.0, 800, 600)!!.second < 0.5)
  }

  @Test
  fun theSimulatorsFoldableIsBuiltRoundItsTwoScreens() {
    // The `foldable` presets at hdpi: 673x841 dp open, 411x891 dp shut.
    val fold = Bodies.foldable(1010 to 1262, 617 to 1337, 240)
    assertEquals(1010 to 1262, fold.screen(Display.INNER)!!.px)
    assertEquals(617 to 1337, fold.screen(Display.OUTER)!!.px)
    assertNotNull(fold.fold)
    assertTrue(fold === Bodies.foldable(1010 to 1262, 617 to 1337, 240))
    // The panels are wide enough for the cover screen on the back of one.
    assertTrue(fold.width / 2f >= fold.screen(Display.OUTER)!!.width)
  }

  @Test
  fun theDevicesOwnScreenShowsTheFrameHalfOpenAndIsPickedOnEitherHalf() {
    val fold = Bodies.foldable(1010 to 1262, 617 to 1337, 240)
    val half = DeviceScene(fold, Orbit.FRONT, 120f, display = Display.INNER)
    assertEquals(Display.INNER, half.lit?.display)
    // Square on, the left half (panel 0) lies flat towards the camera: a press left of centre
    // lands on the frame's left half, near its middle height.
    val (u, v) = half.pick(330.0, 300.0, 800, 600)!!
    assertTrue(u < 0.5 && abs(v - 0.5) < 0.05, "$u, $v")
    // The right half is turned away by 60 degrees but still faces the camera: a press there lands
    // on the frame's right half.
    val right = half.pick(450.0, 300.0, 800, 600)
    assertTrue(right != null && right.first > 0.5, "$right")
    // Shut, the device shows its cover screen, seen from behind.
    val shut = DeviceScene(fold, Orbit.FRONT.turned(180f, 0f), 0f, display = Display.OUTER)
    assertEquals(Display.OUTER, shut.lit?.display)
    assertNotNull(shut.pick(400.0, 300.0, 800, 600))
  }
}
