package ee.schimke.composeai.cli.simulator.aglose

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/** The session page's touches as apksim's ([AgloseTouch]). */
val AgloseTouchTest by testSuite {
  testFixture { AgloseTouchFixture() } asContextForEach
    {
      test("one finger, whose times and past places are the page's") {
        assertEquals("touch down 100 900", line(""""action":"down","x":100.4,"y":900,"t":5"""))
        assertEquals(
          "touch move 100 700",
          line(""""action":"move","x":100,"y":700,"t":30,"history":[[100,800,20]]"""),
        )
        assertEquals("touch up 100 700", line(""""action":"up","x":100,"y":700,"t":40"""))
      }

      test("a pinch moves both fingers in one event") {
        line(""""action":"down","x":100,"y":900""")
        val both = """"pointers":[{"id":0,"x":100,"y":900},{"id":1,"x":300,"y":950}]"""
        assertEquals(
          "touch second-down 300 950 1",
          line(""""action":"pointerDown","pointerIndex":1,$both"""),
        )
        assertEquals("touch move 100 900 1 300 950", line(""""action":"move",$both"""))
        assertEquals(
          "touch second-up 300 950 1",
          line(""""action":"pointerUp","pointerIndex":1,$both"""),
        )
        assertEquals(
          "touch up 100 900",
          line(""""action":"up","pointers":[{"id":0,"x":100,"y":900}]"""),
        )
      }

      test("the first finger lifted ends it for the others") {
        line(""""action":"down","x":100,"y":900""")
        val both = """"pointers":[{"id":0,"x":100,"y":900},{"id":1,"x":300,"y":950}]"""
        line(""""action":"pointerDown","pointerIndex":1,$both""")
        assertEquals("touch up 100 900", line(""""action":"pointerUp","pointerIndex":0,$both"""))
        val left = """"pointers":[{"id":1,"x":300,"y":950}]"""
        assertNull(line(""""action":"move",$left"""))
        assertNull(line(""""action":"up",$left"""))
        assertEquals("touch down 5 6", line(""""action":"down","x":5,"y":6"""))
      }

      test("an action it does not know is refused by name") {
        val e =
          assertFailsWith<IllegalArgumentException> { line(""""action":"hover","x":1,"y":2""") }
        assertContains(e.message!!, "not hover")
      }
    }
}

private class AgloseTouchFixture {
  val touch = AgloseTouch()

  fun line(fields: String) = touch.line(Json.parseToJsonElement("{$fields}").jsonObject)
}
