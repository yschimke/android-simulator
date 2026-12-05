// Ported from simee's crates/sim-core/src/body/table.rs (MIT, Copyright (c) 2024 Jason Pearson),
// with screen sizes from its fold.rs, duo.rs and ios_display.rs; see simulator/device-body/NOTICE.
package ee.schimke.composeai.simulator.body

import kotlin.math.max
import kotlin.math.min

/**
 * The body table: one row per device type, with published outer dimensions and display sizes where
 * the maker publishes them, and generic bodies derived from a screen otherwise. Corner radii,
 * camera housings, lens sizes and button positions are not published by anyone; they are estimates,
 * and each row's note says so. No row carries a logo or a vendor asset.
 */
internal object Table {
  const val APPLE =
    "Apple tech specs (apple.com/iphone/compare, apple.com/ipad/compare): outer size, display diagonal and pixel density; corner radii, frame edge, camera housing, lenses and button positions estimated"
  const val PIXEL =
    "Google Pixel tech specs (store.google.com, each phone's Tech Specs): outer size, display diagonal, resolution and pixel density; corner radii, frame edge, camera bar, lenses, punch hole and button positions estimated"
  const val PIXEL_TABLET =
    "Google Pixel Tablet tech specs (store.google.com): outer size, display diagonal, resolution and pixel density; corner radii, camera and button positions estimated"
  const val PIXEL_9_PRO_FOLD =
    "Google Pixel 9 Pro Fold tech specs (store.google.com): unfolded size, both displays' diagonals, resolutions and pixel densities; corner radii, camera block, lenses and buttons estimated"
  const val PIXEL_FOLD =
    "Google Pixel Fold tech specs: unfolded size, both displays' diagonals and pixel densities; corner radii, camera bar and buttons estimated"
  const val SURFACE_DUO =
    "Microsoft Surface Duo tech specs: open size, display diagonal and pixel density; corner radii and buttons estimated"
  const val GENERIC =
    "no published dimensions: derived from the screen's pixels at its density, with generic bezels"
  const val IPHONE_DUO =
    "no published dimensions: derived from its two screens as the simulator reports them at an assumed 460 ppi, with generic bezels; the camera plateau and colors follow the iPhone 17 Pro's (estimates)"

  /**
   * Every row, in the table's order: phones, tablets, watches, foldables, TVs, then the AVD
   * reference screens.
   */
  val rows: List<Body> by lazy {
    val out = mutableListOf<Body>()
    out += IPHONES.map(::iphone)
    out += PIXELS.map(::pixel)
    out += IPADS.map(::ipad)
    out += pixelTablet()
    out += Watches.rows()
    out += pixelFold()
    out += pixel9ProFold()
    out += surfaceDuo()
    out += iphoneDuo()
    out += Tvs.rows()
    // The Android emulator's reference screens for each form factor.
    for ((ff, ref) in REFERENCE) {
      out +=
        generic(
          Platform.ANDROID,
          ff,
          ref.w,
          ref.h,
          ref.dpi.toFloat(),
          ref.shape,
          ref.folded,
          HingeSpec(),
        )
    }
    out
  }

  /** An AVD form factor's reference screen. */
  class Reference(
    val w: Int,
    val h: Int,
    val dpi: Int,
    val shape: Shape,
    val folded: Pair<Int, Int>? = null,
  )

  val REFERENCE: List<Pair<FormFactor, Reference>> =
    listOf(
      FormFactor.PHONE to Reference(720, 1280, 320, Shape.ROUNDED),
      FormFactor.TABLET to Reference(2560, 1600, 320, Shape.ROUNDED),
      FormFactor.FOLDABLE to Reference(2208, 1840, 420, Shape.RECTANGLE, 1080 to 2092),
      FormFactor.WATCH to Reference(454, 454, 320, Shape.ROUND),
      FormFactor.TV to Reference(1920, 1080, 320, Shape.RECTANGLE),
      FormFactor.CAR to Reference(1024, 768, 160, Shape.RECTANGLE),
    )

  /** The screen outline the Android emulator's reference profile gives a form factor. */
  fun referenceShape(platform: Platform, ff: FormFactor): Shape =
    when {
      platform == Platform.IOS && ff != FormFactor.TV && ff != FormFactor.CAR -> Shape.ROUNDED
      else -> REFERENCE.first { it.first == ff }.second.shape
    }

  // --- Finishes and camera parts ---

  /** Silver anodized aluminum, back and band. */
  private val SILVER =
    Finish(Surface.ALUMINUM, Rgb(0.74f, 0.74f, 0.75f), Surface.ALUMINUM, Rgb(0.74f, 0.74f, 0.75f))

  /**
   * A camera lens on the back: a ring of the housing's metal standing [rim] proud of [z] (the face
   * it sits on), and the lens glass inside it.
   */
  private fun lens(x: Float, y: Float, z: Float, diameter: Float, rim: Float): List<Block> =
    listOf(
      Block.onBack(PartKind.BUMP, x, y, z, diameter, rim, 0.3f),
      Block.onBack(PartKind.CAMERA, x, y, z - rim, diameter - 2.4f, 0.1f, 0.3f),
    )

  /** A flash or sensor window lying flush on the back at [z]. */
  private fun flash(x: Float, y: Float, z: Float, diameter: Float): Block =
    Block.onBack(PartKind.FLASH, x, y, z, diameter, 0.08f, 0.3f)

  // --- iPhone ---

  /** How an iPhone's cameras are housed. */
  sealed interface Housing {
    /** A plateau across the back's top, [tall] mm tall, with [lenses] lenses at its end. */
    data class Plateau(val tall: Float, val lenses: Int) : Housing

    /** A square island with three lenses, its side mm. */
    data class Square(val side: Float) : Housing

    /** An upright pill with two lenses: width and height, mm. */
    data class Pill(val w: Float, val h: Float) : Housing

    /** One lens in a round bump of this diameter, mm. */
    data class Single(val d: Float) : Housing
  }

  data class Phone(
    val id: String,
    val name: String,
    val size: FloatArray,
    val px: Pair<Int, Int>,
    val ppi: Float,
    val inches: Float,
    /** The display's corner radius as a circular corner reads, mm (drawn continuous). */
    val screenRadius: Float = 10.3f,
    val cutout: CutoutKind? = CutoutKind.ISLAND,
    val housing: Housing = Housing.Pill(16.5f, 35f),
    val housingHeight: Float = 1.9f,
    /** The radius the band's edges are rounded over, mm. */
    val edge: Float = 1.3f,
    /** The Action button (else the ring/silent switch). */
    val action: Boolean = true,
    val cameraControl: Boolean = true,
    val finish: Finish = SILVER,
  )

  private fun f(r: Float, g: Float, b: Float) = Rgb(r, g, b)

  private fun fin(frame: Surface, fc: Rgb, back: Surface, bc: Rgb) = Finish(frame, fc, back, bc)

  val IPHONES: List<Phone> =
    listOf(
      // Cosmic orange: an aluminum unibody, the plateau cut from it.
      Phone(
        "iPhone-17-Pro",
        "iPhone 17 Pro",
        floatArrayOf(71.9f, 150.0f, 8.75f),
        1206 to 2622,
        460f,
        6.3f,
        housing = Housing.Plateau(38f, 3),
        housingHeight = 2.0f,
        edge = 1.4f,
        finish =
          fin(Surface.ALUMINUM, f(0.80f, 0.22f, 0.045f), Surface.ALUMINUM, f(0.80f, 0.22f, 0.045f)),
      ),
      // The iPhone 18 Pro's published size is the 17 Pro's; its island is narrower. Deep blue.
      Phone(
        "iPhone-18-Pro",
        "iPhone 18 Pro",
        floatArrayOf(71.9f, 150.0f, 8.75f),
        1206 to 2622,
        460f,
        6.3f,
        housing = Housing.Plateau(38f, 3),
        housingHeight = 2.0f,
        edge = 1.4f,
        finish =
          fin(Surface.ALUMINUM, f(0.14f, 0.20f, 0.36f), Surface.ALUMINUM, f(0.14f, 0.20f, 0.36f)),
      ),
      Phone(
        "iPhone-17-Pro-Max",
        "iPhone 17 Pro Max",
        floatArrayOf(78.0f, 163.4f, 8.75f),
        1320 to 2868,
        460f,
        6.9f,
        housing = Housing.Plateau(40f, 3),
        housingHeight = 2.0f,
        edge = 1.4f,
      ),
      // Mist blue: color-infused matte glass in an aluminum band.
      Phone(
        "iPhone-17",
        "iPhone 17",
        floatArrayOf(71.5f, 149.6f, 7.95f),
        1206 to 2622,
        460f,
        6.3f,
        finish =
          fin(
            Surface.ALUMINUM,
            f(0.36f, 0.45f, 0.60f),
            Surface.MATTE_GLASS,
            f(0.30f, 0.40f, 0.58f),
          ),
      ),
      // Cloud white: a glass back in a polished titanium band.
      Phone(
        "iPhone-Air",
        "iPhone Air",
        floatArrayOf(74.7f, 156.2f, 5.64f),
        1260 to 2736,
        460f,
        6.5f,
        housing = Housing.Plateau(21f, 1),
        housingHeight = 2.6f,
        edge = 1.5f,
        finish =
          fin(Surface.POLISHED, f(0.78f, 0.78f, 0.77f), Surface.GLASS, f(0.80f, 0.80f, 0.79f)),
      ),
      Phone(
        "iPhone-16e",
        "iPhone 16e",
        floatArrayOf(71.5f, 146.7f, 7.8f),
        1170 to 2532,
        460f,
        6.1f,
        screenRadius = 7.8f,
        cutout = CutoutKind.NOTCH,
        housing = Housing.Single(14f),
        housingHeight = 1.4f,
        cameraControl = false,
        finish =
          fin(
            Surface.ALUMINUM,
            f(0.76f, 0.76f, 0.76f),
            Surface.MATTE_GLASS,
            f(0.80f, 0.80f, 0.79f),
          ),
      ),
      // Ultramarine and teal: color-infused glass.
      Phone(
        "iPhone-16",
        "iPhone 16",
        floatArrayOf(71.6f, 147.6f, 7.8f),
        1179 to 2556,
        460f,
        6.1f,
        screenRadius = 9.1f,
        finish =
          fin(
            Surface.ALUMINUM,
            f(0.22f, 0.27f, 0.62f),
            Surface.MATTE_GLASS,
            f(0.16f, 0.20f, 0.60f),
          ),
      ),
      Phone(
        "iPhone-16-Plus",
        "iPhone 16 Plus",
        floatArrayOf(77.8f, 160.9f, 7.8f),
        1290 to 2796,
        460f,
        6.7f,
        screenRadius = 9.1f,
        finish =
          fin(
            Surface.ALUMINUM,
            f(0.30f, 0.50f, 0.48f),
            Surface.MATTE_GLASS,
            f(0.26f, 0.48f, 0.46f),
          ),
      ),
      // Natural and desert titanium over matte glass.
      Phone(
        "iPhone-16-Pro",
        "iPhone 16 Pro",
        floatArrayOf(71.5f, 149.6f, 8.25f),
        1206 to 2622,
        460f,
        6.3f,
        housing = Housing.Square(37f),
        housingHeight = 2.4f,
        edge = 1.1f,
        finish =
          fin(
            Surface.TITANIUM,
            f(0.47f, 0.44f, 0.40f),
            Surface.MATTE_GLASS,
            f(0.50f, 0.47f, 0.43f),
          ),
      ),
      Phone(
        "iPhone-16-Pro-Max",
        "iPhone 16 Pro Max",
        floatArrayOf(77.6f, 163.0f, 8.25f),
        1320 to 2868,
        460f,
        6.9f,
        housing = Housing.Square(39.5f),
        housingHeight = 2.4f,
        edge = 1.1f,
        finish =
          fin(
            Surface.TITANIUM,
            f(0.56f, 0.45f, 0.36f),
            Surface.MATTE_GLASS,
            f(0.60f, 0.50f, 0.42f),
          ),
      ),
      // Midnight: a glass back in a rounded aluminum band.
      Phone(
        "iPhone-SE-3rd-generation",
        "iPhone SE (3rd generation)",
        floatArrayOf(67.3f, 138.4f, 7.3f),
        750 to 1334,
        326f,
        4.7f,
        screenRadius = 0f,
        cutout = null,
        housing = Housing.Single(9.5f),
        housingHeight = 0.9f,
        edge = 2.0f,
        action = false,
        cameraControl = false,
        finish =
          fin(Surface.ALUMINUM, f(0.05f, 0.055f, 0.07f), Surface.GLASS, f(0.014f, 0.016f, 0.024f)),
      ),
    )

  /**
   * The Dynamic Island as iOS keeps it out, per device type: the portrait screen in points, then
   * the island's left, top, width and height in points (3 pixels a point).
   */
  private val ISLANDS: Map<String, FloatArray> =
    mapOf(
      "iPhone-17" to floatArrayOf(402f, 874f, 138.333f, 14f, 125f, 36.667f),
      "iPhone-17-Pro" to floatArrayOf(402f, 874f, 138.333f, 14f, 125f, 36.667f),
      "iPhone-17-Pro-Max" to floatArrayOf(440f, 956f, 157.333f, 14f, 125.333f, 36.667f),
      "iPhone-Air" to floatArrayOf(420f, 912f, 147.333f, 20f, 125.333f, 36.667f),
      "iPhone-16" to floatArrayOf(393f, 852f, 134f, 11.333f, 125f, 36.667f),
      "iPhone-16-Plus" to floatArrayOf(430f, 932f, 152.333f, 11.333f, 125.333f, 36.667f),
      "iPhone-16-Pro" to floatArrayOf(402f, 874f, 138.333f, 14f, 125f, 36.667f),
      "iPhone-16-Pro-Max" to floatArrayOf(440f, 956f, 157.333f, 14f, 125.333f, 36.667f),
      "iPhone-18-Pro" to floatArrayOf(402f, 874f, 153.667f, 14f, 94.667f, 36.667f),
    )

  /**
   * The measured island of device type [id] on a screen of [ppi], mm, if iOS was asked about it.
   */
  fun measuredIsland(id: String, ppi: Float): Cutout? {
    val d = ISLANDS[id] ?: return null
    val mm = 3f * MM_PER_INCH / ppi
    val (w, h, x, y, cw, ch) = d
    return Cutout(
      CutoutKind.ISLAND,
      (x + cw / 2f - w / 2f) * mm,
      (h / 2f - (y + ch / 2f)) * mm,
      cw * mm,
      ch * mm,
    )
  }

  private operator fun FloatArray.component6() = this[5]

  /**
   * The camera housing of an iPhone: its bump and the lenses, flash and sensor on it, placed as
   * seen from the front, so the back's top left (where the lenses are) is at +x.
   */
  private fun iphoneCameras(p: Phone): Pair<Bump, List<Block>> {
    val (w, h, t) = p.size
    val top = -t / 2f - p.housingHeight
    val back = -t / 2f
    val parts = mutableListOf<Block>()
    val bump =
      when (val housing = p.housing) {
        is Housing.Plateau -> {
          val tall = housing.tall
          val bw = w - 6.4f
          val margin = 3.2f
          val cy = h / 2f - margin - tall / 2f
          val radius = min(max(p.screenRadius + 2.6f - margin, 4f), tall / 2f)
          if (housing.lenses >= 3) {
            val d = 0.41f * tall
            val x = bw / 2f - 0.29f * tall
            val dy = 0.24f * tall
            parts += lens(x, cy + dy, top, d, 1f)
            parts += lens(x, cy - dy, top, d, 1f)
            parts += lens(x - 0.445f * tall, cy, top, d, 1f)
            parts += flash(-bw / 2f + 0.26f * tall, cy + dy, top, 6.2f)
            parts +=
              Block.onBack(
                PartKind.CAMERA,
                -bw / 2f + 0.26f * tall,
                cy - dy,
                top,
                5.6f,
                0.08f,
                0.3f,
              )
          } else {
            parts += lens(bw / 2f - tall / 2f, cy, top, 0.66f * tall, 0.8f)
            parts += flash(-bw / 2f + tall / 2f, cy, top, 5.6f)
          }
          Bump(0f, cy, bw, tall, Corner.continuous(radius), p.housingHeight)
        }
        is Housing.Square -> {
          val side = housing.side
          val cx = w / 2f - 3.6f - side / 2f
          val cy = h / 2f - 3.6f - side / 2f
          val d = 0.41f * side
          val q = 0.225f * side
          parts += lens(cx + q, cy + q, top, d, 1f)
          parts += lens(cx + q, cy - q, top, d, 1f)
          parts += lens(cx - q, cy, top, d, 1f)
          parts += flash(cx - q, cy + 0.3f * side, top, 5.6f)
          parts += Block.onBack(PartKind.CAMERA, cx - q, cy - 0.3f * side, top, 5.0f, 0.08f, 0.3f)
          Bump(cx, cy, side, side, Corner.continuous(0.27f * side), p.housingHeight)
        }
        is Housing.Pill -> {
          val bw = housing.w
          val bh = housing.h
          val cx = w / 2f - 5.2f - bw / 2f
          val cy = h / 2f - 5.2f - bh / 2f
          val d = bw - 2.6f
          val dy = (bh - bw) / 2f
          parts += lens(cx, cy + dy, top, d, 0.8f)
          parts += lens(cx, cy - dy, top, d, 0.8f)
          parts += flash(cx - bw / 2f - 7f, cy, back, 5.6f)
          Bump(cx, cy, bw, bh, Corner.round(bw / 2f), p.housingHeight)
        }
        is Housing.Single -> {
          val d = housing.d
          val cx = w / 2f - 5.5f - d / 2f
          val cy = h / 2f - 5.5f - d / 2f
          parts += Block.onBack(PartKind.CAMERA, cx, cy, top, d - 2.6f, 0.1f, 0.3f)
          parts += flash(cx - d / 2f - 5.5f, cy, back, 4.6f)
          Bump(cx, cy, d, d, Corner.round(d / 2f), p.housingHeight)
        }
      }
    return bump to parts
  }

  private fun iphone(p: Phone): Body {
    val (w, h, t) = p.size
    val rounded = p.screenRadius > 0f
    var screen =
      Screen(
        Display.MAIN,
        Face.FRONT,
        p.px,
        p.ppi,
        shape = if (rounded) Shape.ROUNDED else Shape.RECTANGLE,
        cornerRadius = p.screenRadius,
        publishedDiagonal = p.inches,
      )
    val top = screen.height / 2f
    // The island where iOS reports it for the type; a notch keeps the model's own.
    screen =
      screen.copy(
        cutout =
          when (p.cutout) {
            null -> null
            CutoutKind.ISLAND ->
              measuredIsland(p.id, p.ppi)
                ?: Cutout(CutoutKind.ISLAND, 0f, top - 1.8f - 3.1f, 20.9f, 6.2f)
            else -> Cutout(p.cutout, 0f, top - 2.7f, 26f, 5.4f)
          },
      )
    val bezel = min((w - screen.width) / 2f, (h - screen.height) / 2f)
    val (bump, extras) = iphoneCameras(p)
    // Keys stand 0.35 mm proud; the Camera Control is a sapphire strip flush with the band.
    fun side(name: String, side: Side, fromTop: Float, length: Float) =
      Button(name, side, h / 2f - fromTop, length, 0.35f, 2.6f)
    val buttons =
      mutableListOf(
        side(if (p.action) "action" else "ring-silent", Side.LEFT, 30.5f, 6.4f),
        side("volume-up", Side.LEFT, 44f, 10.5f),
        side("volume-down", Side.LEFT, 57.5f, 10.5f),
        side("side", Side.RIGHT, 48f, 17.5f),
      )
    if (p.cameraControl) {
      buttons += side("camera-control", Side.RIGHT, h - 51f, 14.5f).copy(depth = 0.06f)
    }
    return Body.of(
      p.id,
      p.name,
      Platform.IOS,
      FormFactor.PHONE,
      APPLE,
      true,
      floatArrayOf(w, h, t),
      // A square-cornered screen (the SE's) sits in a body with plain round corners.
      if (rounded) Corner.continuous(p.screenRadius + bezel) else Corner.round(9f),
      min(p.edge, t / 2f - 1.4f),
      listOf(screen),
      bump = bump,
      buttons = buttons,
      extras = extras,
      finish = p.finish,
    )
  }

  // --- Pixel ---

  /** A Pixel phone: Google's published size and display, its camera visor and its colors. */
  class Pixel(
    val id: String,
    val name: String,
    val size: FloatArray,
    val px: Pair<Int, Int>,
    val ppi: Float,
    val inches: Float,
    /** A pill that floats clear of the sides (Pixel 9), else a bar into the band (Pixel 8). */
    val island: Boolean,
    val lenses: Int,
    val colors: List<Colorway>,
  )

  /**
   * The ids are the SDK's hardware profile names (`hw.device.name` in an AVD made for the device).
   */
  val PIXELS: List<Pixel> =
    listOf(
      Pixel(
        "pixel_9",
        "Pixel 9",
        floatArrayOf(72f, 152.8f, 8.5f),
        1080 to 2424,
        422f,
        6.3f,
        true,
        2,
        Colors.PIXEL_9,
      ),
      Pixel(
        "pixel_9_pro",
        "Pixel 9 Pro",
        floatArrayOf(72f, 152.8f, 8.5f),
        1280 to 2856,
        495f,
        6.3f,
        true,
        3,
        Colors.PIXEL_9_PRO,
      ),
      Pixel(
        "pixel_9_pro_xl",
        "Pixel 9 Pro XL",
        floatArrayOf(76.6f, 162.8f, 8.5f),
        1344 to 2992,
        486f,
        6.8f,
        true,
        3,
        Colors.PIXEL_9_PRO_XL,
      ),
      Pixel(
        "pixel_8",
        "Pixel 8",
        floatArrayOf(70.8f, 150.5f, 8.9f),
        1080 to 2400,
        428f,
        6.2f,
        false,
        2,
        Colors.PIXEL_8,
      ),
      Pixel(
        "pixel_8_pro",
        "Pixel 8 Pro",
        floatArrayOf(76.5f, 162.6f, 8.8f),
        1344 to 2992,
        489f,
        6.7f,
        false,
        3,
        Colors.PIXEL_8_PRO,
      ),
    )

  /**
   * The Pixel camera visor across the back of a phone [w] wide whose back is at [back] (z), its
   * centre line at [cy]. A visor ([island], Pixel 9) is a pill of the band's metal floating clear
   * of the sides; a bar (Pixel 8) runs into the band on both sides. It stands [height] proud with a
   * polished rim round a satin top; one black glass window holds the lenses, each in a dark
   * machined ring, and the flash, the mic and (with three lenses) the temperature sensor sit beside
   * it.
   */
  fun pixelVisor(
    w: Float,
    cy: Float,
    back: Float,
    island: Boolean,
    lenses: Int,
    height: Float,
  ): Pair<Bump, List<Block>> {
    val bw = if (island) w - 15f else w - 1.2f
    val bh = if (island) 19f else 18f
    val n = max(lenses, 1).toFloat()
    val top = back - height
    fun outline(inset: Float) =
      if (island) Corner.round(bh / 2f - inset) else Corner.round(max(3f - inset, 0.6f))
    fun layer(kind: PartKind, inset: Float, proud: Float, bevel: Float) =
      Block(
        kind,
        0f,
        cy,
        top + (0.2f - proud) / 2f,
        bw - 2f * inset,
        bh - 2f * inset,
        proud + 0.2f,
        outline(inset),
        bevel,
      )
    val parts =
      mutableListOf(
        layer(PartKind.POLISH, 0.35f, 0.22f, 0.2f),
        layer(PartKind.SATIN, 1.15f, 0.27f, 0.06f),
      )
    val face = top - 0.27f
    // The black glass window, its round ends on the first and last lens.
    val gh = bh - 5f
    val ring = gh - 1.8f
    val pitch = gh - 0.4f
    val gw = gh + (n - 1f) * pitch
    val margin = if (island) (bh - gh) / 2f else 4f
    val gx = bw / 2f - margin - gw / 2f
    parts +=
      Block(
        PartKind.LENS,
        gx,
        cy,
        face + (0.2f - 0.12f) / 2f,
        gw,
        gh,
        0.32f,
        Corner.round(gh / 2f),
        0.08f,
      )
    val glass = face - 0.12f
    for (i in 0 until max(lenses, 1)) {
      val x = gx + gw / 2f - gh / 2f - i * pitch
      parts += Block.onBack(PartKind.LENS_RING, x, cy, glass, ring, 0.3f, 0.2f)
      parts += Block.onBack(PartKind.CAMERA, x, cy, glass - 0.3f, ring - 1.7f, 0.06f, 0.2f)
    }
    // The flash, the mic and the sensor on the metal between the window and the visor's far end.
    val left = -bw / 2f + max(margin, bh / 2f - 2f)
    val right = gx - gw / 2f - 1f
    val fx = (left + right) / 2f
    if (lenses >= 3) {
      parts += flash(fx, cy + 2.8f, face, 4.4f)
      parts += Block.onBack(PartKind.TRIM, fx, cy - 2f, face, 2.4f, 0.04f, 0.2f)
      parts += Block.onBack(PartKind.TRIM, fx, cy - 5f, face, 1.1f, 0.04f, 0.2f)
    } else {
      parts += flash(fx - 2.2f, cy, face, 4.6f)
      parts += Block.onBack(PartKind.TRIM, fx + 2.6f, cy, face, 1.2f, 0.04f, 0.2f)
    }
    return Bump(0f, cy, bw, bh, outline(0f), height) to parts
  }

  /** A Pixel phone's front: the screen under flat cover glass, its punch hole near the top. */
  private fun pixelScreen(
    px: Pair<Int, Int>,
    ppi: Float,
    inches: Float?,
    shape: Shape,
    radius: Float,
  ): Screen {
    val s =
      Screen(
        Display.MAIN,
        Face.FRONT,
        px,
        ppi,
        shape = shape,
        cornerRadius = radius,
        publishedDiagonal = inches,
      )
    return s.copy(cutout = Cutout(CutoutKind.PUNCH_HOLE, 0f, s.height / 2f - 4.4f, 3.7f, 3.7f))
  }

  private fun pixel(p: Pixel): Body {
    val (w, h, t) = p.size
    val screen = pixelScreen(p.px, p.ppi, p.inches, Shape.ROUNDED, 8.6f)
    val bezel = min((w - screen.width) / 2f, (h - screen.height) / 2f)
    // The visor's top edge about 10 mm below the top.
    val (bump, extras) =
      pixelVisor(w, h / 2f - 19.5f, -t / 2f, p.island, p.lenses, if (p.island) 2.8f else 2.6f)
    // Power above volume on the right side.
    fun key(name: String, fromTop: Float, length: Float) =
      Button(name, Side.RIGHT, h / 2f - fromTop, length, 0.5f, 2.6f)
    return Body.of(
      p.id,
      p.name,
      Platform.ANDROID,
      FormFactor.PHONE,
      PIXEL,
      true,
      floatArrayOf(w, h, t),
      Corner.continuous(screen.cornerRadius + bezel),
      1.5f,
      listOf(screen),
      bump = bump,
      buttons = listOf(key("power", 42f, 11f), key("volume", 66f, 23f)),
      extras = extras,
      finish = p.colors[0].finish,
    )
  }

  // --- iPad ---

  class Tablet(
    val id: String,
    val aliases: List<String>,
    val name: String,
    val size: FloatArray,
    val px: Pair<Int, Int>,
    val ppi: Float,
    val inches: Float,
    /** Camera bump width, height and how proud (a round bump when square). */
    val bump: FloatArray,
    /** The volume keys sit on the top edge beside the top button (else on the right side). */
    val volumeOnTop: Boolean,
    /** A True Tone flash beside the lens (iPad mini). */
    val flash: Boolean,
    val colors: List<Colorway>,
  )

  val IPADS: List<Tablet> =
    listOf(
      Tablet(
        "iPad-Pro-11-inch-M4",
        listOf("iPad-Pro-11-inch-M4-8GB", "iPad-Pro-11-inch-M4-16GB"),
        "iPad Pro 11-inch (M4)",
        floatArrayOf(177.5f, 249.7f, 5.3f),
        1668 to 2420,
        264f,
        11f,
        floatArrayOf(18.5f, 30f, 1.1f),
        false,
        false,
        Colors.IPAD_PRO,
      ),
      Tablet(
        "iPad-Pro-13-inch-M4",
        listOf("iPad-Pro-13-inch-M4-8GB", "iPad-Pro-13-inch-M4-16GB"),
        "iPad Pro 13-inch (M4)",
        floatArrayOf(215.5f, 281.6f, 5.1f),
        2064 to 2752,
        264f,
        13f,
        floatArrayOf(18.5f, 30f, 1.1f),
        false,
        false,
        Colors.IPAD_PRO_13,
      ),
      Tablet(
        "iPad-Air-11-inch-M3",
        listOf("iPad-Air-11-inch-M2"),
        "iPad Air 11-inch (M3)",
        floatArrayOf(178.5f, 247.6f, 6.1f),
        1640 to 2360,
        264f,
        11f,
        floatArrayOf(9f, 9f, 0.8f),
        true,
        false,
        Colors.IPAD_AIR_11,
      ),
      Tablet(
        "iPad-Air-13-inch-M3",
        listOf("iPad-Air-13-inch-M2"),
        "iPad Air 13-inch (M3)",
        floatArrayOf(214.9f, 280.6f, 6.1f),
        2048 to 2732,
        264f,
        13f,
        floatArrayOf(9f, 9f, 0.8f),
        true,
        false,
        Colors.IPAD_AIR_13,
      ),
      Tablet(
        "iPad-mini-A17-Pro",
        emptyList(),
        "iPad mini (A17 Pro)",
        floatArrayOf(134.8f, 195.4f, 6.3f),
        1488 to 2266,
        326f,
        8.3f,
        floatArrayOf(9.5f, 9.5f, 0.8f),
        true,
        true,
        Colors.IPAD_MINI,
      ),
      Tablet(
        "iPad-A16",
        emptyList(),
        "iPad (A16)",
        floatArrayOf(179.5f, 248.6f, 7.0f),
        1640 to 2360,
        264f,
        11f,
        floatArrayOf(9f, 9f, 0.8f),
        true,
        false,
        Colors.IPAD_A16,
      ),
    )

  private fun ipad(p: Tablet): Body {
    val (w, h, t) = p.size
    val screen =
      Screen(
        Display.MAIN,
        Face.FRONT,
        p.px,
        p.ppi,
        shape = Shape.ROUNDED,
        cornerRadius = 3.5f,
        publishedDiagonal = p.inches,
      )
    val bezel = min((w - screen.width) / 2f, (h - screen.height) / 2f)
    val (bw, bh, height) = p.bump
    val round = kotlin.math.abs(bw - bh) < 0.01f
    val bump =
      Bump(
        w / 2f - 6f - bw / 2f,
        h / 2f - 6f - bh / 2f,
        bw,
        bh,
        if (round) Corner.round(bw / 2f) else Corner.continuous(5.6f),
        height,
      )
    // One lens in a round bump, its glass in a dark machined ring, the microphone beside it (and
    // the
    // mini's flash below it); the Pro's island holds the wide lens, the LiDAR scanner in its ring,
    // the flash, the ambient light sensor and a microphone.
    val back = -t / 2f
    val top = -t / 2f - height
    val cx = bump.centerX
    val cy = bump.centerY
    val extras = mutableListOf<Block>()
    if (round) {
      extras += Block.onBack(PartKind.LENS_RING, cx, cy, top, bw - 1.4f, 0.12f, 0.3f)
      extras += Block.onBack(PartKind.CAMERA, cx, cy, top - 0.12f, bw - 3.2f, 0.06f, 0.2f)
      extras += Block.onBack(PartKind.TRIM, cx - bw / 2f - 3f, cy, back, 1.2f, 0.04f, 0.2f)
      if (p.flash) extras += flash(cx, cy - bw / 2f - 4.2f, back, 3.6f)
    } else {
      extras += lens(cx, cy + bh / 2f - bw / 2f, top, bw - 5f, 0.7f)
      extras += Block.onBack(PartKind.LENS_RING, cx, cy - 4.5f, top, 6.6f, 0.12f, 0.3f)
      extras += Block.onBack(PartKind.CAMERA, cx, cy - 4.5f, top - 0.12f, 5f, 0.06f, 0.2f)
      extras += flash(cx, cy - bh / 2f + 5.5f, top, 4.6f)
      extras += Block.onBack(PartKind.TRIM, cx - bw / 2f + 2.6f, cy - 4.5f, top, 1.5f, 0.04f, 0.2f)
      extras +=
        Block.onBack(PartKind.TRIM, cx + bw / 2f - 2.4f, cy - bh / 2f + 5.5f, top, 1f, 0.04f, 0.2f)
      // The Smart Connector's three contacts down the back's far long edge.
      for (dy in listOf(-5f, 0f, 5f)) {
        extras += Block.onBack(PartKind.POLISH, -w / 2f + 9f, dy, back, 1.8f, 0.06f, 0.2f)
      }
    }
    // Along the bottom edge: the USB-C port between two speaker grilles.
    fun edge(x: Float, len: Float, across: Float) =
      Block(PartKind.TRIM, x, -h / 2f + 0.2f, 0f, len, 0.8f, across, Corner.round(0.3f), 0.05f)
    extras +=
      listOf(edge(0f, 8.4f, 2.4f), edge(-w / 2f + 30f, 24f, 1f), edge(w / 2f - 30f, 24f, 1f))
    fun key(name: String, side: Side, at: Float, length: Float) =
      Button(name, side, at, length, 0.35f, 2.2f)
    val buttons = mutableListOf(key("top", Side.TOP, w / 2f - 22f, 15f))
    if (p.volumeOnTop) {
      buttons += key("volume-up", Side.TOP, -w / 2f + 48f, 12f)
      buttons += key("volume-down", Side.TOP, -w / 2f + 32f, 12f)
    } else {
      buttons += key("volume-up", Side.RIGHT, h / 2f - 30f, 12f)
      buttons += key("volume-down", Side.RIGHT, h / 2f - 46f, 12f)
    }
    return Body.of(
      p.id,
      p.name,
      Platform.IOS,
      FormFactor.TABLET,
      APPLE,
      true,
      floatArrayOf(w, h, t),
      Corner.continuous(screen.cornerRadius + bezel),
      1f,
      listOf(screen),
      bump = bump,
      buttons = buttons,
      extras = extras,
      finish = p.colors[0].finish,
      aliases = p.aliases,
    )
  }

  /**
   * The Pixel Tablet, landscape as it docks: 258 x 169 x 8.1 mm round a 10.95 inch 2560x1600
   * display at 276 ppi, with one camera in the back's top corner.
   */
  private fun pixelTablet(): Body {
    val w = 258f
    val h = 169f
    val t = 8.1f
    val screen =
      Screen(
        Display.MAIN,
        Face.FRONT,
        2560 to 1600,
        276f,
        shape = Shape.ROUNDED,
        cornerRadius = 6f,
        publishedDiagonal = 10.95f,
      )
    val bezel = min((w - screen.width) / 2f, (h - screen.height) / 2f)
    val cx = w / 2f - 13f
    val cy = h / 2f - 13f
    fun key(name: String, side: Side, at: Float, length: Float) =
      Button(name, side, at, length, 0.4f, 2.6f)
    return Body.of(
      "pixel_tablet",
      "Pixel Tablet",
      Platform.ANDROID,
      FormFactor.TABLET,
      PIXEL_TABLET,
      true,
      floatArrayOf(w, h, t),
      Corner.continuous(screen.cornerRadius + bezel),
      2.4f,
      listOf(screen),
      bump = Bump(cx, cy, 10f, 10f, Corner.round(5f), 0.5f),
      buttons =
        listOf(
          key("power", Side.TOP, -w / 2f + 24f, 16f),
          key("volume", Side.LEFT, h / 2f - 32f, 26f),
        ),
      extras = tabletBack(cx, cy, h, t),
      // Porcelain: a matte nano-ceramic coated aluminum shell.
      finish = Colors.PIXEL_TABLET[0].finish,
    )
  }

  /**
   * What sits on the Pixel Tablet's back: the camera, its lens in a dark machined ring on a low
   * boss, and the four pogo pins of the dock's connector in a dark slot near the bottom edge.
   */
  private fun tabletBack(cx: Float, cy: Float, h: Float, t: Float): List<Block> {
    val back = -t / 2f
    val top = -t / 2f - 0.5f
    val parts =
      mutableListOf(
        Block.onBack(PartKind.LENS_RING, cx, cy, top, 7.6f, 0.2f, 0.2f),
        Block.onBack(PartKind.CAMERA, cx, cy, top - 0.2f, 5.4f, 0.06f, 0.2f),
      )
    val y = -h / 2f + 20f
    parts += Block(PartKind.TRIM, 0f, y, back - 0.02f, 17f, 4.2f, 0.24f, Corner.round(2.1f), 0.04f)
    for (i in 0 until 4) {
      parts += Block.onBack(PartKind.POLISH, -5.4f + 3.6f * i, y, back - 0.1f, 2f, 0.1f, 0.2f)
    }
    return parts
  }

  // --- Foldables ---

  /**
   * How a foldable's hinge runs: the fold top to bottom ([vertical], a book) or across (a flip),
   * the angles it turns through, and the width of the hinge between two real screens in pixels of
   * the unfolded display (0 for one flexible screen).
   */
  data class HingeSpec(
    val vertical: Boolean = true,
    val min: Float = 0f,
    val max: Float = HingeAxis.FLAT,
    val gapPx: Int = 0,
  ) {
    /** The hinge's axis and the gap between the screens' halves, for a body [t] thick. */
    fun axis(t: Float, inner: Screen): Pair<HingeAxis, Float> {
      val axis = HingeAxis(vertical, 0f, min, max, t / 2f, -t / 2f)
      val gap = gapPx * MM_PER_INCH / inner.ppi
      // A hinge wider than a quarter of the screen is a bad description, not a device.
      return axis to min(gap, (if (vertical) inner.width else inner.height) / 4f)
    }
  }

  /**
   * A two-panel body folding about a hinge through its centre, the inner screen across both on the
   * front, the outer screen (if any) on the back: of panel 0 for a book, of the lid (panel 1, on
   * top) for a flip.
   */
  private fun book(
    id: String,
    name: String,
    platform: Platform,
    note: String,
    published: Boolean,
    size: FloatArray,
    corner: Corner,
    bevel: Float,
    inner: Screen,
    outer: Screen?,
    hinge: HingeSpec,
  ): Body {
    val (w, h, t) = size
    val hc = bevel + MeshBuilder.MIN_RADIUS
    val r = corner.radius
    val panels =
      if (hinge.vertical) {
        val half = w / 2f
        listOf(
          Panel(-half / 2f, 0f, half, h, listOf(hc, r, r, hc)),
          Panel(half / 2f, 0f, half, h, listOf(r, hc, hc, r)),
        )
      } else {
        val half = h / 2f
        listOf(
          Panel(0f, -half / 2f, w, half, listOf(hc, hc, r, r)),
          Panel(0f, half / 2f, w, half, listOf(r, r, hc, hc)),
        )
      }
    val (axis, gap) = hinge.axis(t, inner)
    return Body.of(
      id,
      name,
      platform,
      FormFactor.FOLDABLE,
      note,
      published,
      size,
      corner,
      bevel,
      listOfNotNull(inner, outer),
      fold = FoldBody(panels, axis, gap),
    )
  }

  private fun pixelFold(): Body {
    val w = 158.7f
    val h = 139.7f
    val t = 5.8f
    val inner =
      Screen(
        Display.INNER,
        Face.FRONT,
        2208 to 1840,
        380f,
        shape = Shape.RECTANGLE,
        cornerRadius = 3.5f,
        publishedDiagonal = 7.6f,
      )
    var outer =
      Screen(
        Display.OUTER,
        Face.BACK,
        1080 to 2092,
        408f,
        -w / 4f,
        0f,
        Shape.ROUNDED,
        5.5f,
        publishedDiagonal = 5.8f,
      )
    outer =
      outer.copy(cutout = Cutout(CutoutKind.PUNCH_HOLE, 0f, outer.height / 2f - 4f, 3.2f, 3.2f))
    val b =
      book(
        "pixel_fold",
        "Pixel Fold",
        Platform.ANDROID,
        PIXEL_FOLD,
        true,
        floatArrayOf(w, h, t),
        Corner(9f, 2f),
        0.7f,
        inner,
        outer,
        HingeSpec(),
      )
    // The camera bar across the top of the other panel's back: a visor that floats clear of the
    // panel's edges, three lenses under one cover glass.
    val (bump, extras) = pixelVisor(w / 2f + 3f, h / 2f - 15.5f, -t / 2f, true, 3, 2.4f)
    fun key(name: String, at: Float, length: Float) =
      Button(name, Side.RIGHT, at, length, 0.4f, 2.4f)
    return b.copy(
      bump = bump.copy(centerX = w / 4f),
      extras = extras.map { it.copy(centerX = it.centerX + w / 4f) },
      buttons = listOf(key("power", h / 2f - 28f, 12f), key("volume", h / 2f - 52f, 21f)),
      // Porcelain: matte glass in a polished band.
      finish = Colors.PIXEL_FOLD[0].finish,
    )
  }

  /**
   * The Pixel 9 Pro Fold: 150.2 x 155.2 x 5.1 mm unfolded round its 8.0 inch 2076x2152 inner
   * display at 373 ppi, the 6.3 inch 1080x2424 outer display at 422 ppi on the back of one half,
   * and the camera block in the other half's top corner.
   */
  private fun pixel9ProFold(): Body {
    val w = 150.2f
    val h = 155.2f
    val t = 5.1f
    var inner =
      Screen(
        Display.INNER,
        Face.FRONT,
        2076 to 2152,
        373f,
        shape = Shape.RECTANGLE,
        cornerRadius = 4f,
        publishedDiagonal = 8f,
      )
    inner =
      inner.copy(
        cutout = Cutout(CutoutKind.PUNCH_HOLE, inner.width / 4f, inner.height / 2f - 4f, 3f, 3f),
      )
    var outer =
      Screen(
        Display.OUTER,
        Face.BACK,
        1080 to 2424,
        422f,
        -w / 4f,
        0f,
        Shape.ROUNDED,
        7f,
        publishedDiagonal = 6.3f,
      )
    outer =
      outer.copy(cutout = Cutout(CutoutKind.PUNCH_HOLE, 0f, outer.height / 2f - 4.2f, 3.2f, 3.2f))
    val b =
      book(
        "pixel_9_pro_fold",
        "Pixel 9 Pro Fold",
        Platform.ANDROID,
        PIXEL_9_PRO_FOLD,
        true,
        floatArrayOf(w, h, t),
        Corner.continuous(9f),
        0.8f,
        inner,
        outer,
        HingeSpec(),
      )
    val (bump, extras) = foldCameraBlock(w / 2f - 4.6f, h / 2f - 4.6f, -t / 2f)
    fun key(name: String, at: Float, length: Float) =
      Button(name, Side.RIGHT, at, length, 0.45f, 2.2f)
    return b.copy(
      bump = bump,
      extras = extras,
      buttons = listOf(key("power", h / 2f - 30f, 13f), key("volume", h / 2f - 55f, 22f)),
      finish = Colors.PIXEL_9_PRO_FOLD[0].finish,
    )
  }

  /**
   * The Pixel 9 Pro Fold's camera block, its outer corner at ([cornerX], [cornerY]) as seen from
   * the front (the back's top left), on a back at [back] (z).
   */
  private fun foldCameraBlock(
    cornerX: Float,
    cornerY: Float,
    back: Float,
  ): Pair<Bump, List<Block>> {
    val bw = 30f
    val bh = 24f
    val height = 2.6f
    val cx = cornerX - bw / 2f
    val cy = cornerY - bh / 2f
    val top = back - height
    val radius = 7.5f
    fun layer(kind: PartKind, inset: Float, proud: Float, bevel: Float) =
      Block(
        kind,
        cx,
        cy,
        top + (0.2f - proud) / 2f,
        bw - 2f * inset,
        bh - 2f * inset,
        proud + 0.2f,
        Corner.round(radius - inset),
        bevel,
      )
    val parts =
      mutableListOf(
        layer(PartKind.POLISH, 0.35f, 0.22f, 0.2f),
        layer(PartKind.SATIN, 1.15f, 0.27f, 0.06f),
      )
    val face = top - 0.27f
    // The window over the lenses: two side by side along the top, the telephoto below the outer
    // one.
    val gw = bw - 4.4f
    val gh = bh - 4.4f
    parts +=
      Block(
        PartKind.LENS,
        cx,
        cy,
        face + (0.2f - 0.12f) / 2f,
        gw,
        gh,
        0.32f,
        Corner.round(radius - 2.2f),
        0.08f,
      )
    val glass = face - 0.12f
    val ring = 8.6f
    val dx = gw / 2f - ring / 2f - 1f
    val dy = gh / 2f - ring / 2f - 0.9f
    for ((x, y) in listOf(cx + dx to cy + dy, cx - dx + 2.6f to cy + dy, cx + dx to cy - dy)) {
      parts += Block.onBack(PartKind.LENS_RING, x, y, glass, ring, 0.3f, 0.2f)
      parts += Block.onBack(PartKind.CAMERA, x, y, glass - 0.3f, ring - 1.7f, 0.06f, 0.2f)
    }
    parts += flash(cx - dx + 2f, cy - dy + 0.8f, glass, 4f)
    parts += Block.onBack(PartKind.TRIM, cx - dx + 5.4f, cy - dy - 1.6f, glass, 1.1f, 0.04f, 0.2f)
    return Bump(cx, cy, bw, bh, Corner.round(radius), height) to parts
  }

  /**
   * The two-screen book: two 1350x1800 screens with an 84 px hinge between them, turning to 360.
   */
  private fun surfaceDuo(): Body {
    val w = 186.9f
    val h = 145.2f
    val t = 4.8f
    val inner =
      Screen(
        Display.INNER,
        Face.FRONT,
        2784 to 1800,
        401f,
        shape = Shape.RECTANGLE,
        cornerRadius = 1f,
        publishedDiagonal = 8.1f,
      )
    val b =
      book(
        "surface_duo",
        "Dual-screen (Surface Duo-style)",
        Platform.ANDROID,
        SURFACE_DUO,
        true,
        floatArrayOf(w, h, t),
        Corner(6f, 2f),
        0.6f,
        inner,
        null,
        HingeSpec(true, 0f, 360f, 84),
      )
    fun key(name: String, at: Float, length: Float) =
      Button(name, Side.RIGHT, at, length, 0.35f, 2f)
    // The USB-C port in the right half's bottom edge, and its one camera in the right half's top
    // bezel on the inside, a lens in a dark ring.
    fun camera(kind: PartKind, d: Float, proud: Float) =
      Block(
        kind,
        w / 2f - 12f,
        h / 2f - 7.5f,
        t / 2f + (proud - 0.2f) / 2f,
        d,
        d,
        proud + 0.2f,
        Corner.round(d / 2f),
        0.05f,
      )
    return b.copy(
      buttons = listOf(key("power", h / 2f - 30f, 12f), key("volume", h / 2f - 52f, 20f)),
      extras =
        listOf(
          Block(
            PartKind.TRIM,
            w / 4f,
            -h / 2f + 0.2f,
            0f,
            8.4f,
            0.8f,
            2.2f,
            Corner.round(0.3f),
            0.05f,
          ),
          camera(PartKind.LENS_RING, 3.6f, 0.06f),
          camera(PartKind.CAMERA, 2.4f, 0.1f),
        ),
      // Glacier: white glass on both outer faces.
      finish = Colors.SURFACE_DUO[0].finish,
    )
  }

  /** A generic book fold round an inner screen and an optional outer one, both at [ppi]. */
  private fun genericBook(
    id: String,
    name: String,
    platform: Platform,
    note: String,
    inner: Pair<Int, Int>,
    outer: Pair<Int, Int>?,
    ppi: Float,
    shape: Shape,
    hinge: HingeSpec,
    exponent: Float,
  ): Body {
    val side = 2.5f
    val top = 3f
    val t = 5.6f
    val bevel = 1f
    val innerScreen =
      Screen(
        Display.INNER,
        Face.FRONT,
        inner,
        ppi,
        shape = shape,
        cornerRadius = if (shape == Shape.ROUNDED) 4f else 0f,
      )
    val iw = innerScreen.width
    val ih = innerScreen.height
    fun outerScreen(cx: Float, cy: Float) = outer?.let {
      Screen(Display.OUTER, Face.BACK, it, ppi, cx, cy, Shape.ROUNDED, 4f)
    }
    val outerSize = outerScreen(0f, 0f)?.let { it.width to it.height }
    val corner = Corner(7f, exponent)
    fun key(name: String, s: Side, at: Float, length: Float) =
      Button(name, s, at, length, 0.4f, 2.4f)
    if (!hinge.vertical) {
      // A flip: the screen's top half is the lid, with the cover screen and the camera on its back.
      val panel = outerSize?.let { max(ih / 2f + top, it.second + 2f * top) } ?: (ih / 2f + top)
      val w = max(iw, outerSize?.first ?: 0f) + 2f * side
      val h = 2f * panel
      val row = panel - top - (outerSize?.second ?: 12f) / 2f
      val o = outerScreen(-w / 2f + side + (outerSize?.first ?: 0f) / 2f, row)
      val b =
        book(
          id,
          name,
          platform,
          note,
          false,
          floatArrayOf(w, h, t),
          corner,
          bevel,
          innerScreen,
          o,
          hinge,
        )
      val free = w - 2f * side - (outerSize?.let { it.first + 2f } ?: 0f)
      val bump =
        if (free >= 8f) {
          val width = min(free, 22f)
          Bump(w / 2f - side - width / 2f, row, width, 12f, Corner(4f, 2f), 1.2f)
        } else null
      return b.copy(
        bump = bump,
        buttons =
          fitting(
            listOf(
              key("power", Side.RIGHT, 0.3f * h, 12f),
              key("volume", Side.RIGHT, 0.1f * h, 20f),
            ),
            w,
            h,
            corner,
          ),
      )
    }
    val panel = outerSize?.let { max(iw / 2f + side, it.first + 2f * side) } ?: (iw / 2f + side)
    val h = max(ih, outerSize?.second ?: 0f) + 2f * top
    val b =
      book(
        id,
        name,
        platform,
        note,
        false,
        floatArrayOf(2f * panel, h, t),
        corner,
        bevel,
        innerScreen,
        outerScreen(-panel / 2f, 0f),
        hinge,
      )
    val bump =
      if (panel - 10f >= 4f && h >= 24f)
        Bump(panel / 2f, h / 2f - 10f, panel - 10f, 12f, Corner(6f, 2f), 1.6f)
      else null
    return b.copy(
      bump = bump,
      buttons =
        fitting(
          listOf(
            key("power", Side.RIGHT, h / 2f - 0.2f * h, 12f),
            key("volume", Side.RIGHT, h / 2f - 0.4f * h, 20f),
          ),
          2f * panel,
          h,
          corner,
        ),
    )
  }

  /** The keys that fit on the straight of their side, clear of the corners. */
  private fun fitting(keys: List<Button>, w: Float, h: Float, corner: Corner): List<Button> =
    keys.filter {
      val half = if (it.side == Side.LEFT || it.side == Side.RIGHT) h / 2f else w / 2f
      val straight = half - min(corner.radius, min(w, h) / 2f)
      kotlin.math.abs(it.at) + it.length / 2f <= straight
    }

  private fun iphoneDuo(): Body {
    // The inner screen as the simulator stores it is 2007x2853, a landscape panel stored portrait;
    // the body carries it the way it lies unfolded, 2853x2007. One panel across the hinge.
    val b =
      genericBook(
        "iPhone-Duo",
        "iPhone Duo",
        Platform.IOS,
        IPHONE_DUO,
        2853 to 2007,
        1398 to 2034,
        460f,
        Shape.ROUNDED,
        HingeSpec(),
        3f,
      )
    val (bump, extras) = duoPlateau(b.width / 2f, b.height, b.depth)
    return b.copy(bump = bump, extras = extras, finish = Colors.IPHONE_DUO[0].finish)
  }

  /**
   * The iPhone Duo's camera plateau, as an iPhone 17 Pro's: across the top of the back of the half
   * without the cover screen, three lenses toward the outer edge, the flash and the LiDAR window at
   * the hinge end.
   */
  private fun duoPlateau(panel: Float, h: Float, t: Float): Pair<Bump, List<Block>> {
    val tall = 26f
    val height = 1.8f
    val margin = 3.2f
    val bw = panel - 2f * margin
    val cx = panel / 2f
    val cy = h / 2f - margin - tall / 2f
    val top = -t / 2f - height
    val d = 0.41f * tall
    val x = cx + bw / 2f - 0.29f * tall
    val dy = 0.24f * tall
    val parts = mutableListOf<Block>()
    parts += lens(x, cy + dy, top, d, 1f)
    parts += lens(x, cy - dy, top, d, 1f)
    parts += lens(x - 0.445f * tall, cy, top, d, 1f)
    val near = cx - bw / 2f + 0.26f * tall
    parts += flash(near, cy + dy, top, 5.2f)
    parts += Block.onBack(PartKind.CAMERA, near, cy - dy, top, 4.6f, 0.08f, 0.3f)
    return Bump(cx, cy, bw, tall, Corner.continuous(6f), height) to parts
  }

  // --- Generic bodies ---

  /** A generic body's key: everything it is built from. */
  fun genericId(
    platform: Platform,
    ff: FormFactor,
    w: Int,
    h: Int,
    ppi: Float,
    shape: Shape,
    folded: Pair<Int, Int>?,
    hinge: HingeSpec,
  ): String {
    val p = if (platform == Platform.ANDROID) "android" else "ios"
    val dpi = if (ppi == ppi.toInt().toFloat()) "${ppi.toInt()}dpi" else "${ppi}dpi"
    val f = folded?.let { "-folded-${it.first}x${it.second}" } ?: ""
    val hg =
      if (hinge == HingeSpec()) ""
      else
        "-${if (hinge.vertical) "vertical" else "horizontal"}-hinge-${hinge.min}-${hinge.max}-gap${hinge.gapPx}"
    return "$p-${ff.name.lowercase()}-${w}x$h-$dpi-${shape.name.lowercase()}$f$hg"
  }

  /** What a generic body is built from: the screen's pixels at [ppi], and its outline. */
  class Spec(
    val id: String,
    val name: String,
    val platform: Platform,
    val formFactor: FormFactor,
    val px: Pair<Int, Int>,
    val ppi: Float,
    val shape: Shape,
  ) {
    /**
     * The main screen on the front face, centred: a round screen's corners are its radius, a
     * rounded one's [radius], a rectangle's square.
     */
    fun screen(radius: Float): Screen {
      val s = Screen(Display.MAIN, Face.FRONT, px, ppi, shape = shape)
      return s.copy(
        cornerRadius =
          when (shape) {
            Shape.ROUND -> min(s.width, s.height) / 2f
            Shape.ROUNDED -> radius
            Shape.RECTANGLE -> 0f
          },
      )
    }
  }

  /**
   * A body for a screen with no published dimensions: the screen at [ppi] inside generic bezels.
   */
  fun generic(
    platform: Platform,
    ff: FormFactor,
    w: Int,
    h: Int,
    ppi: Float,
    shape: Shape,
    folded: Pair<Int, Int>?,
    hinge: HingeSpec,
  ): Body {
    val id = genericId(platform, ff, w, h, ppi, shape, folded, hinge)
    val label = if (platform == Platform.ANDROID) "Android" else "iOS"
    val name = "Generic $label ${ff.name.lowercase()} (${w}x$h)"
    val spec = Spec(id, name, platform, ff, w to h, ppi, shape)
    return when (ff) {
      FormFactor.FOLDABLE ->
        genericBook(id, name, platform, GENERIC, w to h, folded, ppi, shape, hinge, 2f)
      FormFactor.PHONE,
      FormFactor.TABLET -> genericSlab(spec)
      FormFactor.WATCH -> Watches.generic(spec)
      FormFactor.TV -> Tvs.generic(spec)
      FormFactor.CAR -> Tvs.headUnit(spec)
    }
  }

  /**
   * A generic phone or tablet: the screen under cover glass in thin, even bezels, a camera bar (a
   * tablet: one lens) and two keys.
   */
  private fun genericSlab(g: Spec): Body {
    val tablet = g.formFactor == FormFactor.TABLET
    val bezel = if (tablet) 8.5f else 3f
    val t = if (tablet) 6.5f else 8.4f
    val radius = if (tablet) 5f else 7.5f
    val bevel = if (tablet) 1.2f else 1.4f
    val screen = g.screen(radius)
    val sw = screen.width
    val sh = screen.height
    val size: FloatArray
    val corner: Corner
    if (g.shape == Shape.ROUND) {
      val d = max(sw, sh) + 2f * bezel
      size = floatArrayOf(d, d, t)
      corner = Corner.round(d / 2f)
    } else {
      // Continuous corners round a rounded screen; a square-cornered one keeps plain ones.
      corner =
        if (g.shape == Shape.ROUNDED) Corner.continuous(radius + bezel)
        else Corner.round(2f + bezel)
      size = floatArrayOf(sw + 2f * bezel, sh + 2f * bezel, t)
    }
    val (w, h, _) = size
    fun key(name: String, side: Side, at: Float, length: Float) =
      Button(name, side, at, length, 0.4f, 2.5f)
    var bump: Bump?
    var extras: List<Block>
    val keys: List<Button>
    if (tablet) {
      val cx = w / 2f - 12f
      val cy = h / 2f - 12f
      bump = Bump(cx, cy, 11f, 11f, Corner.round(5.5f), 0.6f)
      keys =
        listOf(
          key("power", Side.TOP, -w / 2f + 30f, 14f),
          key("volume", Side.TOP, w / 2f - 40f, 25f),
        )
      extras = listOf(Block.onBack(PartKind.CAMERA, cx, cy, -t / 2f - 0.6f, 8.2f, 0.1f, 0.3f))
    } else {
      keys =
        listOf(
          key("power", Side.RIGHT, 0.21f * h, 10.5f),
          key("volume", Side.RIGHT, 0.05f * h, 21f),
        )
      if (w >= 56f && h >= 90f) {
        // An Android phone wears a Pixel's visor; any other a generic bar.
        val (b, x) =
          if (g.platform == Platform.ANDROID) pixelVisor(w, h / 2f - 19.5f, -t / 2f, true, 2, 2.8f)
          else cameraBar(w, h / 2f - 23.5f, -t / 2f)
        bump = b
        extras = x
      } else {
        val d = (0.3f * min(w, h)).coerceIn(4f, 12f)
        val cx = w / 2f - bezel - d
        val cy = h / 2f - bezel - d
        bump = Bump(cx, cy, d, d, Corner.round(d / 2f), 1f)
        extras = listOf(Block.onBack(PartKind.CAMERA, cx, cy, -t / 2f - 1f, d - 2.2f, 0.1f, 0.3f))
      }
    }
    // A screen too small for the camera leaves it off rather than hang it off the body.
    val b = bump
    if (b.centerX - b.width / 2f < -w / 2f + bevel || b.centerY - b.height / 2f < -h / 2f + bevel) {
      bump = null
      extras = emptyList()
    }
    return Body.of(
      g.id,
      g.name,
      g.platform,
      g.formFactor,
      GENERIC,
      false,
      size,
      corner,
      bevel,
      listOf(screen),
      bump = bump,
      buttons = fitting(keys, w, h, corner),
      extras = extras,
      finish =
        when {
          g.platform == Platform.ANDROID && !tablet -> Colors.PIXEL_9[0].finish
          g.platform == Platform.ANDROID -> Colors.PIXEL_TABLET[1].finish
          else -> Finish.GRAPHITE
        },
    )
  }

  /**
   * A generic camera bar (an Apple generic phone's) across the back of a phone [w] wide whose back
   * is at [back]: the bar, its black cover glass, two lenses under it and a flash beside it.
   */
  private fun cameraBar(w: Float, cy: Float, back: Float): Pair<Bump, List<Block>> {
    val bw = w - 19f
    val bh = 20.5f
    val height = 3f
    val lenses = 2
    val top = back - height
    val d = 11.2f
    val pitch = 13.4f
    val gh = bh - 4.6f
    val gw = bw - 4.6f
    val glass = top - 0.15f
    val parts =
      mutableListOf(
        Block(PartKind.LENS, 0f, cy, top + 0.15f, gw, gh, 0.6f, Corner.round(gh / 2f), 0.1f),
      )
    val first = gw / 2f - gh / 2f - 0.6f
    for (i in 0 until lenses) {
      parts += Block.onBack(PartKind.CAMERA, first - i * pitch, cy, glass, d, 0.08f, 0.2f)
    }
    val free = gw - gh / 2f - 0.6f - (lenses - 1) * pitch - d / 2f
    parts += flash(-gw / 2f + (free / 2f).coerceIn(4f, 9f), cy, glass, 4.6f)
    return Bump(0f, cy, bw, bh, Corner.round(bh / 2f), height) to parts
  }
}
