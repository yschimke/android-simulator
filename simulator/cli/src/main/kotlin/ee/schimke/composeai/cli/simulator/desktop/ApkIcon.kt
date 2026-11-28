package ee.schimke.composeai.cli.simulator.desktop

import ee.schimke.composeai.cli.simulator.ArscMerger
import ee.schimke.composeai.cli.simulator.desktop.BinaryXml.Attr
import ee.schimke.composeai.cli.simulator.desktop.BinaryXml.Element
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.MultipleGradientPaint
import java.awt.Paint
import java.awt.RenderingHints
import java.awt.Shape
import java.awt.geom.Ellipse2D
import java.awt.geom.Path2D
import java.awt.geom.Point2D
import java.awt.geom.Rectangle2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** The outline a desktop gives an app's icon. */
internal enum class IconShape {
  /** Linux and Windows: an adaptive icon in Android's own circle, filling the image. */
  CIRCLE,

  /**
   * macOS: the 824-of-1024 rounded square of Apple's icon grid, so the icon sits in the Dock at the
   * size of the others.
   */
  MAC,
}

/**
 * Draws an app's launcher icon from its APK, as a launcher would: an adaptive icon's background and
 * foreground, inside the visible 72 of their 108 dp and masked to [IconShape]; a vector drawable,
 * or the densest bitmap (PNG, JPEG, and WebP when an ImageIO reader for it is present). An adaptive
 * icon is drawn when everything in it could be (vector paths, solid colours, linear and radial
 * gradients, insets, layer lists, simple shapes); otherwise a bitmap of at least 96 px is used when
 * there is one. With nothing to draw, the icon is the label's first letter on a colour of its own.
 */
internal object ApkIcon {

  fun render(info: ApkLauncherInfo, size: Int, shape: IconShape): BufferedImage {
    val painter = Painter(info.resources)
    val candidates = painter.candidates(info.iconId)
    val xml =
      candidates.filter { it.string?.endsWith(".xml") == true }.maxByOrNull { it.sdkVersion }
    val raster =
      candidates
        .filter { it.string?.let(::isRaster) == true }
        .sortedByDescending { densityOf(it) }
        .firstNotNullOfOrNull { v -> v.string?.let(info.resources::file)?.let(::decode) }
    val drawn =
      xml?.string?.let(info.resources::file)?.let(BinaryXml::parse)?.let { root ->
        runCatching { painter.icon(root, size, shape) }.getOrNull()
      }
    return when {
      drawn != null && (!painter.lossy || raster == null || raster.width < 96) -> drawn
      raster != null -> placeRaster(raster, size, shape)
      drawn != null -> drawn
      else -> monogram(info.label, info.packageName, size, shape)
    }
  }

  /** Where the icon's body goes in a [size]-pixel image. */
  private fun body(size: Int, shape: IconShape): Rectangle2D.Double =
    when (shape) {
      IconShape.CIRCLE -> Rectangle2D.Double(0.0, 0.0, size.toDouble(), size.toDouble())
      IconShape.MAC -> {
        val side = size * 824.0 / 1024
        val at = (size - side) / 2
        Rectangle2D.Double(at, at, side, side)
      }
    }

  private fun mask(body: Rectangle2D.Double, shape: IconShape): Shape =
    when (shape) {
      IconShape.CIRCLE -> Ellipse2D.Double(body.x, body.y, body.width, body.height)
      IconShape.MAC -> {
        val r = body.width * 0.45
        RoundRectangle2D.Double(body.x, body.y, body.width, body.height, r, r)
      }
    }

  private fun canvas(size: Int): Pair<BufferedImage, Graphics2D> {
    val image = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
    val g = image.createGraphics()
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
    g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
    g.setRenderingHint(
      RenderingHints.KEY_INTERPOLATION,
      RenderingHints.VALUE_INTERPOLATION_BICUBIC,
    )
    return image to g
  }

  private fun placeRaster(raster: BufferedImage, size: Int, shape: IconShape): BufferedImage {
    val (image, g) = canvas(size)
    val body = body(size, shape)
    val side = body.width.roundToInt()
    g.drawImage(scaled(raster, side, side), body.x.roundToInt(), body.y.roundToInt(), null)
    g.dispose()
    return image
  }

  /** [image] at [w]×[h], halving first so a large reduction does not alias. */
  internal fun scaled(image: BufferedImage, w: Int, h: Int): BufferedImage {
    var current = image
    while (current.width / 2 >= w && current.height / 2 >= h) {
      current = resize(current, current.width / 2, current.height / 2)
    }
    return if (current.width == w && current.height == h) current else resize(current, w, h)
  }

  private fun resize(image: BufferedImage, w: Int, h: Int): BufferedImage {
    val out = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
    val g = out.createGraphics()
    g.setRenderingHint(
      RenderingHints.KEY_INTERPOLATION,
      RenderingHints.VALUE_INTERPOLATION_BICUBIC,
    )
    g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
    g.drawImage(image, 0, 0, w, h, null)
    g.dispose()
    return out
  }

  /** The fallback: the label's first letter, white, on a colour picked from the package name. */
  internal fun monogram(
    label: String,
    packageName: String,
    size: Int,
    shape: IconShape,
  ): BufferedImage {
    val (image, g) = canvas(size)
    val body = body(size, shape)
    val hue = (packageName.hashCode().toLong() and 0xffff) / 65536f
    g.color = Color.getHSBColor(hue, 0.55f, 0.75f)
    g.fill(mask(body, shape))
    val letter =
      label.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString()
        ?: packageName.first().uppercase()
    g.color = Color.WHITE
    g.font = Font(Font.SANS_SERIF, Font.BOLD, (body.height * 0.5).roundToInt())
    val metrics = g.fontMetrics
    val x = body.x + (body.width - metrics.stringWidth(letter)) / 2
    val y = body.y + (body.height - metrics.height) / 2 + metrics.ascent
    g.drawString(letter, x.toFloat(), y.toFloat())
    g.dispose()
    return image
  }

  private fun isRaster(path: String): Boolean {
    val p = path.lowercase()
    return p.endsWith(".png") || p.endsWith(".webp") || p.endsWith(".jpg") || p.endsWith(".jpeg")
  }

  /** A density in dpi for ordering: none given is mdpi, `nodpi` and `anydpi` count as mdpi. */
  private fun densityOf(v: ArscMerger.ResValue): Int =
    when (v.density) {
      0,
      0xfffe,
      0xffff -> 160
      else -> v.density
    }

  internal fun decode(bytes: ByteArray): BufferedImage? = runCatching {
    ImageIO.read(ByteArrayInputStream(bytes))
  }
    .getOrNull()

  /**
   * Draws drawables into a [Graphics2D]. [lossy] is set when something in one was skipped: a theme
   * attribute, a sweep gradient, an element it does not know.
   */
  internal class Painter(private val res: ApkResources) {
    var lossy = false

    /** Every value of [id] in the default language, following references to other drawables. */
    fun candidates(id: Int, depth: Int = 0): List<ArscMerger.ResValue> {
      if (id == 0 || depth > 8) return emptyList()
      val all = res.values(id)
      val plain = all.filter { it.onlyDensityOrSdk }.ifEmpty { all }
      return plain.flatMap {
        if (it.dataType == BinaryXml.TYPE_REFERENCE) candidates(it.data, depth + 1) else listOf(it)
      }
    }

    /** An icon from its XML: an adaptive icon, masked, or any other drawable as it is. */
    fun icon(root: Element, size: Int, shape: IconShape): BufferedImage? {
      val (image, g) = canvas(size)
      val body = body(size, shape)
      val ok =
        if (root.name == "adaptive-icon") {
          g.clip(mask(body, shape))
          // The layers are 108 dp; the mask shows their middle 72.
          val layer = body.width * 108 / 72
          val inset = (layer - body.width) / 2
          g.translate(body.x - inset, body.y - inset)
          val scale = layer / 108
          val background = root.child("background")?.let { layer(g, it, layer, scale) } ?: false
          val foreground = root.child("foreground")?.let { layer(g, it, layer, scale) } ?: false
          background || foreground
        } else {
          g.translate(body.x, body.y)
          element(g, root, body.width, body.height, body.width / 48)
        }
      g.dispose()
      return image.takeIf { ok }
    }

    private fun layer(g: Graphics2D, layer: Element, side: Double, dp: Double): Boolean {
      val sub = g.create() as Graphics2D
      try {
        val drawable = layer.attr("drawable")
        return when {
          drawable != null -> attrDrawable(sub, drawable, side, side, dp)
          layer.children.isNotEmpty() -> element(sub, layer.children.first(), side, side, dp)
          else -> false
        }
      } finally {
        sub.dispose()
      }
    }

    /** A drawable an attribute names: a resource, or a colour given inline. */
    private fun attrDrawable(g: Graphics2D, a: Attr, w: Double, h: Double, dp: Double): Boolean =
      when (a.dataType) {
        BinaryXml.TYPE_REFERENCE -> resource(g, a.data, w, h, dp)
        in BinaryXml.TYPE_FIRST_COLOR..BinaryXml.TYPE_LAST_COLOR -> {
          fill(g, Color(a.data, true), w, h)
          true
        }
        else -> {
          lossy = true
          false
        }
      }

    private fun fill(g: Graphics2D, color: Color, w: Double, h: Double) {
      g.color = color
      g.fill(Rectangle2D.Double(0.0, 0.0, w, h))
    }

    /** Draws the drawable resource [id] over (0, 0, [w], [h]); [dp] is pixels per dp. */
    fun resource(g: Graphics2D, id: Int, w: Double, h: Double, dp: Double): Boolean {
      val values = candidates(id)
      values
        .firstOrNull { it.dataType in BinaryXml.TYPE_FIRST_COLOR..BinaryXml.TYPE_LAST_COLOR }
        ?.let {
          fill(g, Color(it.data, true), w, h)
          return true
        }
      val xml = values.filter { it.string?.endsWith(".xml") == true }.maxByOrNull { it.sdkVersion }
      if (xml != null) {
        val root = xml.string?.let(res::file)?.let(BinaryXml::parse)
        if (root != null) return element(g, root, w, h, dp)
      }
      val raster =
        values
          .filter { it.string?.let(::isRaster) == true }
          .sortedByDescending { densityOf(it) }
          .firstNotNullOfOrNull { v -> v.string?.let(res::file)?.let(::decode) }
      if (raster != null) {
        g.drawImage(
          scaled(raster, w.roundToInt().coerceAtLeast(1), h.roundToInt().coerceAtLeast(1)),
          0,
          0,
          null,
        )
        return true
      }
      lossy = true
      return false
    }

    fun element(g: Graphics2D, e: Element, w: Double, h: Double, dp: Double): Boolean =
      when (e.name) {
        "vector" -> vector(g, e, w, h)
        "bitmap" -> e.attr("src")?.let { attrDrawable(g, it, w, h, dp) } ?: false
        "inset" -> inset(g, e, w, h, dp)
        "layer-list" -> layerList(g, e, w, h, dp)
        "shape" -> shape(g, e, w, h, dp)
        "color" ->
          color(e.attr("color"))?.let {
            fill(g, it, w, h)
            true
          } ?: false
        "selector",
        "level-list" ->
          e.children.firstOrNull { it.name == "item" }?.let { item(g, it, w, h, dp) } ?: false
        "adaptive-icon" -> {
          lossy = true
          e.child("foreground")?.let { layer(g, it, w, dp) } ?: false
        }
        else -> {
          lossy = true
          false
        }
      }

    private fun item(g: Graphics2D, item: Element, w: Double, h: Double, dp: Double): Boolean =
      item.attr("drawable")?.let { attrDrawable(g, it, w, h, dp) }
        ?: item.children.firstOrNull()?.let { element(g, it, w, h, dp) }
        ?: false

    /** An inset's amount on one side: a fraction of the side, or a dimension in dp. */
    private fun insetOf(e: Element, side: String, length: Double, dp: Double): Double {
      val a = e.attr(side) ?: e.attr("inset") ?: return 0.0
      return when (a.dataType) {
        BinaryXml.TYPE_FRACTION -> BinaryXml.fraction(a.data) * length
        BinaryXml.TYPE_DIMENSION -> BinaryXml.dimension(a.data) * dp
        else -> 0.0
      }
    }

    private fun inset(g: Graphics2D, e: Element, w: Double, h: Double, dp: Double): Boolean {
      val left = insetOf(e, "insetLeft", w, dp)
      val right = insetOf(e, "insetRight", w, dp)
      val top = insetOf(e, "insetTop", h, dp)
      val bottom = insetOf(e, "insetBottom", h, dp)
      val sub = g.create() as Graphics2D
      try {
        sub.translate(left, top)
        val iw = w - left - right
        val ih = h - top - bottom
        return e.attr("drawable")?.let { attrDrawable(sub, it, iw, ih, dp) }
          ?: e.children.firstOrNull()?.let { element(sub, it, iw, ih, dp) }
          ?: false
      } finally {
        sub.dispose()
      }
    }

    private fun layerList(g: Graphics2D, e: Element, w: Double, h: Double, dp: Double): Boolean {
      var any = false
      for (item in e.children.filter { it.name == "item" }) {
        fun side(name: String) =
          item
            .attr(name)
            ?.takeIf { it.dataType == BinaryXml.TYPE_DIMENSION }
            ?.let { BinaryXml.dimension(it.data) * dp } ?: 0.0
        val left = side("left")
        val top = side("top")
        val sub = g.create() as Graphics2D
        sub.translate(left, top)
        any = item(sub, item, w - left - side("right"), h - top - side("bottom"), dp) || any
        sub.dispose()
      }
      return any
    }

    private fun shape(g: Graphics2D, e: Element, w: Double, h: Double, dp: Double): Boolean {
      val oval = e.attr("shape")?.data == 1
      val radius =
        e.child("corners")
          ?.attr("radius")
          ?.takeIf { it.dataType == BinaryXml.TYPE_DIMENSION }
          ?.let { BinaryXml.dimension(it.data) * dp } ?: 0.0
      val outline: Shape =
        when {
          oval -> Ellipse2D.Double(0.0, 0.0, w, h)
          radius > 0 -> RoundRectangle2D.Double(0.0, 0.0, w, h, radius * 2, radius * 2)
          else -> Rectangle2D.Double(0.0, 0.0, w, h)
        }
      val solid = e.child("solid")?.attr("color")?.let(::color)
      val gradient = e.child("gradient")
      when {
        solid != null -> g.paint = solid
        gradient != null -> {
          val start = gradient.attr("startColor")?.let(::color) ?: Color(0, true)
          val end = gradient.attr("endColor")?.let(::color) ?: start
          val angle = Math.toRadians((gradient.attr("angle")?.data ?: 0).toDouble())
          val cx = w / 2
          val cy = h / 2
          val dx = cos(angle) * w / 2
          val dy = -sin(angle) * h / 2
          g.paint =
            java.awt.GradientPaint(
              (cx - dx).toFloat(),
              (cy - dy).toFloat(),
              start,
              (cx + dx).toFloat(),
              (cy + dy).toFloat(),
              end,
            )
        }
        else -> return false
      }
      g.fill(outline)
      return true
    }

    // ---------------------------------------------------------------------------------------------
    // Vector drawables

    private fun vector(g: Graphics2D, e: Element, w: Double, h: Double): Boolean {
      val vw = e.attr("viewportWidth")?.let(BinaryXml::float)?.toDouble() ?: return false
      val vh = e.attr("viewportHeight")?.let(BinaryXml::float)?.toDouble() ?: return false
      if (vw <= 0 || vh <= 0) return false
      val tint = e.attr("tint")?.let(::color)
      val alpha = e.attr("alpha")?.let(BinaryXml::float) ?: 1f
      // Drawn apart first when a tint or alpha applies to the whole.
      val apart = tint != null || alpha < 1f
      val layer =
        if (apart)
          BufferedImage(
            w.roundToInt().coerceAtLeast(1),
            h.roundToInt().coerceAtLeast(1),
            BufferedImage.TYPE_INT_ARGB,
          )
        else null
      val target = layer?.createGraphics()?.also { copyHints(g, it) } ?: (g.create() as Graphics2D)
      target.scale(w / vw, h / vh)
      group(target, e)
      target.dispose()
      if (layer != null) {
        if (tint != null) {
          val tg = layer.createGraphics()
          tg.composite = AlphaComposite.SrcIn
          tg.color = tint
          tg.fillRect(0, 0, layer.width, layer.height)
          tg.dispose()
        }
        val out = g.create() as Graphics2D
        out.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, alpha.coerceIn(0f, 1f))
        out.drawImage(layer, 0, 0, null)
        out.dispose()
      }
      return true
    }

    private fun copyHints(from: Graphics2D, to: Graphics2D) {
      to.setRenderingHints(from.renderingHints)
    }

    private fun group(g: Graphics2D, e: Element) {
      for (child in e.children) {
        when (child.name) {
          "group" -> {
            val sub = g.create() as Graphics2D
            fun f(name: String, default: Float) = child.attr(name)?.let(BinaryXml::float) ?: default
            val px = f("pivotX", 0f).toDouble()
            val py = f("pivotY", 0f).toDouble()
            sub.translate(f("translateX", 0f) + px, f("translateY", 0f) + py)
            sub.rotate(Math.toRadians(f("rotation", 0f).toDouble()))
            sub.scale(f("scaleX", 1f).toDouble(), f("scaleY", 1f).toDouble())
            sub.translate(-px, -py)
            group(sub, child)
            sub.dispose()
          }
          "clip-path" ->
            child.attr("pathData")?.string?.let { data ->
              runCatching { PathData.parse(data) }.getOrNull()?.let(g::clip)
            }
          "path" -> path(g, child)
          else -> lossy = true
        }
      }
    }

    private fun path(g: Graphics2D, e: Element) {
      val data = e.attr("pathData")?.string ?: return
      val path = runCatching {
        PathData.parse(data)
      }
        .getOrElse {
          lossy = true
          return
        }
      path.windingRule =
        if (e.attr("fillType")?.data == 1) Path2D.WIND_EVEN_ODD else Path2D.WIND_NON_ZERO
      val fillAlpha = e.attr("fillAlpha")?.let(BinaryXml::float) ?: 1f
      e.attr("fillColor")
        ?.let { paint(it, fillAlpha) }
        ?.let {
          g.paint = it
          g.fill(path)
        }
      val width = e.attr("strokeWidth")?.let(BinaryXml::float) ?: 0f
      if (width > 0) {
        val strokeAlpha = e.attr("strokeAlpha")?.let(BinaryXml::float) ?: 1f
        e.attr("strokeColor")
          ?.let { paint(it, strokeAlpha) }
          ?.let {
            val cap =
              when (e.attr("strokeLineCap")?.data) {
                1 -> BasicStroke.CAP_ROUND
                2 -> BasicStroke.CAP_SQUARE
                else -> BasicStroke.CAP_BUTT
              }
            val join =
              when (e.attr("strokeLineJoin")?.data) {
                1 -> BasicStroke.JOIN_ROUND
                2 -> BasicStroke.JOIN_BEVEL
                else -> BasicStroke.JOIN_MITER
              }
            val miter = e.attr("strokeMiterLimit")?.let(BinaryXml::float) ?: 4f
            g.stroke = BasicStroke(width, cap, join, miter.coerceAtLeast(1f))
            g.paint = it
            g.draw(path)
          }
      }
    }

    /** A fill or stroke: a colour, or a gradient a reference names. */
    private fun paint(a: Attr, alpha: Float): Paint? {
      if (a.dataType == BinaryXml.TYPE_REFERENCE) {
        val gradient =
          // The newest version: aapt2 drops attributes older platforms lack from the others.
          candidates(a.data)
            .filter { it.string?.endsWith(".xml") == true }
            .maxByOrNull { it.sdkVersion }
            ?.string
            ?.let(res::file)
            ?.let(BinaryXml::parse)
            ?.takeIf { it.name == "gradient" }
        if (gradient != null) return gradient(gradient, alpha)
      }
      return color(a)?.let { withAlpha(it, alpha) }
    }

    private fun withAlpha(c: Color, alpha: Float): Color =
      if (alpha >= 1f) c
      else Color(c.red, c.green, c.blue, (c.alpha * alpha.coerceIn(0f, 1f)).roundToInt())

    private fun gradient(e: Element, alpha: Float): Paint? {
      fun f(name: String) = e.attr(name)?.let(BinaryXml::float) ?: 0f
      val stops =
        e.children
          .filter { it.name == "item" }
          .mapNotNull { item ->
            val c = color(item.attr("color")) ?: return@mapNotNull null
            (item.attr("offset")?.let(BinaryXml::float) ?: 0f) to c
          }
          .ifEmpty {
            listOfNotNull(
              e.attr("startColor")?.let(::color)?.let { 0f to it },
              e.attr("centerColor")?.let(::color)?.let { 0.5f to it },
              e.attr("endColor")?.let(::color)?.let { 1f to it },
            )
          }
          .sortedBy { it.first }
      if (stops.isEmpty()) return null
      if (stops.size == 1) return withAlpha(stops[0].second, alpha)
      // Java2D wants strictly increasing fractions in [0, 1].
      val fractions = FloatArray(stops.size)
      var last = -1f
      for ((i, s) in stops.withIndex()) {
        val v = s.first.coerceIn(0f, 1f).coerceAtLeast(last + 1e-4f).coerceAtMost(1f)
        fractions[i] = v
        last = v
      }
      if (fractions.toSet().size != fractions.size) return withAlpha(stops[0].second, alpha)
      val colors = stops.map { withAlpha(it.second, alpha) }.toTypedArray()
      val cycle =
        when (e.attr("tileMode")?.data) {
          1 -> MultipleGradientPaint.CycleMethod.REPEAT
          2 -> MultipleGradientPaint.CycleMethod.REFLECT
          else -> MultipleGradientPaint.CycleMethod.NO_CYCLE
        }
      return when (e.attr("type")?.data ?: 0) {
        0 -> {
          val start = Point2D.Float(f("startX"), f("startY"))
          val end = Point2D.Float(f("endX"), f("endY"))
          if (start == end) colors[0]
          else java.awt.LinearGradientPaint(start, end, fractions, colors, cycle)
        }
        1 -> {
          val radius = f("gradientRadius")
          if (radius <= 0f) colors[0]
          else
            java.awt.RadialGradientPaint(
              Point2D.Float(f("centerX"), f("centerY")),
              radius,
              fractions,
              colors,
              cycle,
            )
        }
        else -> {
          lossy = true
          colors[0]
        }
      }
    }

    /** A colour an attribute gives: inline, a colour resource, or a selector's first colour. */
    fun color(a: Attr?): Color? =
      when (a?.dataType) {
        null -> null
        in BinaryXml.TYPE_FIRST_COLOR..BinaryXml.TYPE_LAST_COLOR -> Color(a.data, true)
        BinaryXml.TYPE_REFERENCE -> colorResource(a.data, 0)
        else -> {
          lossy = true
          null
        }
      }

    private fun colorResource(id: Int, depth: Int): Color? {
      if (depth > 8) return null
      for (v in candidates(id).sortedByDescending { it.sdkVersion }) {
        when (v.dataType) {
          in BinaryXml.TYPE_FIRST_COLOR..BinaryXml.TYPE_LAST_COLOR -> return Color(v.data, true)
          BinaryXml.TYPE_STRING -> {
            val selector =
              v.string?.takeIf { it.endsWith(".xml") }?.let(res::file)?.let(BinaryXml::parse)
                ?: continue
            val item = selector.children.firstOrNull { it.name == "item" } ?: continue
            val c = color(item.attr("color")) ?: continue
            val alpha = item.attr("alpha")?.let(BinaryXml::float) ?: 1f
            return withAlpha(c, alpha)
          }
        }
      }
      lossy = true
      return null
    }
  }
}
