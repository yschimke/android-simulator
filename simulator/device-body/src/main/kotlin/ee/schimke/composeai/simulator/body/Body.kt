// Ported from simee's crates/sim-core/src/body/mod.rs (MIT, Copyright (c) 2024 Jason Pearson);
// see simulator/device-body/NOTICE.
package ee.schimke.composeai.simulator.body

import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Millimetres per inch. */
const val MM_PER_INCH = 25.4f

/** What kind of device a body is. */
enum class FormFactor {
  PHONE,
  TABLET,
  FOLDABLE,
  WATCH,
  TV,
  CAR,
}

/** Whose device a body is: the maker's platform, for the generic bodies' finishes and cameras. */
enum class Platform {
  ANDROID,
  IOS,
}

/** What a surface of the body is made of: what the scene shades it as. */
enum class Surface {
  /** Anodized aluminum: a satin metal. */
  ALUMINUM,
  /** Polished aluminum or stainless steel: a mirror-bright metal. */
  POLISHED,
  /** Brushed titanium: a darker satin metal. */
  TITANIUM,
  /** Glossy glass over a color (a glass back, the cover glass, a lens). */
  GLASS,
  /** Etched or frosted glass over a color (a matte glass back). */
  MATTE_GLASS,
  /** Ceramic and sapphire: glossy, near white or black. */
  CERAMIC,
  /** Molded plastic or rubber: a TV's back, a key's recess, a watch band. */
  PLASTIC,
  /** Fabric over foam. */
  FABRIC;

  /** How metallic the surface shades, 0 or 1. */
  val metallic: Float
    get() =
      when (this) {
        ALUMINUM,
        POLISHED,
        TITANIUM -> 1f
        else -> 0f
      }

  /** How rough the surface shades, 0 (a mirror) to 1. */
  val roughness: Float
    get() =
      when (this) {
        ALUMINUM -> 0.40f
        POLISHED -> 0.10f
        TITANIUM -> 0.32f
        GLASS -> 0.05f
        MATTE_GLASS -> 0.52f
        CERAMIC -> 0.08f
        PLASTIC -> 0.45f
        FABRIC -> 0.95f
      }
}

/**
 * What a mesh part is, for its material. [GLASS], [SHELL] and [BACK] are a panel's skin, [SCREEN] a
 * display; everything else (keys, crown, camera parts, band, stand) is [DETAIL], told apart by
 * [PartKind].
 */
enum class Role {
  GLASS,
  SHELL,
  BACK,
  SCREEN,
  DETAIL,
}

/** What a mesh part is in detail: the [Role] it reports and what the part really is. */
enum class PartKind(val role: Role) {
  /** The cover glass round a screen (and a back with a screen set into it): black under glass. */
  GLASS(Role.GLASS),
  /** The band round the body's sides. */
  SHELL(Role.SHELL),
  /** The back, where no screen is set into it. */
  BACK(Role.BACK),
  /** A display's glass: its uvs map the device's frame upright. */
  SCREEN(Role.SCREEN),
  /**
   * A screen's cutout (a punch hole, a notch, the Dynamic Island), floating just off the screen.
   */
  CUTOUT(Role.DETAIL),
  /** The camera housing on the back (or a watch's crown guard): the frame's metal. */
  BUMP(Role.DETAIL),
  /** A side key: a pill of the frame's metal. */
  BUTTON(Role.DETAIL),
  /** A watch's crown. */
  CROWN(Role.DETAIL),
  /** The dark gap a key or crown sits in. */
  RECESS(Role.DETAIL),
  /** A camera lens: coated glass over a dark barrel. */
  CAMERA(Role.DETAIL),
  /** A flash or sensor window: a pale diffuser. */
  FLASH(Role.DETAIL),
  /** A polished face of the frame's metal: the bright rim round a Pixel's camera visor. */
  POLISH(Role.DETAIL),
  /** A satin face of the frame's metal: a Pixel's camera visor's top. */
  SATIN(Role.DETAIL),
  /** A lens's machined ring: dark polished metal round a lens. */
  LENS_RING(Role.DETAIL),
  /** Black glass: a camera window, a watch's back crystal. */
  LENS(Role.DETAIL),
  /** Dark matte trim: a speaker slot, a port, a microphone hole, a TV's back housing. */
  TRIM(Role.DETAIL),
  /** A watch band or lug. */
  STRAP(Role.DETAIL),
  /** What a TV stands on. */
  STAND(Role.DETAIL),
}

/**
 * A rounded corner: its [radius] (mm) and the superellipse [exponent] of its curve (2 is a circular
 * arc; higher is squarer, like Apple's continuous corners).
 */
data class Corner(val radius: Float, val exponent: Float = 2f) {
  companion object {
    /** A circular corner of [radius]. */
    fun round(radius: Float): Corner = Corner(radius, 2f)

    /**
     * A continuous ("squircle") corner that reads as a circular one of [radius]: a superellipse
     * quadrant of exponent 3 reaching [CONTINUOUS_REACH] times as far along each edge, so the curve
     * eases into the straight while its middle is as far in from the corner as the circle's.
     */
    fun continuous(radius: Float): Corner = Corner(radius * CONTINUOUS_REACH, 3f)

    /**
     * How much further along its edges a [continuous] corner reaches than the circular corner it
     * stands for: (1 - 2^(-1/2)) / (1 - 2^(-1/3)), the ratio that puts both curves' midpoints the
     * same distance in from the corner.
     */
    const val CONTINUOUS_REACH = 1.419874f
  }
}

/** A linear RGB color. */
data class Rgb(val r: Float, val g: Float, val b: Float) {
  fun toArray(): FloatArray = floatArrayOf(r, g, b)
}

/**
 * What a body is made of: the band round its sides ([frame]), and what the keys, crown and camera
 * housing are cut from; its [back]; and whether the cover glass curves over the front edge down to
 * the band ([glassWraps], a watch's crystal) or is flat with the band's rounded-over edge round it
 * (a phone).
 */
data class Finish(
  val frame: Surface,
  val frameColor: Rgb,
  val back: Surface,
  val backColor: Rgb,
  val glassWraps: Boolean = false,
) {
  /** The same finish with the cover glass curving over the front edge. */
  fun wrapped(): Finish = copy(glassWraps = true)

  companion object {
    /** Graphite satin aluminum with a glossy glass back: what a body with no known finish gets. */
    val GRAPHITE =
      Finish(
        Surface.ALUMINUM,
        Rgb(0.105f, 0.108f, 0.115f),
        Surface.GLASS,
        Rgb(0.030f, 0.032f, 0.036f),
      )
  }
}

/** One color a device is sold in: its name as the maker sells it, and what it is made of. */
data class Colorway(val name: String, val finish: Finish)

/** Which of a device's screens this is. */
enum class Display {
  /** The only screen. */
  MAIN,
  /** A foldable's unfolded screen. */
  INNER,
  /** A foldable's cover screen, in use folded. */
  OUTER,
}

/** Which face of the body a screen is on. */
enum class Face {
  FRONT,
  BACK,
}

/** A side of the body, as seen from the front. */
enum class Side {
  LEFT,
  RIGHT,
  TOP,
  BOTTOM,
}

/** A screen's outline. */
enum class Shape {
  RECTANGLE,
  /** Rounded corners (phones, tablets, Apple Watch). */
  ROUNDED,
  /** A circular screen (round Wear OS watches). */
  ROUND,
}

/** What cuts into the top of a screen. */
enum class CutoutKind {
  /** A notch from the top edge. */
  NOTCH,
  /** A pill below the top edge (the Dynamic Island). */
  ISLAND,
  /** A round camera hole. */
  PUNCH_HOLE,
}

/** A cutout: its kind, its centre relative to the screen's centre and its size, mm. */
data class Cutout(
  val kind: CutoutKind,
  val centerX: Float,
  val centerY: Float,
  val width: Float,
  val height: Float,
)

/** The display's rectangle on the front face, in the body frame. */
data class ScreenRect(
  val centerX: Float,
  val centerY: Float,
  val width: Float,
  val height: Float,
  /** The front face's z, where the screen's mesh lies, flush in the cover glass's opening. */
  val z: Float,
  /**
   * The corner radius as a circular corner reads, mm (the mesh draws it at the body's exponent).
   */
  val cornerRadius: Float,
  /** A round watch face: a disk inscribed in the rect. */
  val round: Boolean,
)

/**
 * One screen on the body, drawn upright in the body's natural orientation. [px] is that face's
 * pixel size, so a frame whose size is [px] goes on the face as is. The iPhone Duo's inner screen
 * is the exception: the face is 2853x2007 while the simulator's frame arrives 2007x2853, turned a
 * quarter clockwise onto the face.
 */
data class Screen(
  val display: Display,
  val face: Face,
  /** The screen in pixels, in the body's natural orientation. */
  val px: Pair<Int, Int>,
  /** The panel's pixels per inch: the size of the screen on the body. */
  val ppi: Float,
  /** The screen's centre, body coordinates (as seen from the front for a back-face screen). */
  val centerX: Float = 0f,
  val centerY: Float = 0f,
  val shape: Shape,
  /** The corner radius of a [Shape.ROUNDED] screen (a [Shape.ROUND] one's radius), mm. */
  val cornerRadius: Float = 0f,
  val cutout: Cutout? = null,
  /** The diagonal the maker publishes, inches, when it does. */
  val publishedDiagonal: Float? = null,
  /** The display area the maker publishes, square mm (Apple Watch), when it does. */
  val publishedArea: Float? = null,
) {
  /** Width, mm. */
  val width: Float
    get() = px.first * MM_PER_INCH / ppi

  /** Height, mm. */
  val height: Float
    get() = px.second * MM_PER_INCH / ppi

  /** Left, right, bottom and top edges, body coordinates. */
  fun rect(): FloatArray =
    floatArrayOf(
      centerX - width / 2f,
      centerX + width / 2f,
      centerY - height / 2f,
      centerY + height / 2f,
    )

  /** The diagonal, inches. */
  fun diagonalInches(): Float = hypot(width, height) / MM_PER_INCH
}

/** The camera bump on the back: its centre as seen from the front, its size and outline, mm. */
data class Bump(
  val centerX: Float,
  val centerY: Float,
  val width: Float,
  val height: Float,
  val corner: Corner,
  /** How far it stands proud of the back, mm. */
  val proud: Float,
)

/**
 * A side key: a pill machined from the band's metal, standing a little proud of a dark recess cut
 * into the side.
 */
data class Button(
  val name: String,
  val side: Side,
  /** Its centre along the side: y on the left and right, x on the top and bottom, mm. */
  val at: Float,
  /** Along the side, mm. */
  val length: Float,
  /** How far it stands proud of the side, mm. */
  val depth: Float,
  /** Across the side (along z), mm. */
  val width: Float,
)

/** A watch's crown, drawn as a short rounded cylinder on a recessed collar. */
data class Crown(
  val side: Side,
  val at: Float,
  val diameter: Float,
  /** How far it stands proud of the side, mm. */
  val length: Float,
)

/** One rigid half of a foldable, flat (unfolded) in body coordinates. */
data class Panel(
  val centerX: Float,
  val centerY: Float,
  val width: Float,
  val height: Float,
  /** Corner radii, top-right, top-left, bottom-left, bottom-right, mm: small at the hinge. */
  val radii: List<Float>,
)

/**
 * A foldable's hinge: the axis panel 1 turns about relative to panel 0, and how far it turns.
 * Angles are 0 closed screen to screen, 180 flat, 360 folded back to back.
 */
data class HingeAxis(
  /** The axis runs along y (a book fold), else along x (a flip). */
  val vertical: Boolean,
  /** Where the axis crosses x (vertical) or y (horizontal), mm. */
  val at: Float,
  /** The lowest angle the hinge turns to, degrees. */
  val min: Float,
  /** The highest angle the hinge turns to, degrees. */
  val max: Float,
  /** The pivot's z while folding in (below 180): the front face, where the screens meet. */
  val foldInZ: Float,
  /** The pivot's z while folding back (above 180): the back face. */
  val foldOutZ: Float,
) {
  /**
   * Panel 1's transform at hinge [angle] (clamped to the range), a column-major 4x4: panel 0 stays
   * put, panel 1's mesh (authored flat) turns about the axis. Normals turn by its upper 3x3.
   */
  fun transform(angle: Float): FloatArray {
    val a = angle.coerceIn(min, max)
    val z = if (a <= FLAT) foldInZ else foldOutZ
    val rad = Math.toRadians((FLAT - a).toDouble())
    val s = sin(rad).toFloat()
    val c = cos(rad).toFloat()
    // Folding in brings panel 1's front up and over panel 0: about -y for a book (panel 1 on the
    // right), about +x for a flip (panel 1 on top).
    val cols: Array<FloatArray>
    val pivot: FloatArray
    if (vertical) {
      cols = arrayOf(floatArrayOf(c, 0f, s), floatArrayOf(0f, 1f, 0f), floatArrayOf(-s, 0f, c))
      pivot = floatArrayOf(at, 0f, z)
    } else {
      cols = arrayOf(floatArrayOf(1f, 0f, 0f), floatArrayOf(0f, c, s), floatArrayOf(0f, -s, c))
      pivot = floatArrayOf(0f, at, z)
    }
    val t =
      FloatArray(3) { i ->
        pivot[i] - (cols[0][i] * pivot[0] + cols[1][i] * pivot[1] + cols[2][i] * pivot[2])
      }
    return floatArrayOf(
      cols[0][0],
      cols[0][1],
      cols[0][2],
      0f,
      cols[1][0],
      cols[1][1],
      cols[1][2],
      0f,
      cols[2][0],
      cols[2][1],
      cols[2][2],
      0f,
      t[0],
      t[1],
      t[2],
      1f,
    )
  }

  companion object {
    /** The angle the panels lie flat at, degrees. */
    const val FLAT = 180f
  }
}

/** A foldable's two panels and the hinge between them. */
data class FoldBody(
  val panels: List<Panel>,
  val hinge: HingeAxis,
  /**
   * The gap between the inner display's two halves at the hinge, mm: 0 for one flexible display,
   * drawn as one face across the hinge; the hinge's width for a device with two real screens.
   */
  val screenGap: Float,
) {
  /** The side of panel [panel] the hinge is on, as seen from the front. */
  fun hingeSide(panel: Int): Side =
    when {
      hinge.vertical && panel == 0 -> Side.RIGHT
      hinge.vertical -> Side.LEFT
      panel == 0 -> Side.TOP
      else -> Side.BOTTOM
    }
}

/**
 * A rounded box on the body that is none of the other parts: a lens, a flash, a band segment, a
 * stand. It is drawn as a closed, outward-facing box of its own, on the panel its centre is on.
 */
data class Block(
  val kind: PartKind,
  val centerX: Float,
  val centerY: Float,
  val centerZ: Float,
  val width: Float,
  val height: Float,
  val depth: Float,
  /** Its outline's corners (in the x/y plane). */
  val corner: Corner,
  /** The radius its front and back edges are rounded over, mm. */
  val bevel: Float,
  /** How far it leans back about its own x axis, radians: its top (local +y) tips toward -z. */
  val tilt: Float = 0f,
) {
  companion object {
    /**
     * A disc of [diameter] lying on the back face ([z] is the face it sits on), its centre at [x],
     * [y] as seen from the front, standing [height] proud and sunk [sink] into what it sits on.
     */
    fun onBack(
      kind: PartKind,
      x: Float,
      y: Float,
      z: Float,
      diameter: Float,
      height: Float,
      sink: Float,
    ): Block =
      Block(
        kind,
        x,
        y,
        z + (sink - height) / 2f,
        diameter,
        diameter,
        height + sink,
        Corner.round(diameter / 2f),
        minOf(0.3f * height, 0.3f),
      )
  }
}

/**
 * A device type's body, in millimetres, in a right-handed frame with its origin at the body's
 * centre: x to the right and y up as the screen faces you in the device's natural orientation
 * (portrait for phones, a foldable unfolded), z out of the front face. Items on the back (the
 * camera bump, a foldable's cover screen) are placed by the same x and y, as seen from the front.
 *
 * [screen] and [screenPx] are the front screen's ([Display.MAIN], or a foldable's [Display.INNER]);
 * [screens] has every screen, a foldable's cover screen on the back too.
 */
data class Body(
  val name: String,
  val formFactor: FormFactor,
  /** Width (x), height (y) and thickness (z), mm; a foldable's unfolded. */
  val width: Float,
  val height: Float,
  val depth: Float,
  val screen: ScreenRect,
  /** The pixel size the row's front screen stands for, in the body's natural orientation. */
  val screenPx: Pair<Int, Int>,
  /** Where the row's numbers come from, and what was estimated. */
  val note: String,
  /** The device type: an AVD's `hw.device.name`, an Apple device type, or a generic body's key. */
  val id: String,
  val platform: Platform,
  /** The maker's published dimensions; false for a body derived from its screen. */
  val published: Boolean,
  val corner: Corner,
  /** The radius the front and back edges are rounded over, mm. */
  val bevel: Float,
  val screens: List<Screen>,
  val bump: Bump? = null,
  val buttons: List<Button> = emptyList(),
  val crown: Crown? = null,
  val fold: FoldBody? = null,
  /** Parts beyond the above: lenses, flashes, ports, a watch band, a stand. */
  val extras: List<Block> = emptyList(),
  val finish: Finish = Finish.GRAPHITE,
  /** Other identifiers the same body answers to. */
  val aliases: List<String> = emptyList(),
) {
  /** The colors the row is sold in, its own [finish] first; empty for a generic body. */
  val colorways: List<Colorway>
    get() = Colors.colorways(id)

  /** The rigid parts: a foldable's two panels, else the whole body. */
  fun panels(): List<Panel> =
    fold?.panels ?: listOf(Panel(0f, 0f, width, height, List(4) { corner.radius }))

  /** The panel a point (body x, y) belongs to: the side of the hinge it is on. */
  fun panelAt(x: Float, y: Float): Int {
    val f = fold ?: return 0
    return if (if (f.hinge.vertical) x >= f.hinge.at else y >= f.hinge.at) 1 else 0
  }

  fun screen(display: Display): Screen? = screens.firstOrNull { it.display == display }

  /** Whether one of the body's screens is [w] by [h] pixels (either orientation). */
  fun shows(w: Int, h: Int): Boolean = screens.any { it.px == (w to h) || it.px == (h to w) }

  override fun toString(): String = "Body($id, $name)"

  internal companion object {
    /** A body whose [screen] and [screenPx] are its first screen's. */
    fun of(
      id: String,
      name: String,
      platform: Platform,
      formFactor: FormFactor,
      note: String,
      published: Boolean,
      size: FloatArray,
      corner: Corner,
      bevel: Float,
      screens: List<Screen>,
      bump: Bump? = null,
      buttons: List<Button> = emptyList(),
      crown: Crown? = null,
      fold: FoldBody? = null,
      extras: List<Block> = emptyList(),
      finish: Finish = Finish.GRAPHITE,
      aliases: List<String> = emptyList(),
    ): Body {
      val s = screens.first()
      val rect =
        ScreenRect(
          s.centerX,
          s.centerY,
          s.width,
          s.height,
          size[2] / 2f,
          s.cornerRadius,
          s.shape == Shape.ROUND,
        )
      return Body(
        name,
        formFactor,
        size[0],
        size[1],
        size[2],
        rect,
        s.px,
        note,
        id,
        platform,
        published,
        corner,
        bevel,
        screens,
        bump,
        buttons,
        crown,
        fold,
        extras,
        finish,
        aliases,
      )
    }
  }
}
