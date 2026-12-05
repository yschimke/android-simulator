// Ported from simee's crates/sim-core/src/body/watch.rs (MIT, Copyright (c) 2024 Jason Pearson);
// see simulator/device-body/NOTICE.
package ee.schimke.composeai.simulator.body

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Watch bodies: the Apple Watch rows (published case sizes and display areas), the SDK's Wear OS
 * profiles, and the generic watch built from a screen. Each has a crown, a side button, a back with
 * its sensors, and lugs with a band that drapes away behind the case.
 */
internal object Watches {
  private const val APPLE_WATCH =
    "Apple tech specs (apple.com/watch/compare): case size and display area; corner radii, the crystal's curve, crown, back crystal, button positions, lugs and band estimated (Apple publishes which bands fit each case, not their width in mm)"
  private const val WEAR_SDK =
    "Android SDK devices.xml (wear.xml): pixel size and xhdpi (320 dpi) density, no published dimensions (the SDK's diagonal-length is not a round screen's diameter); case, domed crystal, bezel, crown, button, lugs and band estimated"

  private class Watch(
    val id: String,
    val name: String,
    val size: FloatArray,
    val px: Pair<Int, Int>,
    /** Apple's published display area, mm². */
    val area: Float,
    val corner: Float,
    val screenRadius: Float = corner - 3.4f,
    val bevel: Float = 3.1f,
    val crown: Float = 6.2f,
    /** The Action button on the left (Ultra). */
    val action: Boolean = false,
    val colors: List<Colorway> = Colors.APPLE_WATCH_SERIES_10,
  ) {
    /** The band's width at the lugs, mm. */
    val band: Float = appleBand(size[1])
  }

  /** A Wear OS case with no row: a Pixel Watch's polished silver aluminum under a domed crystal. */
  private val WEAR_CASE = Colors.PIXEL_WATCH_45[0].finish

  /**
   * The width of an Apple Watch band at the lugs, mm: about 20 mm for the small family of cases and
   * 22 mm for the large one (an estimate from retail band guides).
   */
  private fun appleBand(caseHeight: Float): Float = if (caseHeight <= 42f) 20f else 22f

  private fun sz(w: Float, h: Float, t: Float) = floatArrayOf(w, h, t)

  private val WATCHES =
    listOf(
      Watch(
        "Apple-Watch-Series-10-46mm",
        "Apple Watch Series 10 (46mm)",
        sz(39f, 46f, 9.7f),
        416 to 496,
        1220f,
        12.5f,
      ),
      Watch(
        "Apple-Watch-Series-10-42mm",
        "Apple Watch Series 10 (42mm)",
        sz(36f, 42f, 9.7f),
        374 to 446,
        989f,
        11.5f,
      ),
      Watch(
        "Apple-Watch-Series-11-46mm",
        "Apple Watch Series 11 (46mm)",
        sz(39f, 46f, 9.7f),
        416 to 496,
        1220f,
        12.5f,
        colors = Colors.APPLE_WATCH_SERIES_11,
      ),
      Watch(
        "Apple-Watch-Series-11-42mm",
        "Apple Watch Series 11 (42mm)",
        sz(36f, 42f, 9.7f),
        374 to 446,
        989f,
        11.5f,
        colors = Colors.APPLE_WATCH_SERIES_11,
      ),
      Watch(
        "Apple-Watch-Ultra-2-49mm",
        "Apple Watch Ultra 2 (49mm)",
        sz(44f, 49f, 14.4f),
        410 to 502,
        1185f,
        9.5f,
        screenRadius = 6f,
        bevel = 1.3f,
        crown = 7.2f,
        action = true,
        colors = Colors.APPLE_WATCH_ULTRA,
      ),
      Watch(
        "Apple-Watch-Ultra-3-49mm",
        "Apple Watch Ultra 3 (49mm)",
        sz(44f, 49f, 14.4f),
        422 to 514,
        1245f,
        9.5f,
        screenRadius = 6f,
        bevel = 1.3f,
        crown = 7.2f,
        action = true,
        colors = Colors.APPLE_WATCH_ULTRA,
      ),
      Watch(
        "Apple-Watch-SE-3-44mm",
        "Apple Watch SE 3 (44mm)",
        sz(38f, 44f, 10.7f),
        368 to 448,
        977f,
        11.5f,
        bevel = 3f,
        colors = Colors.APPLE_WATCH_SE_3,
      ),
      Watch(
        "Apple-Watch-SE-3-40mm",
        "Apple Watch SE 3 (40mm)",
        sz(34f, 40f, 10.7f),
        324 to 394,
        759f,
        10.5f,
        bevel = 3f,
        colors = Colors.APPLE_WATCH_SE_3,
      ),
      Watch(
        "Apple-Watch-SE-44mm-2nd-generation",
        "Apple Watch SE (44mm) (2nd generation)",
        sz(38f, 44f, 10.7f),
        368 to 448,
        977f,
        11.5f,
        bevel = 3f,
        colors = Colors.APPLE_WATCH_SE_2,
      ),
      Watch(
        "Apple-Watch-SE-40mm-2nd-generation",
        "Apple Watch SE (40mm) (2nd generation)",
        sz(34f, 40f, 10.7f),
        324 to 394,
        759f,
        10.5f,
        bevel = 3f,
        colors = Colors.APPLE_WATCH_SE_2,
      ),
    )

  /** An SDK Wear OS hardware profile: id, name, pixels, round, band width mm (an estimate). */
  private class WearRow(
    val id: String,
    val name: String,
    val px: Pair<Int, Int>,
    val round: Boolean,
    val band: Float,
  )

  private val WEAR =
    listOf(
      WearRow("wearos_small_round", "Wear OS Small Round", 384 to 384, true, 18f),
      WearRow("wearos_large_round", "Wear OS Large Round", 454 to 454, true, 22f),
      WearRow("wearos_xl_round", "Wear OS XL Round", 480 to 480, true, 22f),
      WearRow("wearos_square", "Wear OS Square", 360 to 360, false, 18f),
      WearRow("wearos_rect", "Wear OS Rectangular", 402 to 476, false, 20f),
    )

  /** The density the SDK gives every Wear OS profile (xhdpi), dpi. */
  private const val WEAR_DPI = 320f

  /** How far the back crystal stands proud of the back, mm. */
  private const val DOME = 0.9f

  /** How many segments each end of the band is drawn as, and how long each is, mm. */
  const val BAND_SEGMENTS = 7
  private const val BAND_SEGMENT = 7f

  /** The watch rows of the table. */
  fun rows(): List<Body> = WATCHES.map(::watch) + WEAR.map(::wear)

  private fun wear(r: WearRow): Body {
    val shape = if (r.round) Shape.ROUND else Shape.RECTANGLE
    var screen = Screen(Display.MAIN, Face.FRONT, r.px, WEAR_DPI, shape = shape)
    screen = screen.copy(cornerRadius = if (r.round) min(screen.width, screen.height) / 2f else 0f)
    val body = wearCase(Platform.ANDROID, r.id, r.name, screen, WEAR_SDK, 4.5f)
    val finished = body.copy(finish = Colors.colorways(r.id).firstOrNull()?.finish ?: WEAR_CASE)
    return withBand(finished, r.band)
  }

  private fun watch(p: Watch): Body {
    val (w, h, t) = p.size
    // Apple publishes the display's area, not its density: the width that area gives at the
    // screen's aspect sets the density.
    val width = sqrt(p.area * p.px.first / p.px.second)
    val screen =
      Screen(
        Display.MAIN,
        Face.FRONT,
        p.px,
        p.px.first * MM_PER_INCH / width,
        shape = Shape.ROUNDED,
        cornerRadius = p.screenRadius,
        publishedArea = p.area,
      )
    // The side button lies nearly flush below the crown. An Ultra's crown and side button sit in a
    // guard that stands off the case's right side, and its Action button is on the left.
    val guard = if (p.action) 1.8f else 0f
    val buttons =
      mutableListOf(Button("side", Side.RIGHT, -0.14f * h, 0.2f * h, guard + 0.25f, 0.34f * t))
    if (p.action) buttons += Button("action", Side.LEFT, 0.02f * h, 0.27f * h, 0.5f, 0.3f * t)
    var body =
      Body.of(
        p.id,
        p.name,
        Platform.IOS,
        FormFactor.WATCH,
        APPLE_WATCH,
        true,
        floatArrayOf(w, h, t),
        Corner.continuous(p.corner),
        p.bevel,
        listOf(screen),
        buttons = buttons,
        crown = Crown(Side.RIGHT, 0.16f * h, p.crown, guard + 2.2f),
        finish = p.colors[0].finish,
      )
    val extras = straps(body, p.band).toMutableList()
    extras += appleBack(body, 0.72f * min(w, h))
    if (p.action) {
      // The crown guard: a block of the case's metal the crown and side button stand out of.
      extras +=
        Block(
          PartKind.BUMP,
          w / 2f + (guard - 1.2f) / 2f,
          0.01f * h,
          0f,
          guard + 1.2f,
          0.56f * h,
          0.66f * t,
          Corner.round(1.4f),
          1.2f,
        )
    } else {
      // The microphone's hole in the right side, between the crown and the side button.
      val crownLow = 0.16f * h - p.crown / 2f
      val buttonHigh = -0.14f * h + 0.1f * h
      extras +=
        Block(
          PartKind.TRIM,
          w / 2f - 0.2f,
          (crownLow + buttonHigh) / 2f,
          0f,
          0.6f,
          1f,
          1f,
          Corner.round(0.3f),
          0.1f,
        )
    }
    body = body.copy(extras = extras)
    return body.copy(extras = body.extras + speakerSlots(body))
  }

  /**
   * An Apple Watch's back: the case's metal round the dark sensor crystal, the heart-rate sensors
   * in a machined ring in its middle, and the two band-release buttons near the top and bottom
   * edges.
   */
  private fun appleBack(body: Body, dome: Float): List<Block> {
    val h = body.height
    val t = body.depth
    val out = mutableListOf(backCrystal(t, dome))
    out += sensors(-t / 2f - DOME, dome)
    val y = h / 2f - body.bevel - 1.6f
    for (sign in listOf(1f, -1f)) {
      out += pill(PartKind.TRIM, 0f, sign * y, -t / 2f, 9f, 2.6f, 0.06f, 0.3f)
      out += pill(PartKind.SATIN, 0f, sign * y, -t / 2f, 7.4f, 1.5f, 0.22f, 0.3f)
    }
    return out
  }

  /**
   * The optical heart-rate sensor on top of a back crystal [dome] wide whose top is at [z]: a
   * polished ring, black glass inside it, four photodiodes round the LEDs in the middle.
   */
  private fun sensors(z: Float, dome: Float): List<Block> {
    val out =
      mutableListOf(
        Block.onBack(PartKind.POLISH, 0f, 0f, z, 0.46f * dome, 0.06f, 0.1f),
        Block.onBack(PartKind.LENS, 0f, 0f, z, 0.40f * dome, 0.1f, 0.1f),
      )
    val r = 0.12f * dome
    for ((x, y) in listOf(r to r, -r to r, -r to -r, r to -r)) {
      out += Block.onBack(PartKind.CAMERA, x, y, z - 0.1f, 0.07f * dome, 0.04f, 0.05f)
    }
    out += Block.onBack(PartKind.FLASH, 0f, 0f, z - 0.1f, 0.08f * dome, 0.04f, 0.05f)
    return out
  }

  /** A rounded slot or pill lying on the back face at [z], standing [proud] and sunk [sink]. */
  private fun pill(
    kind: PartKind,
    x: Float,
    y: Float,
    z: Float,
    w: Float,
    h: Float,
    proud: Float,
    sink: Float,
  ): Block =
    Block(
      kind,
      x,
      y,
      z + (sink - proud) / 2f,
      w,
      h,
      proud + sink,
      Corner.round(min(w, h) / 2f),
      min(0.3f * proud, 0.1f),
    )

  /**
   * The speaker's two slots along the left side, on the side's straight and below an Action button
   * when there is one.
   */
  private fun speakerSlots(body: Body): List<Block> {
    val w = body.width
    val h = body.height
    val t = body.depth
    val flat =
      if (body.corner.radius >= min(w, h) / 2f) 3.5f else max(h / 2f - body.corner.radius, 1.5f)
    val left = body.buttons.firstOrNull { it.side == Side.LEFT }
    val low = -flat + 0.5f
    val high = if (left != null) left.at - left.length / 2f - 1f else flat - 0.5f
    val length = min(high - low, 10f)
    if (length < 2f) return emptyList()
    val y = (low + high) / 2f
    val z = min(0.08f * t, 0.8f)
    return listOf(z, -z).map {
      Block(PartKind.TRIM, -w / 2f + 0.25f, y, it, 0.8f, length, 0.7f, Corner.round(0.35f), 0.1f)
    }
  }

  /** The back crystal a watch's sensors sit under: a shallow glass dome on the back. */
  private fun backCrystal(t: Float, diameter: Float): Block =
    Block.onBack(PartKind.LENS, 0f, 0f, -t / 2f, diameter, DOME, 0.3f).copy(bevel = 0.8f)

  /**
   * A Wear OS watch's back (a Pixel Watch's): the dark sensor dome in a polished collar, the
   * heart-rate sensors in its middle and the four charging pins below them.
   */
  private fun wearBack(t: Float, dome: Float): List<Block> {
    val out =
      mutableListOf(
        backCrystal(t, dome),
        Block.onBack(PartKind.POLISH, 0f, 0f, -t / 2f, dome + 1.8f, 0.45f, 0.3f),
      )
    val top = -t / 2f - DOME
    out += sensors(top, dome)
    for (i in 0 until 4) {
      out += Block.onBack(PartKind.POLISH, -3.3f + 2.2f * i, -0.30f * dome, top, 1.1f, 0.08f, 0.1f)
    }
    return out
  }

  /**
   * A watch with no published dimensions: the screen at its density in a generic case, round for a
   * round screen, with a crown, a button, lugs and a band.
   */
  fun generic(g: Table.Spec): Body {
    val screen = g.screen(6f)
    val body = wearCase(g.platform, g.id, g.name, screen, Table.GENERIC, 3.5f)
    val w = body.width
    val h = body.height
    // Apple Watch bands by case height; a Wear OS band is about half the case's narrower side (an
    // estimate), 16 to 24 mm.
    val band =
      if (g.platform == Platform.IOS) appleBand(h)
      else (min(w, h) * 0.5f).coerceIn(16f, 24f).roundToInt().toFloat()
    return withBand(body, band)
  }

  /**
   * The case, crown and buttons round a watch screen: [side] is the bezel to the case's edge, mm.
   * Round screens get a round case, a pebble whose crystal domes down to the band.
   */
  private fun wearCase(
    platform: Platform,
    id: String,
    name: String,
    screen: Screen,
    note: String,
    side: Float,
  ): Body {
    val round = screen.shape == Shape.ROUND
    val t = if (round) 12.3f else 11f
    val bevel = min(side - MeshBuilder.MIN_RADIUS - 0.1f, if (round) 4.4f else 2.6f)
    val sw = screen.width
    val sh = screen.height
    val size: FloatArray
    val corner: Corner
    if (round) {
      val d = max(sw, sh) + 2f * side
      size = floatArrayOf(d, d, t)
      corner = Corner.round(d / 2f)
    } else {
      corner =
        if (screen.shape == Shape.ROUNDED) Corner.continuous(max(screen.cornerRadius, 2f) + side)
        else Corner.round(2f + side)
      size = floatArrayOf(sw + 2f * side, sh + 2f * side, t)
    }
    val (w, h, _) = size
    val buttons =
      if (round) listOf(Button("button", Side.RIGHT, -0.17f * w, 0.12f * w, 0.45f, 2.8f))
      else listOf(Button("button", Side.RIGHT, -0.2f * h, 0.17f * h, 0.3f, 2.8f))
    val crown = Crown(Side.RIGHT, if (round) 0f else 0.1f * h, min(6f, 0.3f * min(w, h)), 2.2f)
    val body =
      Body.of(
        id,
        name,
        platform,
        FormFactor.WATCH,
        note,
        false,
        size,
        corner,
        bevel,
        listOf(screen),
        buttons = buttons,
        crown = crown,
        extras = wearBack(t, 0.62f * min(w, h)),
        finish = WEAR_CASE,
      )
    return body.copy(extras = body.extras + speakerSlots(body))
  }

  /**
   * How far a case's outline stands in from its bounding box at a distance [x] from the centre
   * line, at the top and bottom edges, mm (corners taken as circular arcs).
   */
  fun edgeInset(w: Float, corner: Corner, x: Float): Float {
    val r = corner.radius
    val dx = x - (w / 2f - r)
    if (dx <= 0f) return 0f
    val d = min(dx, r)
    return r - sqrt(r * r - d * d)
  }

  /** Puts the band's parts first among [body]'s extras. */
  private fun withBand(body: Body, band: Float): Body =
    body.copy(extras = straps(body, band) + body.extras)

  /**
   * The lugs and the band, above and below the case: for each end a lug that sinks into the case,
   * then the band as [BAND_SEGMENTS] flat segments that lean further back one after another, so it
   * drapes away behind the case the way a band hangs on a stand.
   */
  private fun straps(body: Body, band: Float): List<Block> {
    val w = body.width
    val h = body.height
    val t = body.depth
    val inset = edgeInset(w, body.corner, band / 2f)
    // The lug reaches 3 mm past the case's edge at the centre line; the band starts inside it.
    val lugLen = inset + 1.5f + 3f
    val lugT = 0.5f * t
    val bandT = 2.6f
    val strapW = max(min(band, w - 4f), 2f)
    val corner = Corner.round(min(1.2f, strapW / 2f - 0.1f))
    val out = mutableListOf<Block>()
    for (sign in listOf(1f, -1f)) {
      val edge = sign * h / 2f
      val lugMid = edge + sign * (3f - lugLen / 2f)
      out += Block(PartKind.STRAP, 0f, lugMid, -0.1f * t, strapW, lugLen, lugT, corner, 1f)
      // The band leaves the lug's end and leans back a little more with every segment.
      var y = edge + sign * 2f
      var z = -0.1f * t
      for (i in 0 until BAND_SEGMENTS) {
        val lean = Math.toRadians(8.0 + 12.0 * i)
        val dy = sign * cos(lean).toFloat()
        val dz = -sin(lean).toFloat()
        // Each overlaps the last by its thickness, so the bend shows no gap.
        out +=
          Block(
            PartKind.STRAP,
            0f,
            y + dy * BAND_SEGMENT / 2f,
            z + dz * BAND_SEGMENT / 2f,
            strapW - 1f,
            BAND_SEGMENT + bandT,
            bandT,
            corner,
            1f,
            sign * lean.toFloat(),
          )
        y += dy * BAND_SEGMENT
        z += dz * BAND_SEGMENT
      }
    }
    return out
  }
}
