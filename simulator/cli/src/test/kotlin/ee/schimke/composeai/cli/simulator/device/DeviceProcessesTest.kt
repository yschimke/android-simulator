package ee.schimke.composeai.cli.simulator.device

import ee.schimke.composeai.cli.simulator.ApkFormFactor
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** `app_process` in the device's shell, over a process that answers as the simulator does. */
class DeviceProcessesTest {

  @Test
  fun `the arguments are app_process's`() {
    val env = mapOf("CLASSPATH" to "/data/local/tmp/a.jar:/data/local/tmp/b.jar")
    val plain = AppProcessOptions.parse(listOf("/", "com.example.Main", "-p", "9"), env)
    assertEquals(listOf("/data/local/tmp/a.jar", "/data/local/tmp/b.jar"), plain.classPath)
    assertEquals("com.example.Main", plain.mainClass)
    assertEquals(listOf("-p", "9"), plain.arguments)
    assertEquals("app_process", plain.name)

    val named =
      AppProcessOptions.parse(
        listOf("-Djava.class.path=/sdcard/c.dex", "/system/bin", "--nice-name=srv", "a/Main"),
        env,
      )
    assertEquals(listOf("/sdcard/c.dex"), named.classPath)
    assertEquals("a.Main", named.mainClass)
    assertEquals("srv", named.name)
    assertFailsWith<IllegalArgumentException> { AppProcessOptions.parse(listOf("/"), env) }
  }

  @Test
  fun `a server runs from the file CLASSPATH names, its output and exit the shell's`() =
    withDevice { d ->
      d.push("server.dex", "dex\n035")
      val run = d.shell("CLASSPATH=/data/local/tmp/server.dex app_process / Main 'a b' code=3")
      assertEquals("started\n", run.out)
      assertEquals("warned\n", run.err)
      assertEquals(3, run.exit)

      val start = d.commands("start").single()
      assertEquals("Main", start.getValue("class").jsonPrimitive.content)
      assertEquals(
        listOf("a b", "code=3"),
        start.getValue("arguments").jsonArray.map { it.jsonPrimitive.content },
      )
      val classes = File(start.getValue("classes").jsonArray.single().jsonPrimitive.content)
      assertEquals(
        "dex\n035",
        ZipFile(classes).use { zip ->
          zip.getInputStream(zip.getEntry("classes.dex")).readBytes().decodeToString()
        },
      )
      assertTrue(d.shell("ps -A").out.lines().none { "app_process" in it }, "it has ended")
    }

  @Test
  fun `an exported CLASSPATH reaches the commands after it`() = withDevice { d ->
    d.push("server.dex", "dex\n035")
    val line = "export CLASSPATH=/data/local/tmp/server.dex; exec app_process / Main code=0"
    assertEquals(0, d.shell(line).exit)
    assertEquals(1, d.commands("start").single().getValue("classes").jsonArray.size)
  }

  @Test
  fun `a server in the background is listed and killed`() = withDevice { d ->
    d.push("server.dex", "dex\n035")
    val line = "CLASSPATH=/data/local/tmp/server.dex nohup app_process / Main wait"
    assertEquals(0, d.shell("$line >/dev/null 2>&1 &").exit)
    d.await { d.device.processes.list().isNotEmpty() }
    val pid = d.shell("pidof app_process").out.trim()
    assertTrue("$pid app_process / Main wait\n" in d.shell("ps -A -o PID,ARGS").out)
    assertEquals(0, d.shell("kill -0 $pid").exit)
    assertEquals(0, d.shell("kill -9 $pid").exit)
    assertEquals("137", d.commands("stop").single().getValue("code").jsonPrimitive.content)
    d.await { d.device.processes.list().isEmpty() }
    assertEquals(1, d.shell("kill $pid").exit)

    d.shell("$line >/dev/null 2>&1 &")
    d.await { d.device.processes.list().isNotEmpty() }
    assertEquals(0, d.shell("pkill -f 'app_process.*Main'").exit)
    d.await { d.device.processes.list().isEmpty() }
  }

  @Test
  fun `the client closing the shell ends the server, the end of its input does not`() =
    withDevice { d ->
      d.push("server.dex", "dex\n035")
      val line = "CLASSPATH=/data/local/tmp/server.dex app_process / Main wait"
      val closed = java.util.concurrent.atomic.AtomicBoolean()
      val exit = CompletableFuture<Int>()
      val none = ByteArrayInputStream(ByteArray(0))
      fun start(input: InputStream) {
        val out = ShellOutput(ByteArrayOutputStream(), ByteArrayOutputStream(), closed::get)
        Thread { exit.complete(d.device.shell.run(line, input, out)) }.start()
      }
      start(none)
      d.await { d.commands("input").any { "end" in it } }
      assertEquals(1, d.device.processes.list().size)
      assertTrue(d.commands("stop").isEmpty())
      d.shell("pkill app_process")
      assertEquals(143, exit.get(10, TimeUnit.SECONDS))

      // One whose input had already ended when the client went away.
      start(none)
      d.await { d.commands("input").count { "end" in it } == 2 }
      closed.set(true)
      d.await { d.commands("stop").size == 2 }
      assertEquals("129", d.commands("stop").last().getValue("code").jsonPrimitive.content)

      d.await { d.device.processes.list().isEmpty() }
      assertEquals(1, d.shell("pkill app_process").exit)

      // Ctrl-C in its terminal.
      val sink = ByteArrayOutputStream()
      val typed = ShellOutput(sink, sink, interrupted = { true })
      assertEquals(130, d.device.shell.run(line, none, typed))
    }

  @Test
  fun `a command the server runs is the device's`() = withDevice { d ->
    d.push("server.dex", "dex\n035")
    d.push("note", "hello")
    assertEquals(0, d.shell("CLASSPATH=/data/local/tmp/server.dex app_process / Main child").exit)
    val (output, end) = d.commands("child")
    assertEquals("0", end.getValue("code").jsonPrimitive.content)
    assertEquals("hello", output.text("stdout"))
  }

  @Test
  fun `a command's output comes as it is written, and killing it ends what it runs`() =
    withDevice { d ->
      d.push("server.dex", "dex\n035")
      val exit = CompletableFuture<Int>()
      val line = "CLASSPATH=/data/local/tmp/server.dex app_process / Main nested"
      Thread { exit.complete(d.shell(line).exit) }.start()
      // The server kills it once the program it runs has said that it started.
      d.await { d.commands("stop").isNotEmpty() }
      assertEquals("143", d.commands("stop").single().getValue("code").jsonPrimitive.content)
      d.await { d.device.processes.list().size == 1 }
      d.shell("pkill app_process")
      assertEquals(143, exit.get(10, TimeUnit.SECONDS))
      val said = d.commands("child").mapNotNull { it.text("stdout") }
      assertEquals(listOf("started\n"), said)
    }

  @Test
  fun `input a command does not read keeps no one waiting`() = withDevice { d ->
    d.push("server.dex", "dex\n035")
    val exit = CompletableFuture<Int>()
    val line = "CLASSPATH=/data/local/tmp/server.dex app_process / Main flood"
    Thread { exit.complete(d.shell(line).exit) }.start()
    assertEquals(0, exit.get(10, TimeUnit.SECONDS))
  }

  @Test
  fun `a line typed in a terminal reaches the server, and Ctrl-C ends it`() = withDevice { d ->
    d.push("server.dex", "dex\n035")
    val keys = PipedOutputStream()
    val terminal = PipedInputStream(keys)
    val out = ByteArrayOutputStream()
    val exit = CompletableFuture<Int>()
    DeviceServices(d.device).use { services ->
      Thread { exit.complete(services.interactive(terminal, ShellOutput(out, out))) }.start()
      keys.write("CLASSPATH=/data/local/tmp/server.dex app_process / Main wait\r".toByteArray())
      d.await { d.device.processes.list().isNotEmpty() }
      keys.write("hi\r".toByteArray())
      d.await { d.commands("input").mapNotNull { it.text("data") }.joinToString("") == "hi\r" }
      keys.write(3)
      d.await { d.commands("stop").isNotEmpty() }
      assertEquals("130", d.commands("stop").single().getValue("code").jsonPrimitive.content)
      keys.write("exit\r".toByteArray())
      assertEquals(130, exit.get(10, TimeUnit.SECONDS))
    }
  }

  private fun JsonObject.text(key: String): String? =
    this[key]?.jsonPrimitive?.content?.let {
      java.util.Base64.getDecoder().decode(it).decodeToString()
    }

  private class Run(val exit: Int, val out: String, val err: String)

  private class Rig(val device: VirtualDevice, val log: File) {
    fun push(name: String, content: String) {
      val file = device.storage.resolve("/data/local/tmp/$name")!!
      file.parentFile.mkdirs()
      file.writeText(content)
    }

    fun shell(line: String): Run {
      val out = ByteArrayOutputStream()
      val err = ByteArrayOutputStream()
      val exit = device.shell.run(line, ByteArrayInputStream(ByteArray(0)), ShellOutput(out, err))
      return Run(exit, out.toString(), err.toString())
    }

    fun commands(op: String): List<JsonObject> =
      log
        .readLines()
        .filter { it.isNotBlank() }
        .map { Json.parseToJsonElement(it).jsonObject }
        .filter { it["cmd"]?.jsonPrimitive?.content == "deviceProcess" }
        .filter { it["op"]?.jsonPrimitive?.content == op }

    fun await(condition: () -> Boolean) {
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
      while (!condition()) {
        check(System.nanoTime() < deadline) { "timed out" }
        Thread.sleep(20)
      }
    }
  }

  private fun withDevice(block: (Rig) -> Unit) {
    val dir = Files.createTempDirectory("app-process-test").toFile()
    val log = File(dir, "commands.jsonl").apply { createNewFile() }
    val script = File(dir, "fake_sim.py")
    script.writeText(
      """
      import base64, json, sys

      def send(message):
          print(json.dumps(message), flush=True)

      def text(value):
          return base64.b64encode(value.encode()).decode()

      send({"event": "ready"})
      for raw in sys.stdin:
          if not raw.strip():
              continue
          msg = json.loads(raw)
          with open(sys.argv[1], "a", encoding="utf-8") as fh:
              fh.write(json.dumps(msg) + "\n")
          if msg.get("cmd") == "quit":
              break
          send({"id": msg.get("id"), "ok": True, "result": {}})
          if msg.get("cmd") != "deviceProcess":
              continue
          op, event = msg["op"], {"event": "deviceProcess", "run": msg.get("run")}
          if op == "start":
              send({**event, "kind": "stdout", "data": text("started\n")})
              send({**event, "kind": "stderr", "data": text("warned\n")})
              last = msg["arguments"][-1]
              if last.startswith("code="):
                  send({**event, "kind": "exit", "code": int(last[5:])})
              elif last == "child":
                  command = ["cat", "/data/local/tmp/note"]
                  send({**event, "kind": "child", "child": "c1", "command": command,
                        "environment": {}})
              elif last == "flood":
                  send({**event, "kind": "child", "child": "c1", "command": ["sleep", "20"],
                        "environment": {}})
                  for _ in range(5):
                      send({**event, "kind": "childInput", "child": "c1", "data": text("x" * 50000)})
                  send({**event, "kind": "exit", "code": 0})
              elif last == "nested":
                  command = ["sh", "-c", "app_process / Main wait; echo late"]
                  send({**event, "kind": "child", "child": "c1", "command": command,
                        "environment": {"CLASSPATH": "/data/local/tmp/server.dex"}})
          elif op == "child" and "stdout" in msg:
              if base64.b64decode(msg["stdout"]) == b"started\n":
                  send({**event, "kind": "childInput", "child": "c1", "kill": True})
          elif op == "child" and "code" in msg:
              send({**event, "kind": "exit", "code": 0})
          elif op == "stop":
              send({**event, "kind": "exit", "code": msg["code"]})
      """
        .trimIndent(),
    )
    val device =
      VirtualDevice(
        config =
          VirtualDevice.Config(
            consolePort = 5554,
            avdName = "Test_Phone",
            sdk = 35,
            formFactor = ApkFormFactor.PHONE,
            widthPx = 1080,
            heightPx = 2400,
            densityDpi = 420,
            dir = File(dir, "device"),
            systemApk = File(dir, "system.apk").apply { writeBytes(ByteArray(0)) },
          ),
        simulatorCommand = { listOf("python3", "-u", script.path, log.path) },
        onLine = {},
        log = {},
      )
    try {
      device.start()
      block(Rig(device, log))
    } finally {
      device.stop()
      dir.deleteRecursively()
    }
  }
}
