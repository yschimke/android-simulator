package ee.schimke.composeai.cli.simulator.desktop

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The desk clock's face style: what a face offers, and the choices kept for it. */
val DeskClockStyleTest by testSuite {
  testFixture { DeskClockStyleFixture() } asContextForEach
    {
      test("a face's settings and flavors, from its status") {
        val settings = DeskClockStyle.parseSettings(status)
        assertEquals(listOf("accent", "theme", "ticks"), settings.map { it.id })
        assertEquals("teal", settings[0].value)
        assertEquals(listOf("Amber", "Teal"), settings[0].options.map { it.name })
        // A setting without a display name is called by its id.
        assertEquals("theme", settings[1].name)
        assertEquals(listOf("#FF000000", "#FFFFB300"), settings[1].options.single().colors)
        assertFalse(DeskClockStyle.isOn(settings[2].value))
        assertTrue(DeskClockStyle.isOn("TRUE"))
        assertEquals(
          listOf(DeskClockStyle.Flavor("day", "Day"), DeskClockStyle.Flavor("night", "night")),
          DeskClockStyle.parseFlavors(status),
        )
        assertEquals("accent" to "rose", DeskClockStyle.parseStyle("accent=rose"))
        assertNull(DeskClockStyle.parseStyle("accent"))
        assertNull(DeskClockStyle.parseStyle("=rose"))
      }

      test("choices are applied, kept, and put back on the next start, a launch's winning") {
        val state = File(root, "style.json")
        val watch = Watch(status)
        val style = DeskClockStyle(watch::send, {}, stateFile = state)
        style.start()
        // Nothing chosen yet: nothing sent, the face's own style read.
        assertTrue(watch.configs().isEmpty())
        assertEquals(3, style.settings().size)
        style.choose("accent", "amber")
        style.choose("ticks", "false")
        eventually { watch.configs().size == 2 }
        assertEquals("accent", watch.configs()[0]["configId"]!!.jsonPrimitive.content)
        style.close()

        val again = Watch(status)
        DeskClockStyle(again::send, {}, launchValues = mapOf("accent" to "teal"), stateFile = state)
          .apply { start() }
          .close()
        val values = again.configs().single()["values"]!!.jsonObject
        assertEquals("teal", values["accent"]!!.jsonPrimitive.content)
        assertEquals("false", values["ticks"]!!.jsonPrimitive.content)
      }

      test("a flavor replaces the settings chosen before it, and reset forgets them all") {
        val state = File(root, "flavor.json")
        val watch = Watch(status)
        val style = DeskClockStyle(watch::send, {}, stateFile = state)
        style.start()
        style.choose("accent", "amber")
        style.chooseFlavor("night")
        eventually { watch.configs().size == 2 }
        assertEquals("night", watch.configs()[1]["flavor"]!!.jsonPrimitive.content)
        assertEquals("""{"flavor":"night","values":{}}""", state.readText())
        style.reset()
        eventually { watch.configs().size == 3 }
        assertEquals("true", watch.configs()[2]["reset"]!!.jsonPrimitive.content)
        assertEquals("""{"values":{}}""", state.readText())
        style.close()
      }

      test("a launch's flavor drops the menu's settings, keeping the launch's own") {
        val state = File(root, "launch-flavor.json")
        state.writeText("""{"values":{"accent":"amber","ticks":"false"}}""")
        val watch = Watch(status)
        DeskClockStyle(
            watch::send,
            {},
            launchValues = mapOf("ticks" to "true"),
            launchFlavor = "night",
            stateFile = state,
          )
          .apply { start() }
          .close()
        val config = watch.configs().single()
        assertEquals("night", config["flavor"]!!.jsonPrimitive.content)
        assertEquals(
          mapOf("ticks" to "true"),
          config["values"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content },
        )
      }
    }
}

private class DeskClockStyleFixture {
  val root: File = Files.createTempDirectory("style").toFile()

  val status =
    Json.parseToJsonElement(
        """
        {"configurations":[
          {"id":"accent","kind":"LIST","displayName":"Accent","defaultValue":"amber","value":"teal",
           "options":[{"id":"amber","displayName":"Amber"},{"id":"teal","displayName":"Teal"}]},
          {"id":"theme","kind":"COLOR","displayName":"","defaultValue":"0","value":"0",
           "options":[{"id":"0","displayName":"Night","colors":["#FF000000","#FFFFB300"]}]},
          {"id":"ticks","kind":"BOOLEAN","displayName":"Hour ticks","defaultValue":"true","value":"false",
           "options":[{"id":"true","displayName":"true"},{"id":"false","displayName":"false"}]}],
         "flavor":"day","flavors":[{"id":"day","displayName":"Day"},{"id":"night"}]}
        """,
      )
      .jsonObject

  fun eventually(condition: () -> Boolean) {
    val until = System.currentTimeMillis() + 5_000
    while (!condition() && System.currentTimeMillis() < until) Thread.sleep(20)
    assertTrue(condition(), "not within 5 s")
  }
}

private class Watch(val status: JsonObject) {
  val configs = mutableListOf<JsonObject>()

  fun send(command: JsonObject): CompletableFuture<JsonObject> {
    if (command["op"]?.jsonPrimitive?.content == "config")
      synchronized(configs) { configs += command }
    return CompletableFuture.completedFuture(
      if (command["op"]?.jsonPrimitive?.content == "status") status else JsonObject(emptyMap()),
    )
  }

  fun configs() = synchronized(configs) { configs.toList() }
}
