// Ported from simee's crates/sim-core/src/body/colors.rs (MIT, Copyright (c) 2024 Jason Pearson);
// see simulator/device-body/NOTICE.
package ee.schimke.composeai.simulator.body

/**
 * The colors a maker sells each body in, as a table: a row's [Body.finish] is its first colorway.
 * Colors are linear RGB, read off the maker's product photos (an estimate: no maker publishes them
 * as numbers).
 */
object Colors {
  private fun way(name: String, frame: Surface, frameColor: Rgb, back: Surface, backColor: Rgb) =
    Colorway(name, Finish(frame, frameColor, back, backColor))

  private fun rgb(r: Float, g: Float, b: Float) = Rgb(r, g, b)

  /** One metal for the band and the back (an aluminum unibody). */
  private fun solid(name: String, metal: Surface, color: Rgb) =
    way(name, metal, color, metal, color)

  /** A watch case: [solid] under a crystal that curves down to the case. */
  private fun case(name: String, metal: Surface, color: Rgb) =
    Colorway(name, Finish(metal, color, metal, color).wrapped())

  /** Pixel 9: a satin aluminum frame and a polished glass back, each in the color. */
  val PIXEL_9 =
    listOf(
      way(
        "Porcelain",
        Surface.ALUMINUM,
        rgb(0.70f, 0.66f, 0.58f),
        Surface.GLASS,
        rgb(0.80f, 0.76f, 0.67f),
      ),
      way(
        "Obsidian",
        Surface.ALUMINUM,
        rgb(0.075f, 0.076f, 0.082f),
        Surface.GLASS,
        rgb(0.008f, 0.0085f, 0.010f),
      ),
      way(
        "Wintergreen",
        Surface.ALUMINUM,
        rgb(0.48f, 0.58f, 0.48f),
        Surface.GLASS,
        rgb(0.56f, 0.69f, 0.54f),
      ),
      way(
        "Peony",
        Surface.ALUMINUM,
        rgb(0.78f, 0.36f, 0.48f),
        Surface.GLASS,
        rgb(0.88f, 0.42f, 0.56f),
      ),
    )

  /** Pixel 9 Pro: a polished aluminum frame and a matte glass back. */
  val PIXEL_9_PRO =
    listOf(
      way(
        "Hazel",
        Surface.POLISHED,
        rgb(0.34f, 0.37f, 0.32f),
        Surface.MATTE_GLASS,
        rgb(0.25f, 0.28f, 0.24f),
      ),
      way(
        "Obsidian",
        Surface.POLISHED,
        rgb(0.11f, 0.11f, 0.115f),
        Surface.MATTE_GLASS,
        rgb(0.020f, 0.021f, 0.024f),
      ),
      way(
        "Porcelain",
        Surface.POLISHED,
        rgb(0.74f, 0.70f, 0.62f),
        Surface.MATTE_GLASS,
        rgb(0.80f, 0.77f, 0.69f),
      ),
      way(
        "Rose Quartz",
        Surface.POLISHED,
        rgb(0.78f, 0.55f, 0.50f),
        Surface.MATTE_GLASS,
        rgb(0.85f, 0.62f, 0.58f),
      ),
    )

  /** Pixel 9 Pro XL: the Pro's colors, Obsidian first. */
  val PIXEL_9_PRO_XL = listOf(PIXEL_9_PRO[1], PIXEL_9_PRO[2], PIXEL_9_PRO[0], PIXEL_9_PRO[3])

  /** Pixel 8: a satin aluminum frame and a glossy glass back. */
  val PIXEL_8 =
    listOf(
      way(
        "Obsidian",
        Surface.ALUMINUM,
        rgb(0.06f, 0.06f, 0.065f),
        Surface.GLASS,
        rgb(0.016f, 0.017f, 0.02f),
      ),
      way(
        "Hazel",
        Surface.ALUMINUM,
        rgb(0.26f, 0.29f, 0.25f),
        Surface.GLASS,
        rgb(0.22f, 0.25f, 0.21f),
      ),
      way(
        "Rose",
        Surface.ALUMINUM,
        rgb(0.80f, 0.58f, 0.52f),
        Surface.GLASS,
        rgb(0.86f, 0.64f, 0.58f),
      ),
      way(
        "Mint",
        Surface.ALUMINUM,
        rgb(0.58f, 0.76f, 0.64f),
        Surface.GLASS,
        rgb(0.64f, 0.82f, 0.70f),
      ),
    )

  /** Pixel 8 Pro: a polished aluminum frame and a matte glass back. */
  val PIXEL_8_PRO =
    listOf(
      way(
        "Porcelain",
        Surface.POLISHED,
        rgb(0.66f, 0.64f, 0.60f),
        Surface.MATTE_GLASS,
        rgb(0.70f, 0.67f, 0.61f),
      ),
      way(
        "Obsidian",
        Surface.POLISHED,
        rgb(0.10f, 0.10f, 0.105f),
        Surface.MATTE_GLASS,
        rgb(0.018f, 0.019f, 0.022f),
      ),
      way(
        "Bay",
        Surface.POLISHED,
        rgb(0.36f, 0.52f, 0.72f),
        Surface.MATTE_GLASS,
        rgb(0.42f, 0.58f, 0.80f),
      ),
      way(
        "Mint",
        Surface.POLISHED,
        rgb(0.58f, 0.76f, 0.64f),
        Surface.MATTE_GLASS,
        rgb(0.64f, 0.82f, 0.70f),
      ),
    )

  /** Pixel Fold: a polished aluminum frame and a matte glass back. */
  val PIXEL_FOLD =
    listOf(
      way(
        "Porcelain",
        Surface.POLISHED,
        rgb(0.66f, 0.64f, 0.60f),
        Surface.MATTE_GLASS,
        rgb(0.74f, 0.71f, 0.64f),
      ),
      way(
        "Obsidian",
        Surface.POLISHED,
        rgb(0.10f, 0.10f, 0.105f),
        Surface.MATTE_GLASS,
        rgb(0.018f, 0.019f, 0.022f),
      ),
    )

  /** Pixel 9 Pro Fold: a polished aluminum frame and a matte glass back. */
  val PIXEL_9_PRO_FOLD =
    listOf(
      way(
        "Porcelain",
        Surface.POLISHED,
        rgb(0.74f, 0.70f, 0.62f),
        Surface.MATTE_GLASS,
        rgb(0.80f, 0.77f, 0.69f),
      ),
      way(
        "Obsidian",
        Surface.POLISHED,
        rgb(0.11f, 0.11f, 0.115f),
        Surface.MATTE_GLASS,
        rgb(0.010f, 0.011f, 0.013f),
      ),
    )

  /** Pixel Tablet: one aluminum shell under a matte nano-ceramic coating, frame and back alike. */
  val PIXEL_TABLET =
    listOf(
      way(
        "Porcelain",
        Surface.MATTE_GLASS,
        rgb(0.72f, 0.69f, 0.62f),
        Surface.MATTE_GLASS,
        rgb(0.74f, 0.71f, 0.64f),
      ),
      way(
        "Hazel",
        Surface.MATTE_GLASS,
        rgb(0.22f, 0.25f, 0.22f),
        Surface.MATTE_GLASS,
        rgb(0.23f, 0.26f, 0.23f),
      ),
      way(
        "Rose",
        Surface.MATTE_GLASS,
        rgb(0.80f, 0.60f, 0.55f),
        Surface.MATTE_GLASS,
        rgb(0.82f, 0.62f, 0.57f),
      ),
    )

  private val JET_BLACK = case("Jet Black", Surface.POLISHED, rgb(0.012f, 0.012f, 0.014f))
  private val ROSE_GOLD = case("Rose Gold", Surface.ALUMINUM, rgb(0.78f, 0.56f, 0.48f))
  private val WATCH_SILVER = case("Silver", Surface.ALUMINUM, rgb(0.70f, 0.70f, 0.71f))
  private val NATURAL_TITANIUM =
    case("Natural Titanium", Surface.POLISHED, rgb(0.58f, 0.56f, 0.52f))
  private val GOLD_TITANIUM = case("Gold Titanium", Surface.POLISHED, rgb(0.72f, 0.56f, 0.34f))
  private val SLATE_TITANIUM = case("Slate Titanium", Surface.POLISHED, rgb(0.13f, 0.13f, 0.14f))
  private val STARLIGHT = case("Starlight", Surface.ALUMINUM, rgb(0.70f, 0.67f, 0.61f))
  private val MIDNIGHT = case("Midnight", Surface.ALUMINUM, rgb(0.035f, 0.040f, 0.055f))

  /** Apple Watch Series 10: aluminum and polished titanium, natural titanium first. */
  val APPLE_WATCH_SERIES_10 =
    listOf(NATURAL_TITANIUM, JET_BLACK, ROSE_GOLD, WATCH_SILVER, GOLD_TITANIUM, SLATE_TITANIUM)

  /** Apple Watch Series 11: Jet Black, Space Gray, Silver and Rose Gold aluminum, and titanium. */
  val APPLE_WATCH_SERIES_11 =
    listOf(
      JET_BLACK,
      case("Space Gray", Surface.ALUMINUM, rgb(0.16f, 0.165f, 0.17f)),
      WATCH_SILVER,
      ROSE_GOLD,
      NATURAL_TITANIUM,
      GOLD_TITANIUM,
      SLATE_TITANIUM,
    )

  /** Apple Watch Ultra 2 and 3: brushed titanium under a flat sapphire crystal (no wrap). */
  val APPLE_WATCH_ULTRA =
    listOf(
      solid("Natural", Surface.TITANIUM, rgb(0.50f, 0.48f, 0.44f)),
      solid("Black", Surface.TITANIUM, rgb(0.035f, 0.035f, 0.038f)),
    )

  /** Apple Watch SE 3: Starlight and Midnight aluminum. */
  val APPLE_WATCH_SE_3 = listOf(STARLIGHT, MIDNIGHT)

  /** Apple Watch SE (2nd generation): Starlight, Midnight and Silver aluminum. */
  val APPLE_WATCH_SE_2 = listOf(STARLIGHT, MIDNIGHT, WATCH_SILVER)

  private val POLISHED_SILVER = case("Polished Silver", Surface.POLISHED, rgb(0.66f, 0.66f, 0.67f))
  private val MATTE_BLACK = case("Matte Black", Surface.ALUMINUM, rgb(0.030f, 0.030f, 0.033f))

  /** A round Wear OS watch the size of a Pixel Watch 3 (41mm): its aluminum cases. */
  val PIXEL_WATCH_41 =
    listOf(
      POLISHED_SILVER,
      MATTE_BLACK,
      case("Champagne Gold", Surface.POLISHED, rgb(0.74f, 0.62f, 0.46f)),
    )

  /** A round Wear OS watch the size of a Pixel Watch 3 (45mm): its aluminum cases. */
  val PIXEL_WATCH_45 =
    listOf(
      POLISHED_SILVER,
      MATTE_BLACK,
      case("Matte Hazel", Surface.ALUMINUM, rgb(0.22f, 0.25f, 0.22f)),
    )

  /** A square Wear OS watch: polished silver or matte black aluminum. */
  val WEAR_SQUARE = listOf(POLISHED_SILVER, MATTE_BLACK)

  private val IPAD_SILVER = solid("Silver", Surface.ALUMINUM, rgb(0.74f, 0.74f, 0.75f))
  private val IPAD_STARLIGHT = solid("Starlight", Surface.ALUMINUM, rgb(0.70f, 0.66f, 0.60f))
  private val IPAD_SPACE_GRAY = solid("Space Gray", Surface.ALUMINUM, rgb(0.20f, 0.205f, 0.21f))
  private val IPAD_AIR_BLUE = solid("Blue", Surface.ALUMINUM, rgb(0.42f, 0.50f, 0.60f))
  private val IPAD_PURPLE = solid("Purple", Surface.ALUMINUM, rgb(0.50f, 0.45f, 0.58f))

  /** iPad Pro (M4): Space Black and Silver. */
  val IPAD_PRO =
    listOf(solid("Space Black", Surface.ALUMINUM, rgb(0.055f, 0.055f, 0.06f)), IPAD_SILVER)

  /** iPad Pro 13-inch (M4): Silver first. */
  val IPAD_PRO_13 = listOf(IPAD_PRO[1], IPAD_PRO[0])

  /** iPad Air 11-inch (M3): Blue, Purple, Starlight and Space Gray. */
  val IPAD_AIR_11 = listOf(IPAD_AIR_BLUE, IPAD_PURPLE, IPAD_STARLIGHT, IPAD_SPACE_GRAY)

  /** iPad Air 13-inch (M3): Starlight first. */
  val IPAD_AIR_13 = listOf(IPAD_STARLIGHT, IPAD_AIR_BLUE, IPAD_PURPLE, IPAD_SPACE_GRAY)

  /** iPad mini (A17 Pro): Purple, Blue, Starlight and Space Gray. */
  val IPAD_MINI =
    listOf(
      solid("Purple", Surface.ALUMINUM, rgb(0.38f, 0.36f, 0.48f)),
      solid("Blue", Surface.ALUMINUM, rgb(0.40f, 0.48f, 0.58f)),
      IPAD_STARLIGHT,
      IPAD_SPACE_GRAY,
    )

  /** iPad (A16): Silver, Blue, Pink and Yellow. */
  val IPAD_A16 =
    listOf(
      IPAD_SILVER,
      solid("Blue", Surface.ALUMINUM, rgb(0.38f, 0.55f, 0.72f)),
      solid("Pink", Surface.ALUMINUM, rgb(0.85f, 0.48f, 0.55f)),
      solid("Yellow", Surface.ALUMINUM, rgb(0.90f, 0.78f, 0.36f)),
    )

  /** Surface Duo: Glacier, white glass on both outer faces round a white band. */
  val SURFACE_DUO =
    listOf(
      way(
        "Glacier",
        Surface.PLASTIC,
        rgb(0.74f, 0.74f, 0.74f),
        Surface.GLASS,
        rgb(0.80f, 0.80f, 0.80f),
      ),
    )

  /** iPhone Duo (a simulator device type): an aluminum unibody in the iPhone 17 Pro's colors. */
  val IPHONE_DUO =
    listOf(
      solid("Silver", Surface.ALUMINUM, rgb(0.74f, 0.74f, 0.75f)),
      solid("Cosmic Orange", Surface.ALUMINUM, rgb(0.80f, 0.22f, 0.045f)),
      solid("Deep Blue", Surface.ALUMINUM, rgb(0.14f, 0.20f, 0.36f)),
    )

  /**
   * The colors the table's row [id] is sold in, its own finish first; empty for a body the table
   * has no colors for (a generic body).
   */
  fun colorways(id: String): List<Colorway> =
    when (id) {
      "pixel_9" -> PIXEL_9
      "pixel_9_pro" -> PIXEL_9_PRO
      "pixel_9_pro_xl" -> PIXEL_9_PRO_XL
      "pixel_8" -> PIXEL_8
      "pixel_8_pro" -> PIXEL_8_PRO
      "pixel_fold" -> PIXEL_FOLD
      "pixel_9_pro_fold" -> PIXEL_9_PRO_FOLD
      "pixel_tablet" -> PIXEL_TABLET
      "Apple-Watch-Series-10-46mm",
      "Apple-Watch-Series-10-42mm" -> APPLE_WATCH_SERIES_10
      "Apple-Watch-Series-11-46mm",
      "Apple-Watch-Series-11-42mm" -> APPLE_WATCH_SERIES_11
      "Apple-Watch-Ultra-2-49mm",
      "Apple-Watch-Ultra-3-49mm" -> APPLE_WATCH_ULTRA
      "Apple-Watch-SE-3-44mm",
      "Apple-Watch-SE-3-40mm" -> APPLE_WATCH_SE_3
      "Apple-Watch-SE-44mm-2nd-generation",
      "Apple-Watch-SE-40mm-2nd-generation" -> APPLE_WATCH_SE_2
      "wearos_small_round" -> PIXEL_WATCH_41
      "wearos_large_round",
      "wearos_xl_round" -> PIXEL_WATCH_45
      "wearos_square",
      "wearos_rect" -> WEAR_SQUARE
      "iPad-Pro-11-inch-M4" -> IPAD_PRO
      "iPad-Pro-13-inch-M4" -> IPAD_PRO_13
      "iPad-Air-11-inch-M3" -> IPAD_AIR_11
      "iPad-Air-13-inch-M3" -> IPAD_AIR_13
      "iPad-mini-A17-Pro" -> IPAD_MINI
      "iPad-A16" -> IPAD_A16
      "surface_duo" -> SURFACE_DUO
      "iPhone-Duo" -> IPHONE_DUO
      else -> emptyList()
    }
}
