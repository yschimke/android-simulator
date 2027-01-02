package ee.schimke.composeai.cli.simulator.aglose

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The bridge's `composition`, `theme` and `leaks`, on answers in apksim's shapes. */
val AgloseInspectTest by testSuite {
  testFixture { AgloseInspectFixture() } asContextForEach
    {
      test("composables nest by their callers and take the bounds of what they lay out") {
        val answer =
          AgloseInspect.composition(
            json(
              tree(
                """"names":"on"""",
                """$calls,"counts":{"g1":[2,0],"g4":[5,1]}""",
                """{"type":"compose","call":"g3","bounds":[10,10,200,60],"children":[
              {"type":"compose","call":"g4","bounds":[10,10,90,40]},
              {"type":"compose","call":"g4","bounds":[100,20,220,50]}]}""",
                """{"type":"compose","call":"g5","placed":false,"bounds":[0,0,50,50]}""",
              ),
            ),
            countingSince = 7,
          )
        assertEquals(true, answer.boolean("named"))
        assertEquals(true, answer.boolean("counting"))
        val root = answer.list("roots").single()
        assertEquals("AndroidComposeView", root.string("name"))
        val theme = root.list("children").single()
        assertEquals("ShopTheme", theme.string("name"))
        assertEquals(12, theme.int("line"))
        assertEquals(2, theme.int("count"))
        assertEquals(listOf(10, 10, 220, 60), theme.bounds())
        // The nameless call between them is left out; an inline one composes with its caller.
        val row = theme.list("children").single()
        assertEquals("Row", row.string("name"))
        assertNull(row["count"])
        assertNull(row["lib"])
        val text = row.list("children").single()
        assertEquals(listOf(10, 10, 220, 50), text.bounds())
        assertEquals(true, text.boolean("lib"))
        assertEquals(5, text.int("count"))
      }

      test("the first composition turns names on, waits for them and says how to get them") {
        var names = "off"
        var pending = 2
        val app = AgloseInspectFakeApp {
          when (it) {
            "ui names on" -> "{}".also { names = "on" }
            "ui tree" ->
              tree(""""names":"$names","namesPending":${names == "on" && pending-- > 0}""", "")
            else -> "{}"
          }
        }
        val inspect = AgloseInspect { app }
        val answer = inspect.handle("composition", json("{}"))
        assertEquals(false, answer.boolean("named"))
        assertTrue("recreate" in answer.string("note")!!)
        assertEquals(listOf("ui tree", "ui names on") + List(3) { "ui tree" }, app.sent.toList())
      }

      test("counting starts afresh, and ends with the app") {
        val app = AgloseInspectFakeApp {
          if (it == "ui tree") tree(""""names":"on"""", "") else "{}"
        }
        val inspect = AgloseInspect { app }
        assertNotNull(inspect.handle("composition", json("""{"count":true}"""))["countingSince"])
        assertEquals(listOf("ui recompositions on", "ui recompositions reset"), app.sent.take(2))
        assertEquals(true, inspect.handle("composition", json("{}")).boolean("counting"))
        inspect.started()
        assertEquals(false, inspect.handle("composition", json("{}")).boolean("counting"))
      }

      test("an analysis is answered, reported and remembered, and its dump goes") {
        val leaks = leaks { leak }
        val answer = leaks.handle(json("""{"op":"analyze","wait":true}"""))
        assertEquals(true, answer.boolean("analyzed"))
        assertEquals("leaks", events.remove().string("event"))
        assertTrue(!dumps.single().exists() && !dumps.single().parentFile.exists())
        val status = leaks.handle(json("{}"))
        assertEquals(1, status.int("analyses"))
        assertEquals("s", status.list("leaks").single().string("signature"))
        assertEquals(emptyList(), status.list("retained"))
        // Nothing more to analyse is not an analysis.
        val next = leaks.handle(json("""{"op":"analyze","wait":true}"""))
        assertEquals(false, next.boolean("analyzed"))
        assertEquals(1, leaks.handle(json("{}")).int("analyses"))
        leaks.handle(json("""{"op":"clear"}"""))
        assertEquals(emptyList(), leaks.handle(json("{}")).list("leaks"))
        assertFailsWith<IllegalArgumentException> { leaks.handle(json("""{"op":"nope"}""")) }
      }

      test(
        "a watched app is analysed by itself, and a failure is not tried again until more leaks",
      ) {
        val leaks = leaks(auto = true) { error("no heap") }
        leaks.look()
        val failed = assertNotNull(events.poll(10, TimeUnit.SECONDS))
        assertEquals("no heap", failed.string("error"))
        fun settled() {
          while (leaks.handle(json("{}")).boolean("analyzing") == true) Thread.sleep(5)
        }
        settled()
        leaks.look()
        assertEquals(1, dumps.size)
        retained = listOf(4, 9)
        leaks.look()
        assertNotNull(events.poll(10, TimeUnit.SECONDS))
        assertEquals(2, dumps.size)
      }
    }
}

private class AgloseInspectFixture {
  fun json(text: String) = Json.parseToJsonElement(text).jsonObject

  fun JsonObject.list(name: String) = getValue(name).jsonArray.map { it.jsonObject }

  fun tree(compose: String, host: String, vararg nodes: String) =
    """{"compose":{$compose},"windows":[{"type":"window","bounds":[0,0,800,1000],"children":[
      {"type":"view","class":"androidx.compose.ui.platform.AndroidComposeView",
       "bounds":[0,0,800,1000],"compose":{$host},"children":[${nodes.joinToString()}]}]}]}"""

  val calls =
    """"calls":{
      "g1":{"name":"ShopTheme","file":"Main.kt","line":12,"pkg":"com.shop","scope":true},
      "g2":{"scope":true,"parent":"g1"},
      "g3":{"name":"Row","file":"Main.kt","line":14,"pkg":"com.shop","inline":true,"parent":"g2"},
      "g4":{"name":"Text","file":"Button.kt","line":9,"pkg":"androidx.compose.material3","scope":true,"parent":"g3"},
      "g5":{"name":"Hidden","scope":true,"parent":"g2"}}"""

  fun JsonObject.bounds() = getValue("bounds").jsonArray.map { it.jsonPrimitive.content.toInt() }

  val events = LinkedBlockingQueue<JsonObject>()

  var retained = listOf(4)

  val leaky = AgloseInspectFakeApp {
    when {
      it == "plugin inspect leaks" ->
        """{"retained":[${retained.joinToString { k -> """{"key":$k,"className":"A"}""" }}],"pending":0}"""
      it.startsWith("plugin inspect leaks dump ") && retained.isEmpty() -> """{"retained":0}"""
      it.startsWith("plugin inspect leaks dump ") -> {
        File(it.split(' ')[4]).writeText("heap")
        """{"retained":1,"path":"x","bytes":4,"ms":3,"watchClass":"W"}"""
      }
      it == "plugin inspect leaks clear retained" -> "{}".also { retained = emptyList() }
      else -> "{}"
    }
  }

  val dumps = CopyOnWriteArrayList<File>()

  fun leaks(auto: Boolean = false, found: () -> Map<String, Any?>) =
    AgloseLeaks(
      { events += it },
      { path, watch ->
        assertEquals("W", watch)
        dumps += File(path).also { assertEquals("heap", it.readText()) }
        found()
      },
      auto,
    ) {
      leaky
    }

  val leak =
    mapOf(
      "applicationLeaks" to listOf(mapOf("signature" to "s", "className" to "A", "count" to 1)),
      "libraryLeaks" to emptyList<Any>(),
    )
}

private class AgloseInspectFakeApp(val answer: (String) -> String) : AgloseApp {
  val sent = CopyOnWriteArrayList<String>()

  override fun command(line: String): String {
    sent += line
    return answer(line)
  }

  override fun shell(command: List<String>) = "ok"

  override fun info() = throw UnsupportedOperationException()

  override fun screenshot() = throw UnsupportedOperationException()

  override fun frames() = throw UnsupportedOperationException()

  override val pid = 1L
  override val exit = CompletableFuture<AgloseApp.Exit>()

  override fun close() {}
}
