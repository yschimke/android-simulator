package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The repository's shared fixtures (`fixtures/`): each resolves as `--state` does, alone and
 * included from another directory, and the scripts its peers and services run exist.
 */
val SharedFixturesTest by testSuite {
  testFixture { SharedFixturesFixture() } asContextForEach
    {
      test("every fixture resolves") {
        assertTrue(fixtures.size >= 9, "fixtures found: $fixtures")
        for (file in fixtures) {
          val resolved = StateFiles.resolve(listOf(file))
          val state = Json.parseToJsonElement(resolved.state!!).jsonObject
          for (peer in state["peer"]?.jsonArray.orEmpty()) checkPeer(file, peer.jsonObject)
          // A location route file resolves against the fixture's own directory.
          for (location in state["location"]?.jsonArray.orEmpty()) {
            val route = location.jsonObject["route"]?.jsonPrimitive?.content ?: continue
            if (route in setOf("run", "cycle", "drive")) continue
            assertTrue(File(route).isAbsolute && File(route).isFile, "$file: route $route")
          }
          for (service in resolved.services) {
            assertTrue(service.dir.isDirectory, "$file: ${service.name}'s dir ${service.dir}")
            for (step in service.setup) checkScript(file, service.dir, step)
          }
        }
      }

      test("a fixture is usable unchanged from another directory") {
        val app = kotlin.io.path.createTempDirectory("app").toFile().apply { deleteOnExit() }
        val own =
          File(app, "simulator/fixtures/pool.yaml").apply {
            parentFile.mkdirs()
            writeText(
              """
          include:
            - ${File(root, "headphones.yaml").path}
            - ${File(root, "oauth/script.yaml").path}
          battery: { level: 40, plugged: none }
          """
                .trimIndent(),
            )
          }
        val resolved = StateFiles.resolve(listOf(own))
        val state = Json.parseToJsonElement(resolved.state!!).jsonObject
        assertEquals(mapOf("--browser" to listOf("script")), resolved.launch)
        assertEquals(
          listOf("headset", "oauth"),
          state["peer"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content },
        )
        // Each peer runs from the fixture's own directory, not the including file's.
        assertEquals(
          listOf(root.canonicalPath, root.canonicalPath),
          state["peer"]!!.jsonArray.map {
            File(it.jsonObject["dir"]!!.jsonPrimitive.content).canonicalPath
          },
        )
        assertEquals(listOf("connect"), state.ops("bluetooth"))
        assertEquals(listOf("attach"), state.ops("usb"))
      }

      test("home assistant sign in starts the instance and the scripted browser") {
        val resolved = StateFiles.resolve(listOf(File(root, "home-assistant/sign-in.yaml")))
        assertEquals(listOf("homeassistant"), resolved.services.map { it.name })
        val ha = resolved.services.single()
        assertEquals(File(root, "home-assistant").canonicalFile, ha.dir.canonicalFile)
        assertTrue(File(ha.dir, "configuration.yaml").isFile)
        assertEquals(mapOf("--browser" to listOf("script")), resolved.launch)
      }
    }
}

private class SharedFixturesFixture {
  val root: File =
    generateSequence(File("").absoluteFile) { it.parentFile }
      .first { File(it, "fixtures/README.md").isFile }
      .resolve("fixtures")

  /** Every fixture document: the files that declare the state schema. */
  val fixtures: List<File> =
    root
      .walkTopDown()
      .filter { it.isFile && it.extension in setOf("yaml", "yml", "json") }
      .filter { it.readText().contains("android-simulator-state/v1") }
      .sortedBy { it.path }
      .toList()

  fun JsonObject.ops(section: String): List<String> =
    (this[section] as JsonArray).map { it.jsonObject["op"]!!.jsonPrimitive.content }

  fun checkPeer(file: File, peer: JsonObject) {
    val dir = File(peer["dir"]!!.jsonPrimitive.content)
    assertTrue(dir.isDirectory, "$file: peer dir $dir")
    checkScript(file, dir, peer["command"]!!.jsonArray.map { it.jsonPrimitive.content })
  }

  /** A `python3 script.py …` step names a script that exists, relative to [dir]. */
  fun checkScript(file: File, dir: File, argv: List<String>) {
    if (argv.firstOrNull() != "python3") return
    val script = File(dir, argv[1])
    assertTrue(script.isFile, "$file: $script is missing")
  }
}
