package ee.schimke.composeai.cli.simulator.desktop

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

val DescribedJsonTest by testSuite {
  test("nested maps and lists stay JSON") {
    val json =
      describedJson(
          mapOf(
            "view" to "3d",
            "orbit" to mapOf("yaw" to -28f, "pitch" to 14f, "zoom" to 1f),
            "sizes" to listOf(1, 2),
            "on" to true,
            "none" to null,
          ),
        )
        .jsonObject
    assertEquals(-28.0, json["orbit"]!!.jsonObject["yaw"]!!.jsonPrimitive.double)
    assertEquals(
      """{"view":"3d","orbit":{"yaw":-28.0,"pitch":14.0,"zoom":1.0},"sizes":[1,2],"on":true,"none":null}""",
      Json.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), json),
    )
  }
}
