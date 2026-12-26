package ee.schimke.composeai.simulator.displaylist.rc

import de.infix.testBalloon.framework.core.testSuite
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

val DisplayListRcTest by testSuite {
  testFixture { DisplayListRcFixture() } asContextForEach
    {
      test("an image is addressed by its content") {
        val images = DisplayListImages("/i/")
        images.take(
          frame(
            """{"images":{"1":{"png":"$png1","width":2,"height":3},"2":{"png":"$png1","width":2,"height":3}}}""",
          ),
        )
        val one = assertNotNull(images.image("1"))
        assertEquals(one.url, images.image("2")?.url)
        assertEquals(2, one.width)
        assertTrue(one.url.startsWith("/i/") && one.url.endsWith(".png"))
        val sha = one.url.removePrefix("/i/").removeSuffix(".png")
        assertEquals(3, images.png(sha)?.size)
      }

      test("a dropped image goes from the next frame") {
        val images = DisplayListImages("/i/", orphans = 0)
        images.take(frame("""{"images":{"1":{"png":"$png1"}},"dropped":[1]}"""))
        // Dropped by the frame that drew it last: still there for that frame.
        val url = assertNotNull(images.image("1")).url
        images.take(frame("""{"images":{"2":{"png":"$png2"}}}"""))
        assertNull(images.image("1"))
        assertNull(images.png(url.removePrefix("/i/").removeSuffix(".png")))
        assertNotNull(images.image("2"))
      }

      test("a frame is a document") {
        val images = DisplayListImages("/i/")
        val f =
          frame(
            """{"format":"displaylist/1","width":100,"height":80,"images":{"1":{"png":"$png1","width":4,"height":4}},
        "ops":[["color",-1],["color",0,"clear"],["matrix",0.5,0.866,-0.866,0.5,10,20],["save"],["clipRect",0,0,50,50,"difference"],
        ["rect",0,0,40,30,{"c":-16776961,"shader":{"t":"sweep","p":[20,15,1.0],"colors":[-65536,16711680]}}],
        ["restore"],["text","Hello",5,40,{"c":-16777216,"size":12,"align":"center","scaleX":1.2}],
        ["path",{"d":"M0 0L10 0Q10 10 0 10Z"},{"c":-16777216,"s":"stroke"}],
        ["image",1,null,[0,0,4,4],null],["raster",1,2,4,4,1,"erase"],["unknown",1]]}""",
          )
        images.take(f)
        val document = DisplayListRc(images::image).document(f)
        assertTrue(document.size > 100)
        // The image is a URL, never its bytes.
        val url = images.image("1")!!.url
        assertTrue(String(document, Charsets.ISO_8859_1).contains(url))
      }

      /** Text in an app's own font embeds the file it names once, however much text names it. */
      test("an apps font is embedded once") {
        val font = ByteArray(256) { (it * 13 + 5).toByte() }
        val encoded = Base64.getEncoder().encodeToString(font)
        val images = DisplayListImages("/i/")
        val f =
          frame(
            """{"format":"displaylist/1","width":100,"height":80,"fonts":{"k1":"$encoded"},
        "ops":[["text","One",5,20,{"c":-16777216,"size":12,"family":"sans-serif","font":"k1"}],
        ["text","Two",5,40,{"c":-16777216,"size":12,"family":"sans-serif","font":"k1","weight":700}],
        ["text","Plain",5,60,{"c":-16777216,"size":12,"family":"sans-serif"}]]}""",
          )
        images.take(f)
        assertNotNull(images.font("k1"))
        val document =
          String(DisplayListRc(images::image, images::font).document(f), Charsets.ISO_8859_1)
        val file = String(font, Charsets.ISO_8859_1)
        val first = document.indexOf(file)
        assertTrue(first >= 0)
        assertEquals(-1, document.indexOf(file, first + 1))
        // A later frame names the font alone: it is still embedded.
        val next =
          frame(
            """{"format":"displaylist/1","width":100,"height":80,
      "ops":[["text","Again",5,20,{"c":-16777216,"size":12,"font":"k1"}]]}""",
          )
        images.take(next)
        val again =
          String(DisplayListRc(images::image, images::font).document(next), Charsets.ISO_8859_1)
        assertTrue(again.contains(file))
      }

      test("a google font is named once not embedded") {
        val f =
          frame(
            """{"format":"displaylist/1","width":100,"height":60,
        "ops":[["text","One",5,20,{"c":-16777216,"size":12,"google":"Open Sans"}],
        ["text","Two",5,40,{"c":-16777216,"size":12,"google":"Open Sans","weight":700}]]}""",
          )
        val document = String(DisplayListRc({ null }).document(f), Charsets.ISO_8859_1)
        val first = document.indexOf("google:Open Sans")
        assertTrue(first >= 0)
        assertEquals(-1, document.indexOf("google:Open Sans", first + 1))
      }

      test("a whole frame carries its images") {
        val png = ByteArray(64) { (it * 7).toByte() }
        val f =
          frame(
            """{"format":"displaylist/1","width":20,"height":20,
        "images":{"1":{"png":"${Base64.getEncoder().encodeToString(png)}","width":4,"height":4}},
        "ops":[["image",1,null,[0,0,4,4],null]]}""",
          )
        val document = DisplayListImages.embedded(f)
        val text = String(document, Charsets.ISO_8859_1)
        assertTrue(text.contains(String(png, Charsets.ISO_8859_1)), "the PNG is in the document")
        assertTrue(!text.contains(".png"), "no URL")
      }

      test("a singular matrix draws nothing and is left") {
        val rc = DisplayListRc({ null })
        fun document(ops: String) =
          rc.document(frame("""{"format":"displaylist/1","width":50,"height":50,"ops":[$ops]}"""))
        val rect = """["rect",0,0,10,10,{"c":-16777216}]"""
        val after = """["matrix",1,0,0,1,5,5],$rect"""
        val singular = """["matrix",0,0,0,0,0,0],$rect,["clipRect",0,0,5,5,"difference"]"""
        assertTrue(document(after).contentEquals(document("$singular,$after")))
      }

      test("text scaled to nothing draws nothing") {
        val rc = DisplayListRc({ null })
        fun document(ops: String) =
          rc.document(frame("""{"format":"displaylist/1","width":50,"height":50,"ops":[$ops]}"""))
        val rect = """["rect",0,0,10,10,{"c":-16777216}]"""
        val text = """["text","Hi",5,20,{"c":-16777216,"size":12,"scaleX":0}]"""
        assertTrue(document(rect).contentEquals(document("$text,$rect")))
      }

      test("letter spaced text places each cluster at its advance") {
        val rc = DisplayListRc({ null })
        fun document(ops: String) =
          rc.document(frame("""{"format":"displaylist/1","width":80,"height":50,"ops":[$ops]}"""))
        val paint = """"c":-16777216,"size":20,"letterSpacing":0.1"""
        // "A" at 5 and "é" (e and a combining accent, one cluster) at 5 + 10, each in by half the
        // spacing (1); the space draws nothing; then "C" centred on 30 over the run's 34.
        val spaced = """["text","Ae\u0301 C",5,20,{$paint,"advances":[10,12,0,4,8]}]"""
        val placed =
          """["text","A",6,20,{$paint}],["text","e\u0301",16,20,{$paint}],["text","C",32,20,{$paint}]"""
        assertTrue(document(placed).contentEquals(document(spaced)))
        val centred = """["text","AB",30,20,{$paint,"align":"center","advances":[10,12]}]"""
        val centredPlaced = """["text","A",20,20,{$paint}],["text","B",30,20,{$paint}]"""
        assertTrue(document(centredPlaced).contentEquals(document(centred)))
        // A text scale is in the matrix: the advances (in device space, scaled) and the spacing are
        // drawn unscaled under it: "B" at 24 / 2 + 1, not 24 + 2.
        val scaled = """["text","AB",5,20,{$paint,"scaleX":2,"advances":[24,28]}]"""
        val scaledPlaced =
          """["save"],["matrix",2,0,0,1,5,20],["text","A",1,0,{$paint}],""" +
            """["text","B",13,0,{$paint}],["restore"]"""
        assertTrue(document(scaledPlaced).contentEquals(document(scaled)))
      }

      test("a matrix is the difference from the current one") {
        val m = Affine(0.5, 0.866, -0.866, 0.5, 10.0, 20.0)
        val back = m.inverse()!! * m
        assertTrue(back.isIdentity())
        assertNotEquals(Affine.IDENTITY, m)
      }

      test("a path keeps its segments") {
        val path = Path.parse("M0 0L10 0Q10 10 0 10C-5 10 -5 0 0 0ZM20 20L30 30")
        assertEquals(2, path.subpaths.size)
        assertEquals(3, path.subpaths[0].segments.size)
        assertTrue(path.subpaths[0].closed)
        // Verb, start point, its own points: M(3) L(5) Q(7) C(9) Z(1), M(3) L(5).
        assertEquals(3 + 5 + 7 + 9 + 1 + 3 + 5, path.floats().size)
      }

      test("outside a path winds against the bounds") {
        for (d in listOf("M0 0L10 0L10 10L0 10Z", "M0 0L0 10L10 10L10 0Z")) {
          val outside = Path.outside(Path.parse(d))
          val (bounds, hole) = outside.subpaths
          assertTrue((bounds.area() > 0) != (hole.area() > 0), d)
        }
      }

      /** An island in a hole is the path's, so outside it is not: nonzero winding leaves it out. */
      test("outside a path leaves out its islands") {
        // Outer, hole and island, all wound the same way, as the recorder may write them.
        val square = { n: Int -> "M$n $n L${40 - n} $n L${40 - n} ${40 - n} L$n ${40 - n}Z" }
        val outside = Path.outside(Path.parse(square(0) + square(10) + square(15)))
        fun winding(x: Float, y: Float) =
          outside.subpaths.sumOf { sub ->
            val inside = if (sub === outside.subpaths.first()) true else sub.contains(x, y)
            if (inside) (if (sub.area() > 0) 1 else -1) else 0
          }
        assertNotEquals(0, winding(-5f, -5f), "beside the path")
        assertEquals(0, winding(5f, 5f), "in the path")
        assertNotEquals(0, winding(12f, 12f), "in its hole")
        assertEquals(0, winding(20f, 20f), "on its island")
      }

      /**
       * Crossing even-odd squares, as the recorder simplifies them for a difference clip: a ring,
       * and a hole that starts on the ring's outline. The hole is outside the path, so it is drawn
       * in.
       */
      test("a hole touching its ring is still a hole") {
        val outside =
          Path.outside(
            Path.parse(
              "M20 0L0 0L0 20L10 20L10 30L30 30L30 10L20 10L20 0ZM20 10L10 10L10 20L20 20L20 10Z",
            ),
          )
        fun winding(x: Float, y: Float) =
          outside.subpaths.sumOf { sub ->
            val inside = if (sub === outside.subpaths.first()) true else sub.contains(x, y)
            if (inside) (if (sub.area() > 0) 1 else -1) else 0
          }
        assertEquals(0, winding(5f, 5f), "in the first square")
        assertEquals(0, winding(25f, 25f), "in the second square")
        assertNotEquals(0, winding(15f, 15f), "where they cross")
        assertNotEquals(0, winding(-5f, -5f), "beside them")
      }

      /** A curve holds what it bounds, not what its control points do. */
      test("a curve contains as the curve does") {
        val k = 5.5228f
        val round =
          "M10 0C10 $k $k 10 0 10C-$k 10 -10 $k -10 0C-10 -$k -$k -10 0 -10C$k -10 10 -$k 10 0Z"
        val circle = Path.parse(round).subpaths.single()
        // Outside the radius-10 circle, inside the polygon of its control points.
        assertTrue(!circle.contains(8.5f, 6.5f))
        assertTrue(circle.contains(6f, 6f))
        // So a separate rectangle there is no hole: it winds against the bounds, and is clipped
        // out.
        val outside = Path.outside(Path.parse("$round M8.5 6.5L9.5 6.5L9.5 7.5L8.5 7.5Z"))
        val (bounds, ring, rect) = outside.subpaths
        assertTrue((bounds.area() > 0) != (ring.area() > 0))
        assertTrue((bounds.area() > 0) != (rect.area() > 0))
      }

      /**
       * A hairline's shapes as paths, for stroking in device pixels: on the shape they stand for.
       */
      test("shapes are paths on their outline") {
        fun onEllipse(path: Path, cx: Float, cy: Float, rx: Float, ry: Float) =
          path.subpaths.single().segments.forEach { s ->
            val dx = (s.endX - cx) / rx
            val dy = (s.endY - cy) / ry
            assertTrue(kotlin.math.abs(dx * dx + dy * dy - 1) < 1e-4, "${s.endX},${s.endY}")
          }
        onEllipse(Path.oval(0f, 0f, 40f, 20f), 20f, 10f, 20f, 10f)
        onEllipse(Path.arc(0f, 0f, 40f, 20f, 30f, 200f, false), 20f, 10f, 20f, 10f)
        val rounded = Path.rrect(0f, 0f, 40f, 20f, 5f, 5f).subpaths.single()
        assertEquals(8, rounded.segments.size)
        val moved = Path.rect(0f, 0f, 1f, 1f).mapped(Affine(100.0, 0.0, 0.0, 1.0, 5.0, 0.0))
        assertEquals(105f, moved.subpaths.single().segments.first().endX)
        assertTrue(Affine(0.0, 2.0, -2.0, 0.0, 3.0, 4.0).isSimilarity())
        assertTrue(!Affine(100.0, 0.0, 0.0, 1.0, 0.0, 0.0).isSimilarity())
      }

      test("a restart retires every id as an orphan") {
        val images = DisplayListImages("/i/", orphans = 1)
        images.take(frame("""{"images":{"1":{"png":"$png1"},"2":{"png":"$png2"}}}"""))
        val first = images.image("1")!!.url.removePrefix("/i/").removeSuffix(".png")
        images.restart()
        assertNull(images.image("1"))
        assertNull(images.image("2"))
        // Bounded: of the two, only one stays servable.
        assertEquals(1, images.all().size)
        images.take(frame("""{"images":{"1":{"png":"$png1"}}}"""))
        assertNotNull(images.png(first))
      }

      test("a sweeps start turns its stops") {
        val g =
          Gradient.of(
            frame("""{"t":"sweep","p":[0,0,${Math.PI / 2}],"colors":[-65536,-16776961]}"""),
          )!!
        assertEquals(0f, g.stops.first())
        assertEquals(1f, g.stops.last())
        // Red, at the old start, is now a quarter turn on.
        assertEquals(0.25f, g.stops[g.colors.indexOf(-65536)], 1e-6f)
      }

      /** Stops short of the ends hold their colors to them: the jump to red stays at the seam. */
      test("a turned sweep keeps its clamped ends") {
        val g =
          Gradient.of(
            frame(
              """{"t":"sweep","p":[0,0,${Math.PI / 2}],"colors":[-65536,-16776961],"stops":[0.2,0.8]}""",
            ),
          )!!
        fun at(t: Float): Int {
          val i = g.stops.indexOfFirst { it >= t }
          return g.colors[i]
        }
        // Still solid blue a little before the turned start, red right after it.
        assertEquals(-16776961, at(0.15f))
        assertEquals(-16776961, at(0.25f))
        assertEquals(-65536, g.colors[g.stops.lastIndexOf(0.25f)])
      }

      test("a fade is blended premultiplied") {
        val g = Gradient.of(frame("""{"t":"linear","p":[0,0,1,0],"colors":[-1,0]}"""))!!
        assertEquals(Gradient.STEPS + 1, g.colors.size)
        // White fading to transparent black stays white as it fades.
        val mid = g.colors[Gradient.STEPS / 2]
        assertEquals(0xffffff, mid and 0xffffff)
      }
    }
}

private class DisplayListRcFixture {
  val png1 = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))

  val png2 = Base64.getEncoder().encodeToString(byteArrayOf(4, 5, 6))

  fun frame(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
}
