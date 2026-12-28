package ee.schimke.composeai.simulator.scenario

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

val SimulatorThreadsTest by testSuite {
  test("a jvms threads are dumped with where each is stuck") {
    val dir = Files.createTempDirectory("threads").toFile()
    // A JVM whose main thread waits in a method of its own, as a hung simulator's would.
    File(dir, "Stuck.java")
      .writeText(
        """
        public class Stuck {
          public static void main(String[] args) throws Exception {
            System.out.println("waiting");
            waitHere();
          }
          static void waitHere() throws Exception { Thread.sleep(120_000); }
        }
        """
          .trimIndent(),
      )
    val java = File(System.getProperty("java.home"), "bin/java").path
    val process = ProcessBuilder(java, File(dir, "Stuck.java").path).start()
    try {
      // Once it says so, it is in waitHere.
      assertEquals("waiting", process.inputReader().readLine())
      val file = File(dir, "threads.txt")
      assertTrue(SimulatorThreads.dump(file, listOf(process.toHandle()), nativeStacks = false))
      val text = file.readText()
      assertTrue("===== pid ${process.pid()}" in text, text)
      assertTrue("Stuck.waitHere" in text, text)
    } finally {
      process.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
      dir.deleteRecursively()
    }
  }

  test("no jvm no file") {
    val file = File(Files.createTempDirectory("threads").toFile(), "threads.txt")
    assertFalse(SimulatorThreads.dump(file, emptyList()))
    assertFalse(file.exists())
  }

  test("the first failed step alone dumps the threads and the report names the file") {
    val reportDir = Files.createTempDirectory("scenario").toFile()
    val dumps = mutableListOf<File>()
    val report =
      ScenarioRunner.execute(
        spec =
          ScenarioRunner.ScenarioSpec(
            name = "stuck",
            steps =
              listOf(
                buildJsonObject { put("cmd", "home") },
                buildJsonObject { put("cmd", "hang") },
                buildJsonObject { put("cmd", "hang") },
              ),
          ),
        reportDir = reportDir,
        transport = HangingTransport(),
        threadDump = { file ->
          dumps += file
          file.writeText("threads")
          true
        },
      )
    try {
      assertFalse(report.passed)
      assertEquals(listOf(File(reportDir, "threads-step2.txt")), dumps)
      assertEquals(listOf(null, "threads-step2.txt", null), report.steps.map { it.threads })
      val steps =
        report.reportFile
          .readText()
          .let { kotlinx.serialization.json.Json.parseToJsonElement(it) }
          .jsonObject
          .getValue("steps")
          .jsonArray
      assertEquals("threads-step2.txt", steps[1].jsonObject["threads"]?.jsonPrimitive?.content)
      assertNull(steps[0].jsonObject["threads"])
    } finally {
      reportDir.deleteRecursively()
    }
  }
}

/** A simulator whose `hang` never answers in time; everything else succeeds. */
private class HangingTransport : ScenarioRunner.Transport {
  override fun awaitReady(expectedDevices: Int, timeoutMs: Long) {}

  override fun send(command: JsonObject, timeoutMs: Long): JsonObject =
    when ((command["cmd"] as? JsonPrimitive)?.contentOrNull) {
      "hang" -> throw IllegalStateException("timed out waiting for reply to $command")
      else ->
        buildJsonObject {
          put("ok", true)
          put("result", buildJsonObject {})
        }
    }

  override fun events(): List<JsonObject> = emptyList()

  override fun close() {}
}
