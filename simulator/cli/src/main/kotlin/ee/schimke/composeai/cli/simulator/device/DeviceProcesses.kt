package ee.schimke.composeai.cli.simulator.device

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** `app_process`'s arguments. */
internal class AppProcessOptions(
  /** The files its classes are in: `CLASSPATH`, or `-Djava.class.path`. */
  val classPath: List<String>,
  val properties: Map<String, String>,
  val mainClass: String,
  /** `--nice-name`, or `app_process`. */
  val name: String,
  val arguments: List<String>,
) {
  companion object {
    private const val CLASS_PATH = "java.class.path"

    /**
     * [args] of `app_process [java-options] cmd-dir [options] start-class-name [args]`; throws
     * [IllegalArgumentException] with what is wrong.
     */
    fun parse(args: List<String>, environment: Map<String, String>): AppProcessOptions {
      val properties = linkedMapOf<String, String>()
      var name = "app_process"
      var i = 0
      while (i < args.size && args[i].startsWith("-")) {
        val option = args[i++]
        if (option.startsWith("-D")) {
          properties[option.drop(2).substringBefore('=')] = option.substringAfter('=', "")
        } else if (option == "-cp" || option == "-classpath") {
          properties[CLASS_PATH] =
            args.getOrNull(i++) ?: throw IllegalArgumentException("$option takes a path")
        }
      }
      i++ // The parent directory, which nothing reads.
      while (i < args.size && args[i].startsWith("--")) {
        val option = args[i++]
        if (option == "--zygote") throw IllegalArgumentException("--zygote is not supported")
        if (option.startsWith("--nice-name=")) name = option.substringAfter('=')
      }
      val mainClass =
        args.getOrNull(i) ?: throw IllegalArgumentException("no class name or --zygote supplied.")
      val path = properties[CLASS_PATH] ?: environment["CLASSPATH"].orEmpty()
      return AppProcessOptions(
        path.split(':').filter { it.isNotEmpty() },
        properties,
        mainClass.replace('/', '.'),
        name,
        args.drop(i + 1),
      )
    }
  }
}

/**
 * `app_process`: the `main` of a class in a file pushed to the device, run in the simulator's JVM
 * beside the app (its `deviceProcess` command). A device tool starts its server this way, with no
 * APK to install.
 */
internal class DeviceProcesses(private val device: VirtualDevice) {

  /** One running process, by the pid `ps` lists. */
  class Running(val pid: Long, val run: String, val name: String, val commandLine: String)

  private class Event(val kind: String, val json: JsonObject)

  private val events = ConcurrentHashMap<String, LinkedBlockingQueue<Event>>()
  private val running = ConcurrentHashMap<Long, Running>()
  // Above any pid of the host's, which the simulator's own processes answer with.
  private val pids = AtomicLong(FIRST_PID)

  fun list(): List<Running> = running.values.sortedBy { it.pid }

  /** Whether [line] is an event of a process started here, which it hands to its shell. */
  fun offer(line: String): Boolean {
    if (!line.contains("\"deviceProcess\"")) return false
    val json =
      runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: return false
    if (json.string("event") != "deviceProcess") return false
    val queue = events[json.string("run")] ?: return false
    queue.put(Event(json.string("kind").orEmpty(), json))
    return true
  }

  /** `kill <pid>`; false when there is no such process. */
  fun kill(pid: Long, signal: Int = SIGTERM): Boolean {
    val process = running[pid] ?: return false
    stop(process.run, signal)
    return true
  }

  private fun stop(run: String, signal: Int) {
    device
      .simulator()
      .request(
        "deviceProcess",
        "op" to JsonPrimitive("stop"),
        "run" to JsonPrimitive(run),
        "code" to JsonPrimitive(128 + signal),
      )
  }

  /** Runs `app_process [args]` until it exits, or the client goes away. */
  fun run(
    args: List<String>,
    environment: Map<String, String>,
    stdin: InputStream,
    out: ShellOutput,
  ): Int {
    val options =
      try {
        AppProcessOptions.parse(args, environment)
      } catch (e: IllegalArgumentException) {
        return out.fail("Error: ${e.message}")
      }
    val files = mutableListOf<File>()
    for (path in options.classPath) {
      // The framework's own jars are the simulator's already.
      if (path.startsWith("/system/") || path.startsWith("/apex/")) continue
      val file = device.storage.readable(path)?.takeIf { it.isFile }
      if (file == null) {
        out.err("app_process: $path: No such file or directory")
        continue
      }
      files += file
    }
    val classes = files.map { device.classesOf(it) }
    val pid = pids.incrementAndGet()
    val run = "process-$pid"
    val queue = LinkedBlockingQueue<Event>()
    events[run] = queue
    val children = ConcurrentHashMap<String, Child>()
    val simulator = device.simulator()
    try {
      val properties =
        options.properties + ("java.class.path" to files.joinToString(":") { it.absolutePath })
      simulator.request(
        "deviceProcess",
        "op" to JsonPrimitive("start"),
        "run" to JsonPrimitive(run),
        "class" to JsonPrimitive(options.mainClass),
        "classes" to JsonArray(classes.map { JsonPrimitive(it.absolutePath) }),
        "arguments" to JsonArray(options.arguments.map(::JsonPrimitive)),
        "properties" to strings(properties),
        "environment" to strings(environment),
        "files" to strings(device.storage.areas().mapValues { it.value.absolutePath }),
      )
      running[pid] =
        Running(pid, run, options.name, (listOf("app_process") + args).joinToString(" "))
      feed(run, stdin, simulator)
      var signalled = false
      while (true) {
        // The client closing the stream it runs in ends it, as `adbd` hangs up on it, and so does
        // Ctrl-C in its terminal. Neither the end of its input nor the end of a shell that put it
        // in the background does.
        val signal = if (out.hungUp()) SIGHUP else if (out.interrupted()) SIGINT else null
        if (signal != null && !signalled) {
          signalled = true
          runCatching { kill(pid, signal) }
        }
        val event = queue.poll(250, TimeUnit.MILLISECONDS)
        if (event == null) {
          // An install or a reboot took the JVM it ran in.
          if (!simulator.alive && queue.isEmpty()) return 128 + SIGKILL
          continue
        }
        when (event.kind) {
          "stdout",
          "stderr" -> {
            val stream = if (event.kind == "stdout") out.stdout else out.stderr
            try {
              stream.write(event.json.data())
              stream.flush()
            } catch (_: IOException) {
              // The client went away, which ends the process.
            }
          }
          "child" -> Child.start(device, run, event.json, children)
          "childInput" -> children[event.json.string("child")]?.input(event.json)
          "exit" -> return (event.json["code"] as? JsonPrimitive)?.intOrNull ?: 0
        }
      }
    } catch (e: InterruptedException) {
      // A program that ran this as a child of its own killed it.
      runCatching { stop(run, SIGTERM) }
      throw e
    } finally {
      running.remove(pid)
      events.remove(run)
      children.values.forEach { it.close() }
    }
  }

  /** Hands [stdin] on to the process, and its end. */
  private fun feed(run: String, stdin: InputStream, simulator: SimulatorLink) {
    fun send(vararg more: Pair<String, JsonElement>) {
      runCatching {
        simulator.request(
          "deviceProcess",
          "op" to JsonPrimitive("input"),
          "run" to JsonPrimitive(run),
          *more,
        )
      }
    }
    Thread(
        {
          val buffer = ByteArray(8 * 1024)
          while (true) {
            val count = runCatching { stdin.read(buffer) }.getOrDefault(-1)
            if (count < 0) break
            if (count > 0 && events.containsKey(run)) {
              val data = Base64.getEncoder().encodeToString(buffer.copyOf(count))
              send("data" to JsonPrimitive(data))
            }
          }
          if (events.containsKey(run)) {
            send("end" to JsonPrimitive(true))
          }
        },
        "app-process-stdin",
      )
      .apply {
        isDaemon = true
        start()
      }
  }

  /**
   * What a process has written to a command it runs. Writing never waits for the command to read:
   * the thread that adds to it is the one that hears of the process's end.
   */
  private class ChildInput : InputStream() {
    private val chunks = LinkedBlockingQueue<ByteArray>()
    private var current = ByteArray(0)
    private var at = 0
    private var ended = false

    fun add(bytes: ByteArray) {
      if (bytes.isNotEmpty()) chunks.put(bytes)
    }

    /** Nothing follows what was added: an empty chunk. */
    fun end() = chunks.put(ByteArray(0))

    override fun read(): Int {
      val one = ByteArray(1)
      return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
      if (len == 0) return 0
      if (at == current.size && !ended) {
        current = chunks.take()
        at = 0
        ended = current.isEmpty()
      }
      if (ended) return -1
      val count = minOf(len, current.size - at)
      current.copyInto(b, off, at, at + count)
      at += count
      return count
    }
  }

  /** A command the process runs (`Runtime.exec`), answered by the device's shell. */
  private class Child(private val stdin: ChildInput) : AutoCloseable {
    lateinit var thread: Thread

    fun input(event: JsonObject) {
      if (event["kill"] != null) {
        close()
        thread.interrupt()
        return
      }
      if (event["data"] != null) stdin.add(event.data())
      if (event["end"] != null) stdin.end()
    }

    override fun close() = stdin.end()

    companion object {
      fun start(
        device: VirtualDevice,
        run: String,
        event: JsonObject,
        children: ConcurrentHashMap<String, Child>,
      ) {
        val id = event.string("child") ?: return
        val command =
          (event["command"] as? JsonArray).orEmpty().map {
            (it as? JsonPrimitive)?.contentOrNull.orEmpty()
          }
        val environment =
          (event["environment"] as? JsonObject).orEmpty().mapValues {
            (it.value as? JsonPrimitive)?.contentOrNull.orEmpty()
          }
        val stdin = ChildInput()
        val child = Child(stdin)
        fun send(what: String, value: JsonElement) {
          device
            .simulator()
            .request(
              "deviceProcess",
              "op" to JsonPrimitive("child"),
              "run" to JsonPrimitive(run),
              "child" to JsonPrimitive(id),
              what to value,
            )
        }
        // Sent as it is written: the program may wait for it before the command ends.
        fun output(name: String) =
          object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
              if (length == 0) return
              val data = bytes.copyOfRange(offset, offset + length)
              send(name, JsonPrimitive(Base64.getEncoder().encodeToString(data)))
            }
          }
        child.thread =
          Thread(
            {
              val out = ShellOutput(output("stdout"), output("stderr"))
              // Killed by the program, or the simulator is gone: there is nobody to tell.
              runCatching {
                send("code", JsonPrimitive(device.shell.execute(command, environment, stdin, out)))
              }
            },
            "app-process-child",
          )
        child.thread.isDaemon = true
        children[id] = child
        child.thread.start()
      }
    }
  }

  companion object {
    const val SIGHUP = 1
    const val SIGINT = 2
    const val SIGKILL = 9
    const val SIGTERM = 15
    private const val FIRST_PID = 5_000_000L

    private fun strings(map: Map<String, String>) =
      JsonObject(map.mapValues { JsonPrimitive(it.value) })

    private fun JsonObject.string(key: String): String? =
      (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.data(): ByteArray = Base64.getDecoder().decode(string("data").orEmpty())

    /**
     * A copy of [file] in [dir] that the converter reads, named by its content: a tool deletes or
     * replaces what it pushed while the server runs. A bare `.dex` is put in an archive, as the
     * converter reads one.
     */
    fun stage(file: File, dir: File): File {
      val bytes = file.readBytes()
      val digest =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
      val staged = File(dir, "${digest.take(32)}.jar")
      if (staged.isFile) return staged
      dir.mkdirs()
      val partial = File.createTempFile("staging", ".jar", dir)
      try {
        if (String(bytes, 0, minOf(4, bytes.size), Charsets.ISO_8859_1) == "dex\n") {
          ZipOutputStream(partial.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("classes.dex"))
            zip.write(bytes)
            zip.closeEntry()
          }
        } else {
          partial.writeBytes(bytes)
          require(ZipFile(partial).use { it.getEntry("classes.dex") != null }) {
            "${file.name} has no classes.dex"
          }
        }
        check(partial.renameTo(staged) || staged.isFile) { "cannot write $staged" }
      } finally {
        partial.delete()
      }
      return staged
    }
  }
}
