package ee.schimke.composeai.cli.simulator.browser

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * A Chromium (or Chrome, or Edge) of the host's, started for `--browser host` with a profile of its
 * own that is deleted when it ends, and DevTools on a loopback port the OS picks
 * (`DevToolsActivePort` in the profile says which).
 *
 * The device's alias for the host, `10.0.2.2`, is mapped to `127.0.0.1` (`--host-resolver-rules`),
 * as the simulator maps it for the app's own traffic: a page the app opens on a server of the
 * host's loads in the host's browser too.
 */
internal class HostChromium
private constructor(
  private val process: Process,
  /** The temporary directory: the profile and the browser's log. */
  val dir: File,
  /** The browser's DevTools websocket, `ws://127.0.0.1:<port>/devtools/browser/<id>`. */
  val webSocketUrl: String,
  val binary: File,
  val headless: Boolean,
) : AutoCloseable {

  val log: File
    get() = File(dir, LOG_NAME)

  val alive: Boolean
    get() = process.isAlive

  override fun close() {
    process.toHandle().descendants().forEach { it.destroy() }
    process.destroy()
    if (!process.waitFor(STOP_GRACE_MS, TimeUnit.MILLISECONDS)) {
      process.toHandle().descendants().forEach { it.destroyForcibly() }
      process.destroyForcibly()
      process.waitFor(STOP_GRACE_MS, TimeUnit.MILLISECONDS)
    }
    dir.deleteRecursively()
  }

  companion object {
    /** A Chromium binary to use instead of the one found ([find]). */
    const val BINARY_ENV = "COMPOSE_PREVIEW_CHROMIUM"
    const val LOG_NAME = "chromium.log"
    const val HOST_ALIAS_RULE = "MAP 10.0.2.2 127.0.0.1"
    private const val START_TIMEOUT_MS = 30_000L
    /** Where the kernel says whether unprivileged user namespaces are restricted (Ubuntu). */
    private const val USERNS_RESTRICTION = "/proc/sys/kernel/apparmor_restrict_unprivileged_userns"
    private const val STOP_GRACE_MS = 3_000L
    private const val HEADLESS_WINDOW = "1280,900"
    private val LIBRARY_PATH_VARIABLES =
      setOf("LD_LIBRARY_PATH", "LD_PRELOAD", "DYLD_LIBRARY_PATH", "DYLD_INSERT_LIBRARIES")

    private val PATH_NAMES =
      listOf(
        "chromium",
        "chromium-browser",
        "google-chrome",
        "google-chrome-stable",
        "chrome",
        "microsoft-edge",
      )

    private val MAC_APPS =
      listOf(
        "/Applications/Chromium.app/Contents/MacOS/Chromium",
        "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
        "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge",
      )

    /** Where Playwright keeps its browsers' builds, under `chromium-<n>/`. */
    private fun playwrightDirs(env: Map<String, String>): List<File> {
      val home = System.getProperty("user.home") ?: ""
      return listOfNotNull(
        env["PLAYWRIGHT_BROWSERS_PATH"]?.takeIf { it.isNotBlank() && it != "0" }?.let(::File),
        File(home, ".cache/ms-playwright"),
        File(home, "Library/Caches/ms-playwright"),
      )
    }

    /**
     * The browser to start: [BINARY_ENV] if set, else the first Chromium-family browser on `PATH`,
     * in macOS's `/Applications`, or in Playwright's browser cache. Null when there is none.
     */
    fun find(env: Map<String, String> = System.getenv()): File? {
      env[BINARY_ENV]
        ?.takeIf { it.isNotBlank() }
        ?.let {
          return File(it)
        }
      val path = env["PATH"].orEmpty().split(File.pathSeparator).filter { it.isNotBlank() }
      for (name in PATH_NAMES) {
        for (dir in path) {
          val file = File(dir, name)
          if (file.isFile && file.canExecute()) return file
        }
      }
      MAC_APPS.map(::File)
        .firstOrNull { it.isFile }
        ?.let {
          return it
        }
      for (root in playwrightDirs(env)) {
        val builds =
          root.listFiles { f -> f.isDirectory && f.name.matches(Regex("chromium-\\d+")) }
            ?: continue
        for (build in builds.sortedByDescending { it.name.substringAfter('-').toIntOrNull() }) {
          listOf(
              "chrome-linux64/chrome",
              "chrome-linux/chrome",
              "chrome-mac/Chromium.app/Contents/MacOS/Chromium",
              "chrome-mac-arm64/Chromium.app/Contents/MacOS/Chromium",
            )
            .map { File(build, it) }
            .firstOrNull { it.isFile }
            ?.let {
              return it
            }
        }
      }
      return null
    }

    /** The command line [launch] runs. */
    fun command(binary: File, profile: File, headless: Boolean, noSandbox: Boolean): List<String> =
      buildList {
        add(binary.path)
        add("--remote-debugging-port=0")
        add("--user-data-dir=${profile.path}")
        add("--no-first-run")
        add("--no-default-browser-check")
        add("--disable-background-networking")
        add("--disable-sync")
        add("--password-store=basic")
        add("--use-mock-keychain")
        add("--host-resolver-rules=$HOST_ALIAS_RULE")
        if (headless) {
          add("--headless=new")
          add("--window-size=$HEADLESS_WINDOW")
        }
        // Where Chromium's sandbox cannot start ([sandboxUnavailable]).
        if (noSandbox) add("--no-sandbox")
        add("about:blank")
      }

    /**
     * Whether Chromium's sandbox cannot start here: as root, which Chromium refuses with it on (a
     * container's usual user), or where AppArmor keeps unprivileged processes from making user
     * namespaces (`kernel.apparmor_restrict_unprivileged_userns`, on by default since Ubuntu 23.10
     * and on GitHub's runners), which a browser without the distribution's own AppArmor profile
     * then needs. The pages are the app's own sign-in pages, in a throwaway profile.
     */
    fun sandboxUnavailable(
      user: String? = System.getProperty("user.name"),
      userNamespacesRestricted: () -> Boolean = {
        runCatching { File(USERNS_RESTRICTION).readText().trim() == "1" }.getOrDefault(false)
      },
    ): Boolean = user == "root" || userNamespacesRestricted()

    /**
     * Starts [binary] and waits for its DevTools endpoint. A browser that exits blaming its sandbox
     * is started once more without it.
     */
    fun launch(binary: File, headless: Boolean): HostChromium {
      val noSandbox = sandboxUnavailable()
      return try {
        launch(binary, headless, noSandbox)
      } catch (e: IllegalStateException) {
        if (noSandbox || e.message?.contains("sandbox", ignoreCase = true) != true) throw e
        launch(binary, headless, noSandbox = true)
      }
    }

    private fun launch(binary: File, headless: Boolean, noSandbox: Boolean): HostChromium {
      val dir = Files.createTempDirectory("compose-preview-browser").toFile()
      val profile = File(dir, "profile").also(File::mkdirs)
      val process =
        ProcessBuilder(command(binary, profile, headless, noSandbox))
          .redirectErrorStream(true)
          .redirectOutput(File(dir, LOG_NAME))
          .apply {
            // The libraries this process was given (the simulator's host natives, a toolkit's)
            // are not the browser's: a newer glib on the path stops it loading at all.
            environment().keys.removeAll(LIBRARY_PATH_VARIABLES)
          }
          .start()
          .also { it.outputStream.close() }
      val portFile = File(profile, "DevToolsActivePort")
      val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(START_TIMEOUT_MS)
      while (System.nanoTime() < deadline) {
        if (!process.isAlive) {
          val log = runCatching { File(dir, LOG_NAME).readText().takeLast(2_000) }.getOrNull()
          dir.deleteRecursively()
          throw IllegalStateException("$binary exited (${process.exitValue()}): $log")
        }
        val lines = runCatching { portFile.readLines() }.getOrNull()
        if (lines != null && lines.size >= 2 && lines[0].toIntOrNull() != null) {
          return HostChromium(
            process,
            dir,
            "ws://127.0.0.1:${lines[0].trim()}${lines[1].trim()}",
            binary,
            headless,
          )
        }
        Thread.sleep(50)
      }
      process.destroyForcibly()
      dir.deleteRecursively()
      throw IllegalStateException("$binary did not open DevTools in ${START_TIMEOUT_MS / 1000} s")
    }
  }
}
