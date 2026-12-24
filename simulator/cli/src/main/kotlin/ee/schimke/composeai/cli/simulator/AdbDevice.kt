package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.cli.simulator.remote.RemoteAdb
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** `adb`, for the device [serial]; [adb] is the binary. Every command is one run of it. */
internal class AdbDevice(val serial: String, private val adb: String = RemoteAdb.adbBinary()) {
  class Run(val exit: Int, val stdout: ByteArray, val stderr: String) {
    fun text(): String = stdout.toString(Charsets.UTF_8).replace("\r\n", "\n").trim()
  }

  fun adb(args: List<String>, timeoutMs: Long = COMMAND_TIMEOUT_MS): Run =
    run(adb, listOf("-s", serial) + args, timeoutMs)

  /** [args] in the device's shell, each one word of it whatever it holds. */
  fun shell(vararg args: String, timeoutMs: Long = COMMAND_TIMEOUT_MS): Run =
    script(args.joinToString(" ", transform = ::quote), timeoutMs)

  /** A line of the device's shell, as it is. */
  fun script(line: String, timeoutMs: Long = COMMAND_TIMEOUT_MS): Run =
    adb(listOf("shell", line), timeoutMs)

  /** A command left running, its output and errors together. */
  fun start(vararg args: String): Process =
    process(adb, listOf("-s", serial) + args).redirectErrorStream(true).start().also {
      it.outputStream.close()
    }

  companion object {
    const val COMMAND_TIMEOUT_MS = 30_000L
    const val SERIAL_ENV = "ANDROID_SERIAL"
    private const val TIMED_OUT = 124

    /** What a shell reads as [word]. */
    fun quote(word: String): String = "'" + word.replace("'", "'\\''") + "'"

    /**
     * The device to use: [asked] (`--serial`), else `ANDROID_SERIAL`, else the only one attached.
     * Never one of several: the app would be installed on whichever came first.
     */
    fun find(
      asked: String?,
      adb: String = RemoteAdb.adbBinary(),
      env: (String) -> String? = System::getenv,
    ): AdbDevice {
      (asked ?: env(SERIAL_ENV)?.takeIf(String::isNotBlank))?.let {
        return AdbDevice(it, adb)
      }
      val list = run(adb, listOf("devices"), COMMAND_TIMEOUT_MS)
      check(list.exit == 0) { "adb devices: ${list.stderr.ifBlank { list.text() }.trim()}" }
      val devices = devicesOf(list.text())
      val ready = devices.filterValues { it == "device" }.keys
      check(ready.isNotEmpty()) {
        if (devices.isEmpty()) "adb has no device: connect one, or start an emulator"
        else
          "adb has no device ready: " +
            devices.entries.joinToString { (serial, state) -> "$serial is $state" }
      }
      check(ready.size == 1) {
        "adb has several devices; name one with --serial: ${ready.joinToString()}"
      }
      return AdbDevice(ready.single(), adb)
    }

    /** `adb devices`' answer: each serial and its state. */
    internal fun devicesOf(text: String): Map<String, String> =
      text
        .lines()
        .dropWhile { !it.startsWith("List of devices") }
        .drop(1)
        .mapNotNull { line ->
          line.split('\t').takeIf { it.size == 2 }?.let { it[0] to it[1].trim() }
        }
        .toMap()

    private fun process(adb: String, args: List<String>): ProcessBuilder =
      ProcessBuilder(listOf(adb) + args).apply { RemoteAdb.withoutCredentials(environment()) }

    private fun run(adb: String, args: List<String>, timeoutMs: Long): Run {
      val process =
        try {
          process(adb, args).start()
        } catch (e: IOException) {
          throw IllegalStateException("no adb: set ANDROID_HOME or put platform-tools on PATH", e)
        }
      process.outputStream.close()
      val stdout = CompletableFuture.supplyAsync { process.inputStream.readBytes() }
      val stderr = CompletableFuture.supplyAsync { process.errorStream.reader().readText() }
      // The first command starts adb's server, which may keep these open after adb has ended.
      if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
        process.destroyForcibly()
        return Run(TIMED_OUT, ByteArray(0), "timed out after ${timeoutMs / 1000}s")
      }
      return Run(
        process.exitValue(),
        runCatching { stdout.get(OUTPUT_WAIT_S, TimeUnit.SECONDS) }.getOrDefault(ByteArray(0)),
        runCatching { stderr.get(OUTPUT_WAIT_S, TimeUnit.SECONDS) }.getOrDefault(""),
      )
    }

    private const val OUTPUT_WAIT_S = 5L
  }
}
