package ee.schimke.composeai.cli.simulator.device

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/** Where a shell command writes: stdout and stderr, kept apart for the v2 shell protocol. */
internal class ShellOutput(
  val stdout: OutputStream,
  val stderr: OutputStream,
  /** Whether the client has closed the stream the command runs in. */
  val hungUp: () -> Boolean = { false },
  /** Whether Ctrl-C was typed in the terminal the command runs in. */
  val interrupted: () -> Boolean = { false },
) {
  fun write(bytes: ByteArray) = stdout.write(bytes)

  fun line(text: String, exit: Int = 0): Int {
    stdout.write((text + "\n").toByteArray())
    return exit
  }

  fun err(text: String) = stderr.write((text + "\n").toByteArray())

  /** An error on stderr, exit 1. */
  fun fail(message: String): Int {
    err(message)
    return 1
  }

  /** `pm`'s failure line, on stdout where `adb install` reads it. */
  fun failure(code: String, message: String? = null): Int =
    line(if (message == null) "Failure [$code]" else "Failure [$code: $message]", exit = 1)
}

/**
 * `adb shell` on the virtual device. A line is split as `sh` would split it, `;` / `&&` / `||`
 * sequences and `| grep` / `| head` filters included, and each command is answered by the device
 * itself — packages, `getprop`, files under `/data/local/tmp` and `/sdcard`, `screencap` — or by
 * the simulator's own adb translation (`am`, `input`, `settings`, `wm`, `dumpsys`, `logcat`,
 * `run-as`, `content`, `svc`, `cmd`…, see `docs/SIMULATOR.md`), whose JSON answer is printed as the
 * text a device prints where tools read it: `am start`'s `Starting: Intent { … }`, `Broadcast
 * completed`, a value's own line.
 */
internal class DeviceShell(private val device: VirtualDevice) {

  /** Runs one shell line; returns its exit code. */
  fun run(line: String, stdin: InputStream, out: ShellOutput): Int =
    run(line, ConcurrentHashMap(), stdin, out)

  /** Runs one command, its words as given, as a process started with [environment] does. */
  fun execute(
    command: List<String>,
    environment: Map<String, String>,
    stdin: InputStream,
    out: ShellOutput,
  ): Int =
    try {
      command(command, ConcurrentHashMap(environment), stdin, out)
    } catch (e: SimulatorLink.SimulatorError) {
      out.fail("Error: ${e.message}")
    } catch (e: InterruptedException) {
      throw e // Killed, with all it had still to run.
    } catch (e: Exception) {
      out.fail("${command.firstOrNull()}: ${e.message ?: e}")
    }

  private fun run(
    line: String,
    environment: MutableMap<String, String>,
    stdin: InputStream,
    out: ShellOutput,
  ): Int {
    val pipeline =
      try {
        ShellSyntax.parse(line)
      } catch (e: IllegalArgumentException) {
        return out.fail("/system/bin/sh: ${e.message}")
      }
    return runSteps(pipeline, environment, stdin, out)
  }

  private fun runSteps(
    pipeline: List<ShellSyntax.Step>,
    environment: MutableMap<String, String>,
    stdin: InputStream,
    out: ShellOutput,
  ): Int {
    var exit = 0
    // A job in the background keeps the output open, and so the `adb shell` that started it, until
    // it ends, unless its output goes elsewhere.
    val jobs = mutableListOf<Thread>()
    var at = 0
    while (at < pipeline.size) {
      // One AND/OR list, which `&` puts in the background whole.
      val rest = pipeline.drop(at)
      val list = rest.take(1) + rest.drop(1).takeWhile { it.after != ShellSyntax.Joiner.ALWAYS }
      at += list.size
      if (list.first().background) {
        val job =
          Thread(
            {
              // Its output may outlive the client, which does not end it.
              val detached = ShellOutput(out.stdout, out.stderr)
              runCatching { runList(list, 0, environment, InputStream.nullInputStream(), detached) }
            },
            "shell-job",
          )
        job.isDaemon = true
        job.start()
        if (list.any { it.redirect == null }) jobs += job
        exit = 0
      } else {
        exit = runList(list, exit, environment, stdin, out)
      }
    }
    jobs.forEach { it.join() }
    return exit
  }

  /** Runs steps joined by `&&` and `||`, each as the exit of the last one that ran says. */
  private fun runList(
    list: List<ShellSyntax.Step>,
    lastExit: Int,
    environment: MutableMap<String, String>,
    stdin: InputStream,
    out: ShellOutput,
  ): Int {
    var exit = lastExit
    for (step in list) {
      if (step.after == ShellSyntax.Joiner.AND && exit != 0) continue
      if (step.after == ShellSyntax.Joiner.OR && exit == 0) continue
      exit = runPipe(step, exit, environment, stdin, out)
    }
    return exit
  }

  private fun runPipe(
    step: ShellSyntax.Step,
    lastExit: Int,
    environment: MutableMap<String, String>,
    stdin: InputStream,
    out: ShellOutput,
  ): Int {
    val group = step.group
    val first =
      if (group != null) listOf("{")
      else step.commands.first().map { it.replace("\$?", lastExit.toString()) }
    val filters =
      step.commands.drop(if (group != null) 0 else 1).map { cmd ->
        cmd.map { it.replace("\$?", lastExit.toString()) }
      }
    // Nothing to keep of what a server writes to /dev/null for as long as it runs.
    val discarded = filters.isEmpty() && step.redirect == "/dev/null"
    val buffered = !discarded && (filters.isNotEmpty() || step.redirect != null)
    val capture = ByteArrayOutputStream()
    val stdout = if (buffered) capture else if (discarded) NULL else out.stdout
    val stderr = if (step.discardErrors) NULL else out.stderr
    val target = ShellOutput(stdout, stderr, out.hungUp, out.interrupted)
    var exit =
      try {
        if (group != null) runSteps(group, environment, stdin, target)
        else command(first, environment, stdin, target)
      } catch (e: SimulatorLink.SimulatorError) {
        target.fail("Error: ${e.message}")
      } catch (e: InterruptedException) {
        throw e
      } catch (e: Exception) {
        target.fail("${first.firstOrNull()}: ${e.message ?: e}")
      }
    if (!buffered) return exit
    var bytes = capture.toByteArray()
    for (filter in filters) {
      val filtered =
        try {
          filter(filter, bytes)
        } catch (e: java.util.regex.PatternSyntaxException) {
          return out.fail("${filter.first()}: invalid pattern: ${e.description}")
        } ?: return out.fail("${filter.first()}: not supported in a pipe")
      bytes = filtered.first
      filtered.second?.let { exit = it }
    }
    val redirect = step.redirect
    if (redirect == null) {
      out.write(bytes)
    } else if (redirect != "/dev/null") {
      val file =
        device.storage.resolve(redirect)
          ?: return out.fail("sh: can't create $redirect: Read-only file system")
      file.parentFile.mkdirs()
      if (step.append) file.appendBytes(bytes) else file.writeBytes(bytes)
    }
    return exit
  }

  private fun filter(command: List<String>, input: ByteArray): Pair<ByteArray, Int?>? {
    val lines = String(input).lines().let { if (it.lastOrNull() == "") it.dropLast(1) else it }
    var exitOverride: Int? = null
    val kept =
      when (command.first()) {
        "grep" -> {
          val invert = "-v" in command
          val ignoreCase = "-i" in command
          val pattern = command.drop(1).lastOrNull { !it.startsWith("-") } ?: return null
          val regex = Regex(pattern, if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet())
          lines
            .filter { regex.containsMatchIn(it) != invert }
            .also { exitOverride = if (it.isEmpty()) 1 else 0 }
        }
        "head" -> lines.take(lineCount(command))
        "tail" -> lines.takeLast(lineCount(command))
        "cat" -> lines
        else -> return null
      }
    val outBytes =
      if (kept.isEmpty()) ByteArray(0) else (kept.joinToString("\n") + "\n").toByteArray()
    return outBytes to exitOverride
  }

  /** `head` / `tail`'s `-n N` or `-N`; ten lines without either. */
  private fun lineCount(command: List<String>): Int {
    val n = command.indexOf("-n")
    if (n >= 0) return command.getOrNull(n + 1)?.toIntOrNull() ?: 10
    return command.firstNotNullOfOrNull {
      if (it.startsWith("-")) it.drop(1).toIntOrNull() else null
    } ?: 10
  }

  private fun command(
    argv: List<String>,
    environment: MutableMap<String, String>,
    stdin: InputStream,
    out: ShellOutput,
  ): Int {
    if (argv.isEmpty()) return 0
    // `NAME=value … command`: for that command, or with none for the rest of the line.
    val assignments = argv.takeWhile { ASSIGNMENT.matches(it) }
    if (assignments.isNotEmpty()) {
      val assigned = assignments.associate { it.substringBefore('=') to it.substringAfter('=') }
      val rest = argv.drop(assignments.size)
      if (rest.isEmpty()) return 0.also { environment += assigned }
      return command(rest, ConcurrentHashMap(environment + assigned), stdin, out)
    }
    val name = argv[0].removePrefix("/system/bin/").removePrefix("/system/xbin/")
    val args = argv.drop(1)
    return when (name) {
      "echo" -> {
        val noNewline = args.firstOrNull() == "-n"
        val text = (if (noNewline) args.drop(1) else args).joinToString(" ")
        if (noNewline) out.write(text.toByteArray()).let { 0 } else out.line(text)
      }
      "true",
      "sync",
      "exit" -> args.firstOrNull()?.toIntOrNull()?.takeIf { name == "exit" } ?: 0
      "sleep" -> {
        val seconds = args.firstOrNull()?.toDoubleOrNull() ?: 0.0
        val ms = (seconds * 1000.0).toLong().coerceIn(0L, 60_000L)
        if (ms > 0) Thread.sleep(ms)
        0
      }
      "false" -> 1
      "id" -> out.line("uid=2000(shell) gid=2000(shell) groups=2000(shell) context=u:r:shell:s0")
      "whoami" -> out.line("shell")
      "uname" ->
        out.line(
          if ("-a" in args) "Linux localhost 6.1.0 #1 SMP PREEMPT aarch64 Toybox" else "Linux",
        )
      // `debug.layout` is the simulator's (layout bounds); the rest are the device's own.
      "getprop" -> if (args == listOf("debug.layout")) simulator(argv, out) else getprop(args, out)
      // Layout bounds (`debug.layout`) the simulator acts on; others are dropped, as before.
      "setprop" -> if (args.firstOrNull() == "debug.layout") simulator(argv, out) else 0
      "logcat" -> logcat(args, stdin, out)
      "date" -> date(args, out)
      // `adb logcat` sends `export ANDROID_LOG_TAGS="''"; exec logcat …`.
      "export" -> command(args.filter { ASSIGNMENT.matches(it) }, environment, stdin, out)
      "exec" -> command(args, environment, stdin, out)
      "nohup" -> command(args, environment, stdin, ShellOutput(out.stdout, out.stderr))
      "app_process",
      "app_process32",
      "app_process64" -> device.processes.run(args, environment, stdin, out)
      "sh" -> {
        val line = args.getOrNull(args.indexOf("-c") + 1)?.takeIf { "-c" in args }
        if (line == null) out.fail("sh: only sh -c <command> is supported")
        else run(line, ConcurrentHashMap(environment), stdin, out)
      }
      "kill" -> kill(args, out)
      "pm" -> packageManager(argv, args, stdin, out)
      "cmd" ->
        when (args.firstOrNull()) {
          "package" -> packageManager(argv, args.drop(1), stdin, out)
          "activity" -> activity(listOf("am") + args.drop(1), args.drop(1), out)
          else -> simulator(argv, out)
        }
      "am" -> activity(argv, args, out)
      "pidof" -> pidof(args, out)
      "ps" -> ps(args, out)
      "dumpsys" ->
        (if (args.size == 2 && args[0] == "package") device.packages.dump(args[1], out) else null)
          ?: simulator(argv, out)
      "screencap" -> screencap(args, out)
      "screenrecord" -> screenrecord(args, stdin, out)
      // Android Studio stops its screen recording with `pkill -2 screenrecord`.
      "pkill",
      "killall" ->
        if (args.any { it == "screenrecord" }) {
          if (recordings[device]?.countDown() == null) 1 else 0
        } else if (killProcesses(args, full = name == "pkill" && "-f" in args)) 0
        // The app is not ended this way, which the simulator says; nothing else is there to end.
        else if (args.any { it == device.installed?.packageName }) simulator(argv, out) else 1
      "uiautomator" -> uiautomator(argv, args, out)
      "appops" -> if (namesHelper(args)) 0 else simulator(argv, out)
      "ls" -> files.ls(args, out)
      "mkdir" -> files.mkdir(args, out)
      "rm" -> files.rm(args, out)
      "mv" -> files.mv(args, out)
      "cat" -> files.cat(args, out)
      "touch" -> files.touch(args, out)
      "stat" -> files.stat(args, out)
      "chmod",
      "chown",
      "chgrp",
      "restorecon" -> files.exists(args.lastOrNull(), out)
      "test",
      "[" -> files.test(args.filter { it != "]" })
      else -> {
        if (name.startsWith("/")) {
          val file = device.storage.resolve(name)
          if (file != null && file.isFile) {
            out.err("/system/bin/sh: $name: can't execute: the simulator runs no native binaries")
            126
          } else {
            out.err("/system/bin/sh: $name: inaccessible or not found")
            127
          }
        } else {
          simulator(argv, out)
        }
      }
    }
  }

  private val files = DeviceFiles(device)
  private val instrumentation = DeviceInstrumentation(device)

  /**
   * `pidof <package>`: the simulator's JVM, which every process of the device shares, while the
   * package has something running in it: the app an activity or a service (`am force-stop` ends
   * both but not the JVM), a package beside it an `am instrument`. Nothing and exit 1 otherwise.
   */
  private fun pidof(args: List<String>, out: ShellOutput): Int {
    val names = args.filter { !it.startsWith("-") }
    if (names.isEmpty()) return out.fail("pidof: needs an argument")
    val processes = device.processes.list().filter { it.name in names }
    if (processes.isNotEmpty()) return out.line(processes.joinToString(" ") { "${it.pid}" })
    if (names.none(::running)) return 1
    return out.line(device.simulator().pid.toString())
  }

  /**
   * `ps [-A] [-o PID,NAME]`: the packages with something running, each with the pid [pidof] gives.
   * Without `-A` a device lists only the shell's own processes; here it is the same list.
   */
  private fun ps(args: List<String>, out: ShellOutput): Int {
    if ("--help" in args) {
      out.line("usage: ps [-A] [-o FIELD,]")
      return out.line("-A\tAll")
    }
    val pid = device.simulator().pid.toString()
    val names =
      listOf(VirtualDevice.SYSTEM_PACKAGE) +
        (listOfNotNull(device.installed?.packageName) + device.helpers.keys.sorted()).filter(
          ::running,
        )
    data class Entry(val pid: String, val name: String, val line: String, val user: String)
    val entries =
      names.map {
        Entry(pid, it, it, if (it == VirtualDevice.SYSTEM_PACKAGE) "system" else "u0_a100")
      } + device.processes.list().map { Entry(it.pid.toString(), it.name, it.commandLine, "shell") }
    val fields =
      args
        .zipWithNext()
        .filter { it.first == "-o" }
        .flatMap { it.second.split(',') }
        .map { it.uppercase() }
        .ifEmpty { listOf("USER", "PID", "PPID", "VSZ", "RSS", "WCHAN", "ADDR", "S", "NAME") }
    out.line(fields.joinToString(" "))
    for (entry in entries) {
      out.line(
        fields.joinToString(" ") { field ->
          when (field) {
            "PID" -> entry.pid
            "NAME" -> entry.name
            "ARGS",
            "CMD",
            "CMDLINE" -> entry.line
            "USER" -> entry.user
            "PPID" -> "1"
            "S" -> "S"
            else -> "0"
          }
        },
      )
    }
    return 0
  }

  /** `kill [-SIGNAL] <pid>…`: a process `app_process` started; nothing else ends that way. */
  private fun kill(args: List<String>, out: ShellOutput): Int {
    val signal = args.firstOrNull { it.startsWith("-") }?.drop(1)
    val number = signal?.let { it.toIntOrNull() ?: SIGNALS[it.removePrefix("SIG").uppercase()] }
    if (signal != null && number == null) return out.fail("kill: bad signal '$signal'")
    var exit = 0
    for (pid in args.filter { !it.startsWith("-") }) {
      val known = device.processes.list().any { it.pid == pid.toLongOrNull() }
      if (known && number == 0) continue
      if (known && device.processes.kill(pid.toLong(), number ?: DeviceProcesses.SIGTERM)) continue
      exit = out.fail("kill: $pid: ${if (known) "failed" else "No such process"}")
    }
    return exit
  }

  /**
   * `pkill` / `killall` of processes `app_process` started, by name, or by the whole command line
   * for `pkill -f` ([full]). Whether there were any.
   */
  private fun killProcesses(args: List<String>, full: Boolean): Boolean {
    val patterns = args.filter { !it.startsWith("-") }.map(::Regex)
    val found =
      device.processes.list().filter { process ->
        patterns.any { it.containsMatchIn(if (full) process.commandLine else process.name) }
      }
    found.forEach { device.processes.kill(it.pid) }
    return found.isNotEmpty()
  }

  private fun running(name: String): Boolean {
    val simulator = device.simulator()
    fun entries(command: String): List<JsonObject> =
      (simulator.request(command)[command] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    return when (name) {
      VirtualDevice.SYSTEM_PACKAGE -> true
      device.installed?.packageName ->
        entries("activities").any { (it["system"] as? JsonPrimitive)?.contentOrNull != "true" } ||
          entries("services").isNotEmpty()
      in device.helpers.keys ->
        (simulator.request("instrument", "op" to JsonPrimitive("list"))["runs"] as? JsonArray)
          .orEmpty()
          .any {
            ((it as? JsonObject)?.get("component") as? JsonPrimitive)
              ?.contentOrNull
              ?.startsWith("$name/") == true
          }
      else -> false
    }
  }

  /**
   * `logcat`: dumps (`-d`, `-t`), clears (`-c`), or prints the log and then follows it — each new
   * entry as it is logged, in the format asked for, until the client closes the stream. Android
   * Studio's Logcat window follows with `-v long -v epoch`.
   */
  private fun logcat(args: List<String>, stdin: InputStream, out: ShellOutput): Int {
    val options =
      try {
        LogcatOptions.parse(args)
      } catch (e: IllegalArgumentException) {
        return out.fail("logcat: ${e.message}")
      }
    if (options.op == LogcatOptions.Op.CLEAR) {
      device.simulator().request("logcat", "op" to JsonPrimitive("clear"))
      return 0
    }
    val incoming = LinkedBlockingQueue<LogcatEntry>()
    val pending = ArrayDeque<LogcatEntry>()
    // Subscribed before the dump, so nothing logged in between is missed.
    val following =
      if (options.op == LogcatOptions.Op.FOLLOW) device.followLog { incoming.put(it) } else null
    try {
      var printed = 0
      val processName = device.installed?.packageName
      fun print(entry: LogcatEntry): Boolean {
        out.write(options.bytes(entry, processName))
        printed++
        return options.max == null || printed < options.max
      }
      val dump = device.simulator().request(options.dumpRequest())
      val dumped =
        (dump["entries"] as? JsonArray ?: JsonArray(emptyList())).map {
          LogcatEntry.of(it as JsonObject)
        }
      for (entry in dumped) if (!print(entry)) return 0
      out.stdout.flush()
      if (following == null) return 0
      // What was logged between subscribing and the dump is in both: the dump's copy is printed,
      // the follower's dropped, once each.
      val overlap = HashMap<LogcatEntry, Int>()
      for (entry in dumped) overlap.merge(entry, 1, Int::plus)
      repeat(incoming.size) {
        val entry = incoming.poll() ?: return@repeat
        val seen = overlap[entry] ?: 0
        if (seen > 0) overlap[entry] = seen - 1 else pending.add(entry)
      }
      // The client closing the stream is the end of stdin: logcat runs until then.
      val closed = AtomicBoolean()
      Thread(
          {
            runCatching { while (stdin.read() >= 0) Unit }
            closed.set(true)
          },
          "logcat-stdin",
        )
        .apply {
          isDaemon = true
          start()
        }
      while (!closed.get() && !device.exit.isDone) {
        val entry =
          pending.removeFirstOrNull() ?: incoming.poll(250, TimeUnit.MILLISECONDS) ?: continue
        if (!options.matches(entry)) continue
        val more = print(entry)
        out.stdout.flush()
        if (!more) return 0
      }
      return 0
    } catch (_: IOException) {
      // The client went away mid-write.
      return 0
    } finally {
      following?.close()
    }
  }

  /** `date`: now, or `date +%s` (what Android Studio's Logcat asks first) in epoch seconds. */
  private fun date(args: List<String>, out: ShellOutput): Int {
    val now = ZonedDateTime.now()
    return when (args.firstOrNull()) {
      null ->
        out.line(
          now.format(DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss zzz yyyy", Locale.ROOT)),
        )
      "+%s" -> out.line(now.toEpochSecond().toString())
      else -> out.fail("date: only date and date +%s are supported")
    }
  }

  private fun getprop(args: List<String>, out: ShellOutput): Int {
    val properties = device.properties()
    if (args.isEmpty()) {
      for ((k, v) in properties) out.line("[$k]: [$v]")
      return 0
    }
    return out.line(properties[args[0]] ?: args.getOrNull(1) ?: "")
  }

  private fun packageManager(
    argv: List<String>,
    args: List<String>,
    stdin: InputStream,
    out: ShellOutput,
  ): Int {
    when (args.firstOrNull()) {
      "resolve-activity" -> return resolveActivity(args.drop(1), out)
      "query-activities" -> return queryActivities(args.drop(1), out)
      // Nothing beside the app is refused a permission, so there is nothing to change.
      "grant",
      "revoke" -> if (namesHelper(args)) return 0
    }
    return device.packages.run(args, stdin, out) ?: simulator(listOf("pm") + args, out)
  }

  /** Whether [args] name a package kept beside the app, which the simulator knows nothing of. */
  private fun namesHelper(args: List<String>): Boolean = args.any { device.helpers.containsKey(it) }

  /**
   * `pm query-activities`: the installed app's launcher activity, which is how tools list the apps
   * on a device. As with `resolve-activity`, only the launcher is known: an intent for any other
   * action or category finds nothing.
   */
  private fun queryActivities(args: List<String>, out: ShellOutput): Int {
    fun values(option: String) = args.zipWithNext().filter { it.first == option }.map { it.second }
    val launches =
      values("-a").all { it == "android.intent.action.MAIN" } &&
        values("-c").all { it == "android.intent.category.LAUNCHER" }
    val pkg = device.installed?.packageName
    val launcher =
      if (!launches || pkg == null) null
      else (device.simulator().request("components")["launcher"] as? JsonPrimitive)?.contentOrNull
    if (launcher == null) return out.line("No activities found")
    if ("--components" in args) return out.line("$pkg/$launcher")
    val match = "priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true"
    out.line("1 activities found:")
    out.line("  Activity #0:")
    out.line("    $match")
    if ("--brief" in args) return out.line("    $pkg/$launcher")
    out.line("    ActivityInfo:")
    out.line("      name=$launcher")
    return out.line("      packageName=$pkg")
  }

  /**
   * `uiautomator dump [--compressed] [file]`: the active window as UI Automator's XML, in the file
   * a device writes it to (`/sdcard/window_dump.xml`), or on the output for `/dev/tty`.
   */
  private fun uiautomator(argv: List<String>, args: List<String>, out: ShellOutput): Int {
    if (args.firstOrNull() != "dump") return simulator(argv, out)
    val file = args.drop(1).lastOrNull { !it.startsWith("-") } ?: "/sdcard/window_dump.xml"
    val xml =
      device
        .simulator()
        .request("hierarchy", "format" to JsonPrimitive("uiautomator"))["xml"]!!
        .jsonPrimitive
        .content
    // The platform's own spelling, which tools look for.
    val done = "UI hierchary dumped to: $file"
    if (file == "/dev/tty" || file == "/dev/stdout") {
      out.write(xml.toByteArray())
      return out.line(done)
    }
    val target =
      device.storage.resolve(file) ?: return out.fail("uiautomator: $file: Read-only file system")
    target.parentFile.mkdirs()
    target.writeText(xml)
    return out.line(done)
  }

  /**
   * `pm resolve-activity --brief <package>`: the installed app's launcher activity, as tools look
   * up what to start. Only the launcher is resolved; an intent given with `-a` / `-c` / `-d`
   * resolves to it too.
   */
  private fun resolveActivity(args: List<String>, out: ShellOutput): Int {
    val pkg = args.lastOrNull { !it.startsWith("-") } ?: return out.line("No activity found")
    if (device.installed?.packageName != pkg) return out.line("No activity found")
    val launcher =
      (device.simulator().request("components")["launcher"] as? JsonPrimitive)?.contentOrNull
        ?: return out.line("No activity found")
    if ("--brief" in args) {
      out.line("priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true")
      return out.line("$pkg/$launcher")
    }
    return out.line("Activity Resolver Table:\n  $pkg/$launcher")
  }

  private fun activity(argv: List<String>, args: List<String>, out: ShellOutput): Int {
    when (args.firstOrNull()) {
      "get-current-user" -> return out.line("0")
      "instrument" -> return instrumentation.run(args.drop(1), out)
      "force-stop",
      "kill" -> {
        val pkg = args.last()
        if (pkg in device.helpers.keys) {
          device.stopInstrumentation(pkg)
          return 0
        }
      }
      "get-config" -> return out.line("config: ${device.config.formFactor.qualifiers}")
      "set-debug-app" -> {
        val flags = args.drop(1).takeWhile { it.startsWith("-") }
        val pkg = args.drop(1 + flags.size).firstOrNull { !it.startsWith("-") }
        if (pkg != null) {
          device.setDebugApp(
            VirtualDevice.DebugApp(pkg, wait = "-w" in flags, persistent = "--persistent" in flags),
          )
        }
      }
      "clear-debug-app" -> device.setDebugApp(null)
      "startservice",
      "start-service",
      "startforegroundservice",
      "start-foreground-service" -> promoteTarget(args)
      "start",
      "start-activity" -> {
        promoteTarget(args)
        val debugFlag = "-D" in args
        if (device.takeDebugWait(debugFlag))
          return startForDebugger(args.filter { it != "-D" }, out)
        if (debugFlag) return simulator(listOf("am") + args.filter { it != "-D" }, out, true)
      }
    }
    return simulator(listOf("am") + args, out, errorsOnStdout = true)
  }

  /** Makes the package an intent names the app, when it was kept beside the one installed. */
  private fun promoteTarget(args: List<String>) {
    var i = 1
    while (i < args.size) {
      val option = args[i++]
      when {
        option == "-n" || option == "-p" ->
          args.getOrNull(i++)?.let { device.promote(it.substringBefore('/')) }
        option in INTENT_OPTIONS_WITH_VALUE -> i++
        option == "-e" || (option.startsWith("--e") && !option.startsWith("--ex")) -> i += 2
        // am's trailing argument: a URI if it has a scheme, else a component or a package.
        !option.startsWith("-") && ':' !in option -> device.promote(option.substringBefore('/'))
      }
    }
  }

  /**
   * `am start -D`, or `am start` of the app `am set-debug-app -w` named: the app's process starts
   * again stopped until a debugger attaches (`track-jdwp` lists it meanwhile), and the activity
   * starts once the debugger lets it run. As on a device, `am start` returns at once; Android
   * Studio's Debug run then finds the new pid and attaches.
   */
  private fun startForDebugger(args: List<String>, out: ShellOutput): Int {
    val pending = device.restartForDebugger()
    // A fresh process: -S has nothing to stop.
    val start = listOf("am") + args.filter { it != "-S" }
    pending.thenAcceptAsync { simulator ->
      runCatching { simulator.request("shell", "args" to JsonArray(start.map(::JsonPrimitive))) }
        .onFailure { device.log("am start after the debugger attached: ${it.message}") }
    }
    val component = args.getOrNull(args.indexOf("-n") + 1)?.takeIf { "-n" in args }
    out.line(
      "Starting: Intent { " +
        (component?.let { "cmp=$it" } ?: args.drop(1).joinToString(" ")) +
        " }",
    )
    return 0
  }

  private fun screencap(args: List<String>, out: ShellOutput): Int {
    val file = args.lastOrNull {
      !it.startsWith("-") && args.getOrNull(args.indexOf(it) - 1) != "-d"
    }
    val display = args.getOrNull(args.indexOf("-d") + 1)?.takeIf { "-d" in args }
    val result =
      device
        .simulator()
        .request(
          "screenshot",
          *listOfNotNull(
              display?.let { "display" to JsonPrimitive(it.toInt()) },
              "square" to JsonPrimitive(true),
            )
            .toTypedArray(),
        )
    val png = Base64.getDecoder().decode(result["png"]!!.jsonPrimitive.content)
    if (file == null) {
      out.write(png)
      return 0
    }
    val target =
      device.storage.resolve(file) ?: return out.fail("screencap: $file: Read-only file system")
    target.parentFile.mkdirs()
    target.writeBytes(png)
    return 0
  }

  /**
   * `screenrecord [--time-limit N] [--fps N] [--display-id N] <file>`, as a device runs it: records
   * the screen into `file` (under the device's storage, where `adb pull` finds it) and returns only
   * once it has stopped, at its time limit (180 s, adb's default), on `pkill -2 screenrecord` from
   * another shell, or on Ctrl-C at a terminal (`adb shell -t`). `--size` and `--bit-rate` are
   * accepted and ignored. Android Studio's "Record screen" runs exactly this.
   */
  private fun screenrecord(args: List<String>, stdin: InputStream, out: ShellOutput): Int {
    var limitSeconds = 180L
    var fps: Int? = null
    var display: Int? = null
    var file: String? = null
    val it = args.iterator()
    while (it.hasNext()) {
      when (val arg = it.next()) {
        "--time-limit" -> limitSeconds = it.next().toLong()
        "--fps" -> fps = it.next().toInt()
        "--display-id" -> display = it.next().toInt()
        "--size",
        "--bit-rate" -> it.next()
        "--verbose",
        "--bugreport" -> Unit
        else ->
          if (arg.startsWith("-")) return out.fail("screenrecord: unknown option $arg")
          else file = arg
      }
    }
    if (file == null) return out.fail("screenrecord: no output file")
    if (limitSeconds <= 0 || limitSeconds > 180) limitSeconds = 180
    val target =
      device.storage.resolve(file) ?: return out.fail("screenrecord: $file: Read-only file system")
    val stop = java.util.concurrent.CountDownLatch(1)
    if (recordings.putIfAbsent(device, stop) != null) {
      return out.fail("screenrecord: a recording is already running")
    }
    try {
      val started =
        try {
          device
            .simulator()
            .request(
              "screenrecord",
              *listOfNotNull(
                  "op" to JsonPrimitive("start"),
                  "path" to JsonPrimitive(target.absolutePath),
                  "maxSeconds" to JsonPrimitive(limitSeconds),
                  fps?.let { "fps" to JsonPrimitive(it) },
                  display?.let { "display" to JsonPrimitive(it) },
                )
                .toTypedArray(),
            )
        } catch (e: SimulatorLink.SimulatorError) {
          return out.fail("screenrecord: " + AdbText.error(e.message ?: "failed"))
        }
      val written = (started["path"] as? JsonPrimitive)?.contentOrNull
      if (written != null && written != target.absolutePath) {
        out.err("screenrecord: no H.264 encoder on the host (ffmpeg with libx264); wrote $written")
      }
      // Ctrl-C on a terminal (`adb shell -t`, or the interactive prompt) ends the recording too.
      // The end of stdin does not: a shell-v2 client may close it while it still reads the output.
      Thread(
          {
            runCatching {
              while (true) {
                val c = stdin.read()
                if (c < 0) break
                if (c == 3) {
                  stop.countDown()
                  break
                }
              }
            }
          },
          "screenrecord-stdin",
        )
        .apply {
          isDaemon = true
          start()
        }
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(limitSeconds)
      while (!device.exit.isDone && System.nanoTime() < deadline) {
        if (stop.await(250, TimeUnit.MILLISECONDS)) break
      }
      try {
        device.simulator().request("screenrecord", "op" to JsonPrimitive("stop"))
      } catch (_: SimulatorLink.SimulatorError) {
        // Stopped already, at its own time limit.
      }
      return 0
    } finally {
      recordings.remove(device, stop)
    }
  }

  /** The simulator's translation of an adb shell command, printed as a device prints it. */
  private fun simulator(
    argv: List<String>,
    out: ShellOutput,
    errorsOnStdout: Boolean = false,
  ): Int {
    val reply =
      try {
        device.simulator().request("shell", "args" to JsonArray(argv.map(::JsonPrimitive)))
      } catch (e: SimulatorLink.SimulatorError) {
        val message = AdbText.error(e.message ?: "failed")
        if (errorsOnStdout) out.line("Error: $message") else out.err(message)
        return if (message.contains("not supported") || message.contains("is not mapped")) 127
        else 1
      }
    val command = reply["command"] as? JsonObject ?: JsonObject(emptyMap())
    val result = reply["result"] as? JsonObject ?: JsonObject(emptyMap())
    for (line in AdbText.render(argv, command, result)) out.line(line)
    return 0
  }

  private companion object {
    private val ASSIGNMENT = Regex("[A-Za-z_][A-Za-z0-9_]*=.*", RegexOption.DOT_MATCHES_ALL)

    private val SIGNALS = mapOf("HUP" to 1, "INT" to 2, "QUIT" to 3, "KILL" to 9, "TERM" to 15)

    val NULL: OutputStream = OutputStream.nullOutputStream()

    /** `am`'s intent options followed by one value; the other extras (`--es`, …) take two. */
    val INTENT_OPTIONS_WITH_VALUE =
      setOf("-a", "-d", "-t", "-c", "-f", "-i", "--esn", "--display", "--user") +
        setOf("--receiver-permission", "--windowingMode", "--activityType")

    /** Each device's running `screenrecord`, which `pkill -2 screenrecord` stops. */
    val recordings =
      java.util.concurrent.ConcurrentHashMap<VirtualDevice, java.util.concurrent.CountDownLatch>()
  }
}

/** A JSON answer from the simulator, as the text a device's command prints. */
internal object AdbText {

  /**
   * The simulator's error as a device's tool would print it: without the exception class it carries
   * (`java.lang.IllegalArgumentException: `) and the frame after it (` at …`).
   */
  fun error(message: String): String =
    message
      .replace(Regex("""^(?:[a-z][\w.]*\.)+[A-Z]\w*(?:\$\w+)*: """), "")
      .replace(Regex(""" at [\w.$]+\([^)]*\)$"""), "")

  fun render(argv: List<String>, command: JsonObject, result: JsonObject): List<String> {
    if (argv.firstOrNull() == "wm" && command.string("cmd") == "display") {
      val width = (result["width"] as? JsonPrimitive)?.intOrNull
      val height = (result["height"] as? JsonPrimitive)?.intOrNull
      val density = (result["density"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
      return when (argv.getOrNull(1)) {
        "size" -> if (argv.size > 2) emptyList() else listOf("Physical size: ${width}x$height")
        "density" ->
          if (argv.size > 2) emptyList()
          else listOf("Physical density: ${density?.let { (it * 160).toInt() }}")
        else -> emptyList()
      }
    }
    if (argv.firstOrNull() == "dumpsys") {
      val state = systemState(argv.getOrNull(1), result)
      // The device's own lines, which tools look for, then all the simulator knows, as JSON.
      if (state.isNotEmpty()) {
        return state + Json.encodeToString(JsonElement.serializer(), result)
      }
    }
    result["output"]?.let { output ->
      return (output as? JsonPrimitive)?.contentOrNull?.lines()?.let {
        if (it.lastOrNull() == "") it.dropLast(1) else it
      } ?: listOf(output.toString())
    }
    return when (command.string("cmd")) {
      "startActivity" -> listOf("Starting: Intent { ${intent(command["intent"])} }")
      "startService" -> listOf("Starting service: Intent { ${intent(command["intent"])} }")
      "stopService" ->
        listOf("Stopping service: Intent { ${intent(command["intent"])} }", "Service stopped")
      "broadcast" ->
        listOf(
          "Broadcasting: Intent { ${intent(command["intent"])} }",
          "Broadcast completed: result=0",
        )
      // The Wear system UI's reply, which Android Studio parses: `data="3"` from `version`,
      // `data="Index=[N]"` from `add-tile`.
      "debugSurface" -> {
        val index = (result["index"] as? JsonPrimitive)?.intOrNull
        val data = result.string("data") ?: index?.let { "Index=[$it]" }
        listOf(
          if (data != null) "Broadcast completed: result=1, data=\"$data\""
          else "Broadcast completed: result=1",
        )
      }
      "debugApp",
      "forceStop",
      "kill",
      "tap",
      "touch",
      "touchpad",
      "rotary",
      "scroll",
      "swipe",
      "key",
      "text",
      "posture",
      "quickSettings",
      "permissions",
      "settings",
      "qualifiers",
      "clearData" -> if (command.string("cmd") == "clearData") listOf("Success") else emptyList()
      "logcat" ->
        (result["lines"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
          ?: emptyList()
      else -> listOf(Json.encodeToString(JsonElement.serializer(), result))
    }
  }

  /**
   * The lines of `dumpsys window`, `activity`, `power` and `input_method` that tools read off a
   * device: which window has focus, which activity is resumed, whether the screen is on, and
   * whether the keyboard shows.
   */
  private fun systemState(service: String?, result: JsonObject): List<String> =
    when (service) {
      "window" -> {
        val top = result.string("activity")?.let { component(it, result.string("package")) }
        listOf(
          "WINDOW MANAGER WINDOWS (dumpsys window windows)",
          "  mCurrentFocus=" + (top?.let { "Window{${hash(it)} u0 $it}" } ?: "null"),
          "  mFocusedApp=" + (top?.let { "ActivityRecord{${hash(it)} u0 $it t1}" } ?: "null"),
        )
      }
      "activity" -> {
        val resumed =
          (result["activities"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.firstOrNull { it.string("state") == "resumed" }
        val name = resumed?.string("activity")
        val declared = (resumed?.get("intent") as? JsonObject)?.string("component")
        val top = name?.let { component(it, declared?.substringBefore('/')) }
        if (top == null) emptyList()
        else {
          val record = "ActivityRecord{${hash(top)} u0 $top t1}"
          listOf(
            "ACTIVITY MANAGER ACTIVITIES (dumpsys activity activities)",
            "  topResumedActivity=$record",
            "  ResumedActivity: $record",
          )
        }
      }
      "power" -> {
        val wakefulness =
          when (result.string("screen")) {
            "off" -> "Asleep"
            "ambient" -> "Dozing"
            else -> "Awake"
          }
        listOf("POWER MANAGER (dumpsys power)", "  mWakefulness=$wakefulness")
      }
      "display" -> {
        val display = result["display"] as? JsonObject
        val degrees = (display?.get("rotation") as? JsonPrimitive)?.intOrNull ?: 0
        listOf(
          "DISPLAY MANAGER (dumpsys display)",
          "  mViewports=[DisplayViewport{type=INTERNAL, valid=true, displayId=0, " +
            "orientation=${degrees / 90}}]",
        )
      }
      "input_method" ->
        listOf(
          "Current Input Method Manager state:",
          "  mInputShown=${result.string("keyboardShown") == "true"}",
        )
      else -> emptyList()
    }

  /** The activity [name] as a component: the system UI's own are the system package's. */
  private fun component(name: String, packageName: String?): String {
    val pkg = if (name.startsWith(SYSTEM_UI)) VirtualDevice.SYSTEM_PACKAGE else packageName
    return "$pkg/$name"
  }

  private fun hash(component: String): String = Integer.toHexString(component.hashCode())

  private const val SYSTEM_UI = "ee.schimke.composeai.simulator."

  private fun intent(element: JsonElement?): String {
    val intent = element as? JsonObject ?: return ""
    return buildList {
        intent.string("action")?.let { add("act=$it") }
        (intent["categories"] as? JsonArray)?.let { cats ->
          add("cat=[${cats.joinToString(",") { (it as JsonPrimitive).content }}]")
        }
        intent.string("data")?.let { add("dat=$it") }
        intent.string("type")?.let { add("typ=$it") }
        intent.string("package")?.let { add("pkg=$it") }
        intent.string("component")?.let { add("cmp=$it") }
      }
      .joinToString(" ")
  }

  private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}

/**
 * Splits a shell line: words (quotes and backslashes as `sh` reads them), `;` `&&` `||` between
 * commands, `{ list; }` groups, `|` into a filter, and the redirections tools append
 * (`2>/dev/null`, `2>&1`, `> file`).
 */
internal object ShellSyntax {

  enum class Joiner {
    ALWAYS,
    AND,
    OR,
  }

  /** One `cmd | filter …` group, run when [after] says, given the previous group's exit. */
  data class Step(
    val commands: List<List<String>>,
    val after: Joiner,
    val redirect: String? = null,
    val append: Boolean = false,
    val discardErrors: Boolean = false,
    /** In an AND/OR list ended by `&`: the whole list runs beside the steps after it. */
    val background: Boolean = false,
    /** `{ list; }`, whose commands stand where the first of [commands] would. */
    val group: List<Step>? = null,
  )

  fun parse(line: String): List<Step> {
    val steps = mutableListOf<Step>()
    var commands = mutableListOf<List<String>>()
    var words = mutableListOf<String>()
    var group: List<Step>? = null
    var joiner = Joiner.ALWAYS
    var redirect: String? = null
    var append = false
    var discardErrors = false
    val word = StringBuilder()
    var inWord = false
    var pendingRedirect: String? = null // ">" or ">>" or "2>"

    fun endWord() {
      if (!inWord) return
      val text = word.toString()
      word.clear()
      inWord = false
      when (pendingRedirect) {
        null -> words += text
        "2>" -> if (text == "/dev/null") discardErrors = true
        else -> {
          redirect = text
          append = pendingRedirect == ">>"
        }
      }
      pendingRedirect = null
    }

    fun endCommand() {
      endWord()
      if (pendingRedirect != null)
        throw IllegalArgumentException("syntax error: redirection without a file")
      if (words.isNotEmpty()) commands += words
      words = mutableListOf()
    }

    fun endStep(next: Joiner, background: Boolean = false) {
      endCommand()
      if (commands.isNotEmpty() || group != null) {
        steps += Step(commands, joiner, redirect, append, discardErrors, group = group)
      }
      group = null
      if (background && steps.isNotEmpty()) {
        // `&&` and `||` bind tighter than `&`: back to where this list began.
        val start = steps.indexOfLast { it.after == Joiner.ALWAYS }.coerceAtLeast(0)
        for (i in start until steps.size) steps[i] = steps[i].copy(background = true)
      }
      commands = mutableListOf()
      redirect = null
      append = false
      discardErrors = false
      joiner = next
    }

    var i = 0
    while (i < line.length) {
      val c = line[i]
      when {
        c == '{' &&
          !inWord &&
          words.isEmpty() &&
          commands.isEmpty() &&
          group == null &&
          line.getOrNull(i + 1)?.isWhitespace() == true -> {
          val end = groupEnd(line, i)
          group = parse(line.substring(i + 1, end))
          i = end
        }
        c == '\'' -> {
          val end = line.indexOf('\'', i + 1)
          if (end < 0) throw IllegalArgumentException("syntax error: unterminated quoted string")
          word.append(line, i + 1, end)
          inWord = true
          i = end
        }
        c == '"' -> {
          i++
          while (i < line.length && line[i] != '"') {
            if (line[i] == '\\' && i + 1 < line.length && line[i + 1] in "\"\\$`") i++
            word.append(line[i])
            i++
          }
          if (i >= line.length)
            throw IllegalArgumentException("syntax error: unterminated quoted string")
          inWord = true
        }
        c == '\\' && i + 1 < line.length -> {
          word.append(line[i + 1])
          inWord = true
          i++
        }
        c.isWhitespace() -> endWord()
        c == ';' -> endStep(Joiner.ALWAYS)
        c == '&' && line.startsWith("&&", i) -> {
          endStep(Joiner.AND)
          i++
        }
        c == '|' && line.startsWith("||", i) -> {
          endStep(Joiner.OR)
          i++
        }
        c == '|' -> endCommand()
        c == '2' && !inWord && line.startsWith("2>&1", i) -> i += 3
        c == '2' && !inWord && line.startsWith("2>", i) -> {
          endWord()
          pendingRedirect = "2>"
          i++
        }
        c == '>' -> {
          endWord()
          pendingRedirect = if (line.startsWith(">>", i)) ">>".also { i++ } else ">"
        }
        c == '&' -> endStep(Joiner.ALWAYS, background = true)
        else -> {
          word.append(c)
          inWord = true
        }
      }
      i++
    }
    endStep(Joiner.ALWAYS)
    return steps
  }

  /** Where the `}` is that ends the group opened at [start]: one where a command could begin. */
  private fun groupEnd(line: String, start: Int): Int {
    var depth = 0
    var quote: Char? = null
    var begins = true
    var i = start
    while (i < line.length) {
      val c = line[i]
      when {
        quote != null -> {
          if (c == '\\' && quote == '"') i++ else if (c == quote) quote = null
        }
        c == '\\' -> i++
        c == '\'' || c == '"' -> quote = c
        c == '{' && begins && line.getOrNull(i + 1)?.isWhitespace() == true -> depth++
        c == '}' && begins -> if (--depth == 0) return i
      }
      if (quote != null || !c.isWhitespace()) {
        begins = quote == null && (c in ";&|" || (c == '{' && begins))
      }
      i++
    }
    throw IllegalArgumentException("syntax error: unexpected end of file, expecting '}'")
  }
}
