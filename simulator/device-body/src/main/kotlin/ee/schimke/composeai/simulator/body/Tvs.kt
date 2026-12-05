// Ported, in part, from simee's crates/sim-core/src/body/tv.rs and car.rs (MIT, Copyright (c) 2024
// Jason Pearson); see simulator/device-body/NOTICE. The streaming box, remotes and car cabin are
// not
// ported.
package ee.schimke.composeai.simulator.body

import kotlin.math.hypot

/**
 * Televisions and car head units: a 55 inch set on a pedestal, sized by its diagonal whatever
 * density the screen reports, and a head unit's display in an even glass bezel.
 */
internal object Tvs {
  private const val ANDROID_TV =
    "Android SDK tv.xml: diagonal and resolution; bezel, thickness and stand estimated (no maker publishes a stand for the emulated set)"
  private const val TV_GENERIC =
    "no published dimensions: a nominal 55 inch television at the screen's pixels (the density follows from the diagonal), with generic bezels and stand"
  private const val CAR_GENERIC =
    "no published dimensions: a head unit round the screen's pixels at its density, in an even glass bezel; the cabin is not drawn"

  /** The nominal panel diagonal, inches: the SDK's TV definitions are all 55". */
  private const val DIAGONAL = 55f
  /** Bezel on every side, mm: the thin frame of an edge-lit panel. */
  private const val BEZEL = 9f
  /** Panel thickness, mm. */
  private const val THICKNESS = 14f

  /** A head unit's even glass bezel round its display, mm, and its housing's depth. */
  const val CAR_BEZEL = 4.5f
  private const val CAR_DEPTH = 30f

  /** The SDK's TV rows. */
  fun rows(): List<Body> =
    listOf(
      television("tv_720p", "Television (720p)", 1280 to 720, ANDROID_TV, true),
      television("tv_1080p", "Television (1080p)", 1920 to 1080, ANDROID_TV, true),
      television("tv_4k", "Television (4K)", 3840 to 2160, ANDROID_TV, true),
    )

  /** A TV with no row: the screen's pixels on a nominal 55 inch panel. */
  fun generic(g: Table.Spec): Body = television(g.id, g.name, g.px, TV_GENERIC, false)

  private fun block(
    kind: PartKind,
    x: Float,
    y: Float,
    z: Float,
    w: Float,
    h: Float,
    d: Float,
    radius: Float,
    bevel: Float,
  ) = Block(kind, x, y, z, w, h, d, Corner.round(radius), bevel)

  /**
   * A television at [px] with a 55 inch diagonal, on a pedestal and a base. The panel is centred on
   * the body's origin and the stand hangs below it.
   */
  private fun television(
    id: String,
    name: String,
    px: Pair<Int, Int>,
    note: String,
    published: Boolean,
  ): Body {
    val ppi = hypot(px.first.toFloat(), px.second.toFloat()) / DIAGONAL
    // The screen is a rectangle: a television's corners are square.
    val screen =
      Screen(
        Display.MAIN,
        Face.FRONT,
        px,
        ppi,
        shape = Shape.RECTANGLE,
        publishedDiagonal = if (published) DIAGONAL else null,
      )
    val w = screen.width + 2f * BEZEL
    val h = screen.height + 2f * BEZEL
    // The pedestal reaches up behind the bottom bezel and the base lies under it.
    val neck = 70f
    val neckW = 150f
    val base = 12f
    val baseW = 460f
    val baseD = 240f
    val neckTop = -h / 2f + BEZEL - 1f
    val neckBottom = neckTop - neck - 8f
    val baseTop = neckBottom + 2f
    val floor = baseTop - base
    val extras =
      listOf(
        block(PartKind.STAND, 0f, (neckTop + neckBottom) / 2f, 0f, neckW, neck + 8f, 24f, 4f, 3f),
        block(PartKind.STAND, 0f, (baseTop + floor) / 2f, 0f, baseW, base, baseD, 5f, 3f),
        // The back: a molded housing over the lower part of the panel's back.
        block(
          PartKind.TRIM,
          0f,
          -0.12f * h,
          -THICKNESS / 2f - 9f,
          0.62f * w,
          0.52f * h,
          20f,
          18f,
          6f,
        ),
      )
    return Body.of(
      id,
      name,
      Platform.ANDROID,
      FormFactor.TV,
      note,
      published,
      floatArrayOf(w, h, THICKNESS),
      Corner(3f, 2f),
      1f,
      listOf(screen),
      extras = extras,
      // A dark gunmetal aluminum frame round the panel's glass, a black plastic back.
      finish =
        Finish(
          Surface.ALUMINUM,
          Rgb(0.045f, 0.046f, 0.05f),
          Surface.PLASTIC,
          Rgb(0.016f, 0.016f, 0.018f),
        ),
    )
  }

  /**
   * A head unit: the display set in a thin even bezel of glass whose outer corner is the display's
   * own radius plus the bezel, so the two outlines are concentric.
   */
  fun headUnit(g: Table.Spec): Body {
    val screen = g.screen(2f)
    val w = screen.width + 2f * CAR_BEZEL
    val h = screen.height + 2f * CAR_BEZEL
    val radius = MeshBuilder.openingRadius(screen, 2f) + CAR_BEZEL
    return Body.of(
      g.id,
      g.name,
      g.platform,
      FormFactor.CAR,
      CAR_GENERIC,
      false,
      floatArrayOf(w, h, CAR_DEPTH),
      Corner(radius, 2f),
      1.5f,
      listOf(screen),
      // Gloss black glass over the display and a dark molded back.
      finish =
        Finish(
          Surface.PLASTIC,
          Rgb(0.016f, 0.016f, 0.018f),
          Surface.PLASTIC,
          Rgb(0.02f, 0.02f, 0.022f),
        ),
    )
  }
}
