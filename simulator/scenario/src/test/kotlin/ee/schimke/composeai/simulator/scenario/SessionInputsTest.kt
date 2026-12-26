package ee.schimke.composeai.simulator.scenario

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** What the others in a session are told that someone did. */
val SessionInputsTest by testSuite {
  testFixture { SessionInputsFixture() } asContextForEach
    {
      test("a touch is told once, as what it made") {
        assertNull(told("""{"cmd":"touch","action":"down","x":10,"y":20}"""))
        assertEquals(
          json("""{"cmd":"tap","x":10.0,"y":20.0}"""),
          told("""{"cmd":"touch","action":"up","x":12,"y":20}"""),
        )
        told("""{"cmd":"touch","action":"down","x":10,"y":20}""")
        now += 700
        assertEquals(
          json("""{"cmd":"longPress","x":10.0,"y":20.0}"""),
          told("""{"cmd":"touch","action":"up","x":10,"y":20}"""),
        )
        told("""{"cmd":"touch","action":"down","x":10,"y":20}""")
        assertNull(told("""{"cmd":"touch","action":"move","x":10,"y":90}"""))
        assertEquals(
          json("""{"cmd":"swipe","x1":10.0,"y1":20.0,"x2":10.0,"y2":200.0}"""),
          told("""{"cmd":"touch","action":"up","x":10,"y":200}"""),
        )
      }

      test("a tap is timed by the client's clock where it says, however late its end arrives") {
        told("""{"cmd":"touch","action":"down","x":1,"y":1,"t":1000}""")
        now += 900
        assertEquals(
          json("""{"cmd":"tap","x":1.0,"y":1.0}"""),
          told("""{"cmd":"touch","action":"up","x":1,"y":1,"t":1080}"""),
        )
      }

      test("two drivers' touches are kept apart, and a cancelled one is not told") {
        told("""{"cmd":"touch","action":"down","x":1,"y":1}""", who = "a")
        told("""{"cmd":"touch","action":"down","x":500,"y":500}""", who = "b")
        assertEquals(
          json("""{"cmd":"tap","x":1.0,"y":1.0}"""),
          told("""{"cmd":"touch","action":"up","x":1,"y":1}""", who = "a"),
        )
        assertNull(told("""{"cmd":"touch","action":"cancel"}""", who = "b"))
        assertNull(told("""{"cmd":"touch","action":"up","x":500,"y":500}""", who = "b"))
      }

      test("typed text is told by its length only") {
        assertEquals(
          json("""{"cmd":"text","length":7}"""),
          told("""{"cmd":"text","text":"hunter2"}"""),
        )
      }

      test("a tap by selector says where it landed") {
        assertEquals(
          json("""{"cmd":"tap","text":"Save","x":5,"y":6}"""),
          told("""{"cmd":"tap","text":"Save"}""", result = """{"x":5,"y":6}"""),
        )
      }

      test("reads and unlisted commands are not told, and a setting is when it is set") {
        assertNull(told("""{"cmd":"screenshot"}"""))
        assertNull(told("""{"cmd":"location","lat":51.5,"lon":0.1}"""))
        assertNull(told("""{"cmd":"rotate"}"""))
        assertEquals(
          json("""{"cmd":"rotate","value":"landscape"}"""),
          told("""{"cmd":"rotate","value":"landscape"}"""),
        )
      }
    }
}

private class SessionInputsFixture {
  var now = 0L

  val inputs = SessionInputs { now }

  fun json(text: String) = Json.parseToJsonElement(text).jsonObject

  fun told(message: String, who: String = "a", result: String? = null) =
    inputs.describe(who, "phone", json(message), result?.let(::json))?.let(::JsonObject)
}
