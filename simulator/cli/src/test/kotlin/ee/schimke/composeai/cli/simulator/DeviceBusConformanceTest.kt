package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.launch.DataLayerHub
import ee.schimke.composeai.simulator.launch.LaunchManifest
import ee.schimke.composeai.simulator.world.ThermalService
import ee.schimke.composeai.simulator.world.World
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * The device bus's conformance peer (docs/design/SIMULATOR_WIRE_CONTRACTS.md): a plain-Python node
 * (`clients/python/android_simulator/devicebus.py`, run by
 * `clients/python/tests/conformance_peer.py`) on a real hub with the real world, as a device runs
 * them. It reaches the world's ThermalService over `binder-wire/1`, exports a listener the world
 * calls back, and hears UNKNOWN_TRANSACTION for an op the world does not handle. With jsonschema
 * installed, it also checks every frame it sent and read against docs/schema. Skipped without
 * python3.
 */
val DeviceBusConformanceTest by testSuite {
  testFixture { DeviceBusConformanceFixture() } asContextForEach
    {
      test("a peer in plain Python speaks the device bus with the world") {
        val python = listOf("python3", "python").firstOrNull(::runs)
        assumeTrue(python != null, "no python3 here")
        val thermal = ThermalService()
        DataLayerHub().start().use { hub ->
          World(listOf(thermal)).connect(hub.port.toString()).use {
            // The peer learns where to join as any host that is not a simulator JVM does: from its
            // sim-launch/1 manifest.
            val manifest = File.createTempFile("conformance", ".json").apply { deleteOnExit() }
            LaunchManifest(
                packageName = "com.example.conformance",
                device = "phone",
                bus = LaunchManifest.Bus(hub.port.toString()),
              )
              .writeTo(manifest)
            val peer =
              ProcessBuilder(
                  python,
                  "-I",
                  File(repo, "clients/python/tests/conformance_peer.py").path,
                  manifest.path,
                  File(repo, "clients/python").path,
                  repo.path,
                )
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start()
            try {
              val lines = peer.inputStream.bufferedReader()
              fun next(step: String): JsonObject {
                val line = lines.readLine() ?: error("the peer ended before $step")
                val json = Json.parseToJsonElement(line).jsonObject
                assertEquals(step, json.getValue("step").jsonPrimitive.content, line)
                return json
              }

              val services = next("services")
              assertEquals("binder-wire/1", services.getValue("protocol").jsonPrimitive.content)
              // It learned what the world speaks from the world's answer to its hello.
              assertEquals("[\"binder-wire/1\"]", services.getValue("speaks").toString())
              assertEquals(
                ThermalService.STATUS_NONE,
                next("status").getValue("status").jsonPrimitive.int,
              )

              val registered = next("registered")
              assertEquals("true", registered.getValue("registered").toString())
              assertEquals(
                ThermalService.STATUS_NONE,
                registered.getValue("status").jsonPrimitive.int,
              )
              assertEquals(1, registered.getValue("oneway").jsonPrimitive.int)

              thermal.setStatus(ThermalService.STATUS_SEVERE)
              assertEquals(
                ThermalService.STATUS_SEVERE,
                next("changed").getValue("status").jsonPrimitive.int,
              )
              assertEquals(-74, next("unknown").getValue("code").jsonPrimitive.int)

              val violations = next("checked").getValue("violations")
              if (violations !is JsonNull) assertEquals(JsonArray(emptyList()), violations)
              next("done")
              assertEquals(true, peer.waitFor(10, TimeUnit.SECONDS), "the peer did not end")
              assertEquals(0, peer.exitValue())
            } finally {
              peer.destroyForcibly()
            }
          }
        }
      }
    }
}

private class DeviceBusConformanceFixture {
  val repo: File =
    generateSequence(File("").absoluteFile) { it.parentFile }
      .first { File(it, "clients/python/tests/conformance_peer.py").isFile }

  fun runs(command: String): Boolean = runCatching {
    ProcessBuilder(command, "--version")
      .redirectErrorStream(true)
      .start()
      .waitFor(10, TimeUnit.SECONDS)
  }
    .getOrDefault(false)
}
