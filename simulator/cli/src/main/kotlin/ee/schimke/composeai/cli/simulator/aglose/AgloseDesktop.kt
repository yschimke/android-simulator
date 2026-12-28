package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.ApkFormFactor
import ee.schimke.composeai.cli.simulator.LaunchTopology
import ee.schimke.composeai.cli.simulator.LocalShare
import ee.schimke.composeai.cli.simulator.ManifestSignals
import ee.schimke.composeai.cli.simulator.PairedLaunch
import ee.schimke.composeai.cli.simulator.desktop.ApkLauncherInfo
import ee.schimke.composeai.cli.simulator.desktop.DesktopHostApprovals
import ee.schimke.composeai.cli.simulator.desktop.DesktopLaunch
import ee.schimke.composeai.cli.simulator.desktop.DesktopProfile
import ee.schimke.composeai.cli.simulator.desktop.DesktopSession
import ee.schimke.composeai.cli.simulator.flagValue
import ee.schimke.composeai.cli.simulator.flagValuesAll
import ee.schimke.composeai.simulator.launch.SimulatorJvm
import ee.schimke.composeai.simulator.launch.sandbox.Sandbox
import ee.schimke.composeai.simulator.launch.sandbox.SandboxFiles
import ee.schimke.composeai.simulator.launch.sandbox.SandboxPolicy
import ee.schimke.composeai.simulator.launch.sandbox.SandboxProxy
import java.awt.GraphicsEnvironment
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.concurrent.thread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `android-simulator <apk> --desktop` with the aglose backend: the same shell as the simulator's
 * ([DesktopSession]: its window, the links, pickers and clipboard of this computer, the saved data)
 * around [AgloseBridge], which runs in the sandbox with apksim and the app. The shell and the
 * bridge talk over the control channel, as the shell and the simulator's JVM do.
 */
internal class AgloseDesktop private constructor(private val options: Options) {

  /** A launch's options, checked: the shell's own, and the bridge's. */
  data class Options(
    /** The APK first; the bridge's own `--frames` and the like are added at the start. */
    val bridgeArgs: List<String>,
    val packageName: String,
    /** The app's profile, shared with the simulator; null for `--no-profile`. */
    val profile: DesktopProfile?,
    val links: String = "ask",
    val sandbox: String = "auto",
    val sandboxNetwork: String = "proxy",
    val allowHosts: Set<String> = emptySet(),
    val allowHostPorts: Set<Int> = emptySet(),
    val hostApproval: String? = null,
    /** `--control stdio`: an agent has the session too. */
    val control: Boolean = false,
    /** The shell plays the app's sound: `--audio host`, the default. */
    val sound: Boolean = true,
    val verbose: Boolean = false,
  ) {
    val apk: File
      get() = File(bridgeArgs.first())
  }

  sealed interface Launch {
    /** Not this class's: no `--desktop`, or not on apksim. */
    data object Other : Launch

    /** Nobody asked for apksim by the flag, and it cannot run this: the simulator does. */
    data class Simulator(val note: String) : Launch

    data class Refused(val message: String) : Launch

    data class Desktop(val options: Options) : Launch
  }

  private val log: (String) -> Unit = PairedLaunch::log

  /** Runs the app until its window closes or it ends; its exit status. */
  private fun run(): Int {
    val launcher =
      System.getenv(AgloseBridge.LAUNCHER_ENV)?.ifBlank { null }?.let { File(it).absoluteFile }
        // Here, as the sandbox has neither the network nor the cache to put it in.
        ?: AgloseInstall().launcher()
    check(launcher.canExecute()) { "not an executable: $launcher" }
    val choice = Sandbox.choose(options.sandbox)
    choice.warning?.let { log("android-simulator: $it") }
    val sandbox = choice.sandbox
    val sandboxed = sandbox !is Sandbox.None
    sandboxProblem(options, sandboxed)?.let { error(it) }

    // What the shell and the app share: the frames, the app's temporary files, the proxy's socket.
    val work = Files.createTempDirectory("android-simulator-desktop").toFile()
    // Files picked on this computer: the shell writes them and the app only reads them.
    val inbox =
      if (sandboxed) Files.createTempDirectory("android-simulator-inbox").toFile() else null
    val cleanup = Thread {
      runCatching { SandboxFiles.deleteTree(work) }
      inbox?.let { runCatching { SandboxFiles.deleteTree(it) } }
    }
    Runtime.getRuntime().addShutdownHook(cleanup)

    val profile = options.profile?.let(AgloseDesktopData::of)
    profile?.dir?.mkdirs()
    if (profile != null && AgloseSnapshots.FROM !in options.bridgeArgs) {
      AgloseDesktopData.adopt(options.profile, profile, options.packageName)?.let {
        log("android-simulator: $it")
      }
    }
    // apksim's converted classes and the running app's files. The app's own, so that no other app
    // can put classes there, and kept with its data, so that the next start is a quick one.
    val state = File(profile?.dir ?: work, "state").also(File::mkdirs)
    val tmp = File(work, "tmp").also(File::mkdirs)
    val home = File(work, "home").also(File::mkdirs)
    val shared = File(work, "shared").also(File::mkdirs)
    val frames = File(work, "frames")
    val socket =
      if (sandboxed && options.sandboxNetwork == "proxy") File(work, "proxy.sock") else null

    val launcherInfo = runCatching { ApkLauncherInfo.read(options.apk) }.getOrNull()
    DesktopLaunch.nameX11WindowClass(DesktopLaunch.wmClass(options.packageName))
    val share =
      options.apk.nameWithoutExtension.let {
        if (options.control) LocalShare.ofStdio(it) else LocalShare.ofWindow(it)
      }
    val agentOutput: ((String) -> Unit)? =
      when {
        options.control -> PairedLaunch::emit
        share != null -> { line ->
          share.line(line)
        }
        else -> null
      }
    val writable = setOfNotNull(work, profile?.dir)
    val session =
      DesktopSession(
        frames = frames,
        profile = profile,
        links = options.links,
        icons = launcherInfo?.let(DesktopLaunch::windowIcons).orEmpty(),
        initialTitle = launcherInfo?.label ?: options.packageName,
        initialWidthDp = DesktopLaunch.WIDTH_DP,
        initialHeightDp = DesktopLaunch.HEIGHT_DP,
        agentOutput = agentOutput,
        log = log,
        inbox = inbox,
        copyOut =
          if (sandboxed) {
            { source, target -> SandboxFiles.copyOut(sandbox, writable, source, target) }
          } else null,
        proxy =
          socket?.let {
            { onBlocked, approvals ->
              SandboxProxy(
                  it,
                  options.allowHosts,
                  options.allowHostPorts,
                  onBlocked,
                  approvals = approvals,
                )
                .start()
            }
          },
        hostApproval = options.hostApproval,
        sound = options.sound,
      )

    val bridgeArgs = buildList {
      addAll(options.bridgeArgs)
      addAll(listOf("--frames", frames.path, AgloseHost.FLAG, shared.path))
      if (AgloseSnapshots.FROM !in this && profile?.hasSnapshot() == true) {
        addAll(listOf(AgloseSnapshots.FROM, profile.snapshot.path))
      }
    }
    val command = command(launcher, state, tmp, home.takeIf { sandboxed }, socket, bridgeArgs)
    val wrapped =
      if (!sandboxed) command
      else
        sandbox.wrap(
          command,
          SandboxPolicy(
              read = setOfNotNull(launcher.parentFile, inbox) + distribution() + jdk(),
              write = writable,
              network =
                if (options.sandboxNetwork == "host") SandboxPolicy.Network.HOST
                else SandboxPolicy.Network.NONE,
              home = home,
            )
            .withPathsOf(command, System.getenv()),
        )
    if (options.verbose) log("android-simulator: ${wrapped.joinToString(" ")}")
    val process = ProcessBuilder(wrapped).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    val stop = Thread { process.destroy() }
    Runtime.getRuntime().addShutdownHook(stop)

    val requests = process.outputStream.bufferedWriter()
    fun send(line: String) {
      try {
        synchronized(requests) {
          requests.write(line)
          requests.newLine()
          requests.flush()
        }
      } catch (_: IOException) {
        // The app has ended, which the end of its output says.
      }
    }
    session.submit = { line ->
      share?.person(line)
      send(forBridge(line))
    }
    share?.onClient = { name, here ->
      session.notice(if (here) "$name joined this session" else "$name left")
    }
    session.end = {
      send("""{"id":"$QUIT","cmd":"quit"}""")
      if (!process.waitFor(QUIT_SECONDS, TimeUnit.SECONDS)) process.destroy()
    }
    if (agentOutput != null) {
      val input = session.agentInput((share?.input(null) ?: System.`in`).reader(Charsets.UTF_8))
      thread(isDaemon = true, name = "desktop-agent") {
        input.forEachLine { line ->
          if (line.isBlank()) return@forEachLine
          val answer = ownAnswer(line, session)
          if (answer == null) send(line) else agentOutput(answer)
        }
      }
    }
    session.start()
    process.inputStream.bufferedReader().forEachLine {
      // Nobody asked for that answer but this shell, which waits for the end.
      if ("\"id\":\"$QUIT\"" !in it) session.onLine(it)
    }
    val exit = process.waitFor()
    if (options.control) PairedLaunch.emit(PairedLaunch.exitedEvent("phone", exit))
    session.flushRecording()
    runCatching { Runtime.getRuntime().removeShutdownHook(stop) }
    return exit
  }

  /** `desktop` and `hosts` are the shell's to answer; null for any other line. */
  private fun ownAnswer(line: String, session: DesktopSession): String? {
    val request =
      runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: return null
    val answer: (JsonObject) -> JsonObject =
      when (request.string("cmd")) {
        "desktop" -> session::command
        "hosts" -> session::hosts
        else -> return null
      }
    val result = runCatching { answer(request) }
    return buildJsonObject {
      request["id"]?.let { put("id", it) }
      put("ok", result.isSuccess)
      result.onSuccess { put("result", it) }.onFailure { put("error", it.message ?: "$it") }
    }
      .toString()
  }

  /** This command line tool again as `aglose-bridge`, with what a launch in a sandbox needs. */
  private fun command(
    launcher: File,
    state: File,
    tmp: File,
    home: File?,
    socket: File?,
    bridgeArgs: List<String>,
  ): List<String> = buildList {
    // The sandbox clears the environment, so these are the command's own.
    add("/usr/bin/env")
    add("${AgloseBridge.LAUNCHER_ENV}=$launcher")
    add("APKSIM_HOME=$state")
    add("TMPDIR=$tmp")
    add(java().path)
    addAll(listOf("-Xmx192m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1"))
    addAll(listOf("-Djava.awt.headless=true", "-Djava.io.tmpdir=$tmp"))
    home?.let { add("-Duser.home=$it") }
    socket?.let { add("-D${SimulatorJvm.PROPERTY_PROXY_SOCKET}=$it") }
    addAll(cliProperties())
    addAll(listOf("-cp", System.getProperty("java.class.path"), MAIN_CLASS, "aglose-bridge"))
    addAll(bridgeArgs)
  }

  private fun jdk(): Set<File> = setOfNotNull(SandboxPolicy.jdkOf(java()))

  /** The folder with this tool's `lib/`, whose siblings are apksim's plugins. */
  private fun distribution(): Set<File> =
    System.getProperty("java.class.path")
      .split(File.pathSeparator)
      .map { File(it).absoluteFile }
      .filter { it.isFile && it.parentFile.name == "lib" }
      .mapNotNull { it.parentFile.parentFile }
      .toSet()

  companion object {
    private const val MAIN_CLASS = "ee.schimke.composeai.cli.simulator.SimulatorMainKt"
    private const val FLAG = "--desktop"
    private const val RECORD_AUDIO = "android.permission.RECORD_AUDIO"
    private const val QUIT = "shell-quit"
    private const val QUIT_SECONDS = 15L

    /** These options are the shell's, with a value and without; apksim has none of them. */
    private val VALUES =
      setOf(
        "--profile",
        "--links",
        "--sandbox",
        "--sandbox-network",
        "--allow-host",
        "--allow-host-ports",
        "--host-approval",
        "--control",
        AgloseAudio.FLAG,
      )
    private val FLAGS = setOf(FLAG, "--no-profile", "--no-sandbox")

    /** What the window decides, or is not there with one app in it. */
    private val CLASHES =
      listOf("--adb", "--scenario", "--pair", "--install", "--app", "--apps", "--instrument") +
        listOf("--headless", "--project", "--display", "--device", "--screen-size")

    /** These draw a watch face, not an app, and are the simulator's alone. */
    private val CLOCKS = setOf("--desk-clock", "--screensaver", "--still")

    fun run(options: Options): Int = AgloseDesktop(options).run()

    fun of(
      args: List<String>,
      env: (String) -> String? = System::getenv,
      hostScale: () -> Double = DesktopLaunch::hostScale,
      hasDisplay: () -> Boolean = { !GraphicsEnvironment.isHeadless() },
      formFactorOf: (File) -> ApkFormFactor = { ApkFormFactor.detect(it) },
      packageOf: (File) -> String = { ApkFormFactor.packageOf(it) ?: it.nameWithoutExtension },
      defaultProfile: (String) -> DesktopProfile = { DesktopProfile.defaultFor(it) },
      // Without the build yet: whether to wait for it is decided last.
      launch: (List<String>) -> AgloseLaunch = { AgloseLaunch.of(it, env, install = { null }) },
      install: () -> String? = { AgloseLaunch.install(env) },
      byDefault: () -> Boolean = {
        // Its sandbox is Linux's (bubblewrap), and nobody has tried this window on a Mac.
        System.getProperty("os.name").equals("Linux", true) &&
          (!env(AgloseBridge.LAUNCHER_ENV).isNullOrBlank() || AgloseInstall().unavailable() == null)
      },
      permissionsOf: (File) -> Set<String> = ::permissions,
      /**
       * Fetches the build for the next launch, when it is not here and nobody sees this one wait.
       */
      fetchLater: () -> Boolean = { fetchLater(env) },
    ): Launch {
      if (FLAG !in args || CLOCKS.any { it in args }) return Launch.Other
      val named = args.flagValuesAll("--backend").lastOrNull { '=' !in it }
      val asked = named ?: env(AgloseLaunch.ENV)?.trim()?.ifEmpty { null }
      val backend = asked ?: if (byDefault()) AgloseLaunch.BACKEND else LaunchTopology.ROBOLECTRIC
      if (backend == LaunchTopology.ROBOLECTRIC) return Launch.Other
      // An unknown name is for the ordinary launch to refuse.
      if (backend != AgloseLaunch.BACKEND) return Launch.Other
      fun unable(why: String): Launch =
        if (named != null) Launch.Refused("--backend ${AgloseLaunch.BACKEND} $FLAG: $why")
        else Launch.Simulator("this desktop app runs on Robolectric, not apksim: $why")

      val clash = CLASHES.filter { flag -> args.any { it == flag || it.startsWith("$flag=") } }
      if (clash.isNotEmpty()) {
        return unable("it runs one app in a window that sizes it; drop ${clash.joinToString()}")
      }
      if (!hasDisplay()) return unable("it needs a display for its window; there is none here")
      val links = args.flagValue("--links") ?: "ask"
      if (links !in DesktopLaunch.LINK_POLICIES) {
        return unable("--links is ${DesktopLaunch.LINK_POLICIES.joinToString()}, not $links")
      }
      val control = args.flagValue("--control")
      if (control != null && control != "stdio") return unable("--control supports only stdio")
      val network = args.flagValue("--sandbox-network") ?: "proxy"
      if (network !in NETWORKS) {
        return unable("--sandbox-network is ${NETWORKS.joinToString()}, not $network")
      }
      val approval = args.flagValue("--host-approval")
      if (approval != null && approval !in DesktopHostApprovals.MODES) {
        return unable(
          "--host-approval is ${DesktopHostApprovals.MODES.joinToString(" or ")}, not $approval",
        )
      }
      if (approval == DesktopHostApprovals.AGENT && control == null) {
        return unable("--host-approval agent asks the agent; add --control stdio")
      }
      val ports =
        args
          .flagValue("--allow-host-ports")
          ?.split(',')
          ?.map(String::trim)
          ?.filter(String::isNotEmpty)
          .orEmpty()
          .map {
            it.toIntOrNull()?.takeIf { port -> port in 1..65535 }
              ?: return unable("--allow-host-ports takes ports, e.g. 8080,9099; not $it")
          }
          .toSet()

      val rest = ownOptionsOut(args)
      val sound = args.flagValue(AgloseAudio.FLAG) ?: AgloseAudio.HOST
      if (sound !in AgloseAudio.MODES) {
        return unable("${AgloseAudio.FLAG} is ${AgloseAudio.MODES.joinToString()}, not $sound")
      }
      val sized = sized(rest, DesktopLaunch.dpi(hostScale()))
      val bridgeArgs =
        when (val made = launch(sized + listOf("--control", "stdio", "--headless"))) {
          // With no home screen here, an app that finishes or is left with Back opens again. Not
          // asked for above, where it would name apksim as the only one to run this.
          is AgloseLaunch.Aglose ->
            made.bridgeArgs - setOf("--keep-alive", AgloseBridge.RELAUNCH) + AgloseBridge.RELAUNCH
          is AgloseLaunch.Refused -> return Launch.Refused(made.message)
          // With nothing to say there is no app: the simulator has the words for that.
          is AgloseLaunch.Simulator ->
            return made.note?.let { Launch.Simulator(it) } ?: Launch.Other
        }
      val apk = File(bridgeArgs.first()).absoluteFile
      if (!apk.isFile) return Launch.Refused("no such APK: $apk")
      val form =
        args.flagValue("--form-factor")?.let { id -> ApkFormFactor.entries.find { it.id == id } }
      val shape = form ?: runCatching { formFactorOf(apk) }.getOrNull() ?: ApkFormFactor.PHONE
      if (shape != ApkFormFactor.PHONE)
        return unable("the window is a phone's, not a ${shape.id}'s")

      val pkg = packageOf(apk)
      val profile =
        when {
          "--no-profile" in args -> null
          else ->
            args.flagValue("--profile")?.let { DesktopProfile(File(it).absoluteFile) }
              ?: defaultProfile(pkg)
        }
      if (profile?.originFile?.isFile == true) {
        return unable(
          "$pkg came from a simulator server and goes back to it with its data, which only the " +
            "simulator's can (or --no-profile)",
        )
      }
      val options =
        Options(
          // The bridge runs in another folder.
          bridgeArgs =
            absolute(bridgeArgs) +
              // In the sandbox it has no speakers: it hands the samples to the shell.
              listOf(AgloseAudio.FLAG, if (sound == AgloseAudio.HOST) AgloseAudio.SHELL else sound),
          packageName = pkg,
          profile = profile,
          links = links,
          sandbox = if ("--no-sandbox" in args) "none" else args.flagValue("--sandbox") ?: "auto",
          sandboxNetwork = network,
          allowHosts = args.flagValuesAll("--allow-host").map(String::lowercase).toSet(),
          allowHostPorts = ports,
          hostApproval = approval,
          control = control != null,
          sound = sound == AgloseAudio.HOST,
          verbose = "--verbose" in args || "-v" in args,
        )
      if (options.sandbox !in Sandbox.MODES) {
        return unable("--sandbox is ${Sandbox.MODES.joinToString()}, not ${options.sandbox}")
      }
      if (options.sandbox == "none")
        sandboxProblem(options, sandboxed = false)?.let {
          return unable(it)
        }
      // What a person would lose by a move that they did not ask for.
      if (asked == null) {
        if (RECORD_AUDIO in permissionsOf(apk)) {
          return unable("it can record sound, and apksim has no microphone")
        }
        if (profile != null) {
          if (AgloseDesktopData.staysBehind(profile, AgloseDesktopData.of(profile))) {
            return unable("its data here is encrypted with keys that apksim cannot take over")
          }
        }
        // An agent reads what this says meanwhile.
        if (control == null && fetchLater()) {
          return unable("apksim is being downloaded, and the next launch has it")
        }
      }
      if (named == null)
        install()?.let {
          return unable(it)
        }
      return Launch.Desktop(options)
    }

    private fun permissions(apk: File): Set<String> = runCatching {
      ZipFile(apk).use { zip ->
        ManifestSignals.read(
            zip.getInputStream(zip.getEntry("AndroidManifest.xml")).readBytes(),
          )
          .permissions
      }
    }
      .getOrDefault(emptySet())

    /**
     * An app opened from the computer's menu has nowhere to say that it downloads 400 MB first. It
     * then starts in the simulator, and a process of its own fetches the build meanwhile.
     */
    private fun fetchLater(env: (String) -> String?): Boolean {
      if (!env(AgloseBridge.LAUNCHER_ENV).isNullOrBlank()) return false
      if (hasTerminal() || !AgloseInstall().missing()) return false
      runCatching {
        ProcessBuilder(
            listOf(java().path, "-Xmx192m") +
              cliProperties() +
              listOf("-cp", System.getProperty("java.class.path"), MAIN_CLASS) +
              listOf("aglose-bridge", "--install"),
          )
          .redirectInput(ProcessBuilder.Redirect.from(NOWHERE))
          .redirectOutput(ProcessBuilder.Redirect.DISCARD)
          .redirectError(ProcessBuilder.Redirect.DISCARD)
          .start()
      }
      return true
    }

    /** From Java 22 on there is a console without a terminal too, and it can tell. */
    private fun hasTerminal(): Boolean {
      val console = System.console() ?: return false
      return runCatching { console.javaClass.getMethod("isTerminal").invoke(console) as Boolean }
        .getOrDefault(true)
    }

    private val NOWHERE = File("/dev/null")

    private fun java() = File(System.getProperty("java.home"), "bin/java")

    /** Where this distribution's parts are, when it was started with other places for them. */
    private fun cliProperties(): List<String> =
      System.getProperties()
        .filterKeys { "$it".startsWith("composeai.cli.") }
        .map { (name, value) -> "-D$name=$value" }

    /** What [options] ask of the sandbox that it does not give, or that there is none to give. */
    private fun sandboxProblem(options: Options, sandboxed: Boolean): String? {
      val proxied = sandboxed && options.sandboxNetwork == "proxy"
      val asked =
        listOfNotNull(
          "--allow-host".takeIf { options.allowHosts.isNotEmpty() },
          "--allow-host-ports".takeIf { options.allowHostPorts.isNotEmpty() },
          "--host-approval".takeIf { options.hostApproval != null },
        )
      return when {
        !proxied && asked.isNotEmpty() ->
          "${asked.joinToString()} is about the sandbox's proxy; it needs the sandbox and " +
            "--sandbox-network proxy"
        sandboxed && "--debug" in options.bridgeArgs ->
          "--debug opens a port on this computer, which the sandbox does not; add --no-sandbox"
        else -> null
      }
    }

    private fun ownOptionsOut(args: List<String>): List<String> = buildList {
      var i = 0
      while (i < args.size) {
        val arg = args[i++]
        when (arg.substringBefore('=')) {
          in FLAGS -> {}
          in VALUES -> if ('=' !in arg) i++
          else -> add(arg)
        }
      }
    }

    /** The window's first size and this screen's density, unless `--qualifiers` has a size. */
    private fun sized(args: List<String>, dpi: Int): List<String> {
      val given = args.flagValue("--qualifiers")
      if (given != null && Regex("(^|-)w\\d+dp").containsMatchIn(given)) return args
      val size = "w${DesktopLaunch.WIDTH_DP}dp-h${DesktopLaunch.HEIGHT_DP}dp-${dpi}dpi"
      if (given == null) return args + listOf("--qualifiers", size)
      return args + listOf("--qualifiers", "${given.trimStart('+')}-$size")
    }

    private fun absolute(args: List<String>): List<String> = args.mapIndexed { i, arg ->
      val path = i == 0 || args[i - 1] in PATHS
      if (path) File(arg).absolutePath else arg
    }

    /** The bridge's options that name a file of this computer. */
    private val PATHS = setOf(AgloseBridge.REPLAY, AgloseSnapshots.FROM, AgloseState.FLAG)
    private val NETWORKS = listOf("proxy", "none", "host")

    /**
     * The shell's [line] as the bridge takes it, which refuses a field it has no use for: it never
     * waits for the screen to settle, and apksim's clips have no label.
     */
    internal fun forBridge(line: String): String {
      val request =
        runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: return line
      val dropped =
        when (request.string("cmd")) {
          "scroll",
          "wait" -> return line
          "clipboard" -> setOf("settleMs", "label")
          else -> setOf("settleMs")
        }
      return JsonObject(request - dropped).toString()
    }
  }
}
