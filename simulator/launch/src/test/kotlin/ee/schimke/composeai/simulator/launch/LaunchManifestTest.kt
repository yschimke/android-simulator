package ee.schimke.composeai.simulator.launch

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.serialization.json.Json

val LaunchManifestTest by testSuite {
  testFixture { LaunchManifestFixture() } asContextForEach
    {
      test("its document reads back as it was") {
        assertEquals("com.example.mail:sync", manifest.address)
        assertEquals(manifest, LaunchManifest.parse(manifest.toJson().toString()))
        val alone = LaunchManifest("com.example.solo", "watch")
        assertEquals(alone, LaunchManifest.parse(alone.toJson().toString()))
        assertEquals("com.example.solo", alone.address)
      }

      test("its properties are the ones a simulator JVM reads") {
        val properties = manifest.properties()
        assertEquals("4100", properties[SimulatorJvm.PROPERTY_DEVICE_BUS])
        assertEquals("/apks/files.apk", properties[SimulatorJvm.PROPERTY_DEVICE_PEERS])
        assertEquals("/tmp/sdcard", properties[SimulatorJvm.PROPERTY_DEVICE_SDCARD])
        assertEquals("true", properties[SimulatorJvm.PROPERTY_NO_LAUNCH])
        assertEquals("true", properties[LaunchManifest.PROPERTY_WORLD])
        assertEquals(
          "com.example.mail,com.example.mail:sync",
          properties[SimulatorJvm.PROPERTY_PROCESSES],
        )
        assertEquals("com.example.mail:sync", properties[SimulatorJvm.PROPERTY_PROCESS])
        assertEquals("phone-sim", properties[SimulatorJvm.PROPERTY_DATALAYER_NODE])
        assertEquals("Simulated Phone", properties[SimulatorJvm.PROPERTY_DATALAYER_NAME])
        assertEquals(null, properties[SimulatorJvm.PROPERTY_DEVICE_ONE_PROCESS])
      }

      test("it is the document the contract's example shows") {
        // fixtures/wire/sim-launch.json is validated against docs/schema/sim-launch.schema.json by
        // fixtures/test_wire.py, so the two together pin the document to the schema.
        val example = File("../../fixtures/wire/sim-launch.json").readText()
        assertEquals(Json.parseToJsonElement(example), manifest.toJson())
        assertEquals(manifest, LaunchManifest.parse(example))
      }

      test("another protocol's document is refused") {
        assertFailsWith<IllegalArgumentException> {
          LaunchManifest.parse("""{"protocol":"sim-launch/2","package":"a","device":"phone"}""")
        }
      }
    }
}

private class LaunchManifestFixture {
  val manifest =
    LaunchManifest(
      packageName = "com.example.mail",
      device = "phone",
      bus =
        LaunchManifest.Bus(
          hub = "4100",
          peers = listOf(File("/apks/files.apk")),
          sdcard = File("/tmp/sdcard"),
          background = true,
          world = true,
        ),
      processes =
        LaunchManifest.Processes(
          listOf("com.example.mail", "com.example.mail:sync"),
          "com.example.mail:sync",
          File("/d"),
        ),
      dataLayer = LaunchManifest.DataLayer.of("4200", "phone"),
    )
}
