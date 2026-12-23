package ee.schimke.composeai.cli.simulator.device

import ee.schimke.composeai.cli.simulator.ApkFormFactor
import ee.schimke.composeai.cli.simulator.SplitApks
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * `pm` / `cmd package` as far as packages go: `install` (from a pushed file or streamed with `-S`),
 * the session commands Android Studio and `adb install-multiple` use (`install-create`,
 * `install-write`, `install-commit`, `install-abandon`), `uninstall`, `list packages`, `path`,
 * `list features` and `list users`. Everything else of `pm` the simulator answers.
 *
 * Output follows the platform's `PackageManagerShellCommand` word for word where tools parse it:
 * `Success`, `Failure [REASON: message]`, `Success: created install session [id]`.
 */
internal class PackageInstaller(private val device: VirtualDevice) {

  private class Session(val dir: File)

  private val sessions = ConcurrentHashMap<Int, Session>()
  private val nextSession = AtomicInteger(1_000_000 + (System.nanoTime() % 1000).toInt())

  /** Runs `pm <args>`, or returns null for a subcommand the simulator answers instead. */
  fun run(args: List<String>, stdin: InputStream, out: ShellOutput): Int? {
    val sub = args.firstOrNull() ?: return out.fail("pm: no command")
    val rest = args.drop(1)
    return when (sub) {
      "install" -> install(rest, stdin, out)
      "install-create" -> {
        val id = nextSession.getAndIncrement()
        sessions[id] =
          Session(Files.createTempDirectory(device.config.dir.toPath(), "session").toFile())
        out.line("Success: created install session [$id]")
      }
      "install-write" -> write(rest, stdin, out)
      "install-commit" -> commit(rest, out)
      "install-abandon",
      "install-destroy" -> {
        val id = rest.lastOrNull()?.toIntOrNull()
        sessions.remove(id)?.dir?.deleteRecursively()
        out.line("Success")
      }
      "uninstall" -> {
        val pkg =
          rest.lastOrNull { !it.startsWith("-") && it != "0" }
            ?: return out.fail("pm uninstall: no package")
        if (device.uninstall(pkg)) out.line("Success")
        else out.line("Failure [DELETE_FAILED_INTERNAL_ERROR]", exit = 1)
      }
      "list" ->
        when (rest.firstOrNull()) {
          "packages" -> listPackages(rest.drop(1), out)
          "instrumentation" -> listInstrumentation(rest.drop(1), out)
          "features" -> features().forEach { out.line("feature:$it") }.let { 0 }
          "users" -> {
            out.line("Users:")
            out.line("\tUserInfo{0:Owner:c13} running")
          }
          "libraries" -> 0
          else -> null
        }
      "path" -> {
        val pkg = rest.lastOrNull() ?: return out.fail("pm path: no package")
        val apk = apkOf(pkg) ?: return out.line("", exit = 1)
        out.line("package:$apk")
      }
      "get-max-users" -> out.line("Maximum supported users: 1")
      "get-install-location" -> out.line("0[auto]")
      else -> null
    }
  }

  private fun install(args: List<String>, stdin: InputStream, out: ShellOutput): Int {
    val options = Options.parse(args)
    var tempFile: File? = null
    val apk =
      if (options.positional.isEmpty() || options.positional.single() == "-") {
        val size = options.size ?: return out.fail("Error: APK content must be streamed with -S")
        val file = Files.createTempFile(device.config.dir.toPath(), "stream", ".apk").toFile()
        tempFile = file
        val written = file.outputStream().use { copy(stdin, it, size) }
        if (written != size) {
          file.delete()
          return out.failure("INSTALL_FAILED_INVALID_APK", "expected $size bytes, got $written")
        }
        file
      } else {
        devicePath(options.positional.first()) ?: return out.failure("INSTALL_FAILED_INVALID_URI")
      }
    return try {
      commitApks(listOf(apk), out)
    } finally {
      tempFile?.delete()
    }
  }

  private fun write(args: List<String>, stdin: InputStream, out: ShellOutput): Int {
    val options = Options.parse(args)
    val id = options.positional.getOrNull(0)?.toIntOrNull()
    val session =
      sessions[id] ?: return out.failure("INSTALL_FAILED_INTERNAL_ERROR", "no session $id")
    val name = options.positional.getOrNull(1) ?: "base.apk"
    val source = options.positional.getOrNull(2)
    val target =
      File(session.dir, File(name).name.let { if (it.endsWith(".apk")) it else "$it.apk" })
    val written =
      if (source == null || source == "-") {
        val size = options.size ?: return out.fail("Error: -S is required to stream")
        target.outputStream().use { copy(stdin, it, size) }
      } else {
        val file = devicePath(source) ?: return out.failure("INSTALL_FAILED_INVALID_URI")
        file.copyTo(target, overwrite = true).length()
      }
    return out.line("Success: streamed $written bytes")
  }

  private fun commit(args: List<String>, out: ShellOutput): Int {
    val id = args.lastOrNull()?.toIntOrNull()
    val session =
      sessions.remove(id) ?: return out.failure("INSTALL_FAILED_INTERNAL_ERROR", "no session $id")
    val apks = session.dir.listFiles().orEmpty().filter { it.isFile }.sortedBy { it.name }
    try {
      return commitApks(apks, out)
    } finally {
      session.dir.deleteRecursively()
    }
  }

  /**
   * Installs [apks]: one APK as it is, a base and its splits (config, ABI, density, dynamic
   * features) merged into one first ([SplitApks]), as the simulator runs one APK.
   */
  private fun commitApks(apks: List<File>, out: ShellOutput): Int {
    if (apks.isEmpty()) return out.failure("INSTALL_FAILED_INVALID_APK", "no APK in the session")
    var merged: File? = null
    return try {
      val apk =
        if (apks.size == 1) {
          apks.single()
        } else {
          val target = Files.createTempFile(device.config.dir.toPath(), "merged", ".apk").toFile()
          merged = target
          try {
            val result = SplitApks.merge(apks, target)
            device.log("merged ${result.packageName}'s base and ${result.splits.size} split(s)")
          } catch (e: SplitApks.Unsupported) {
            return out.failure(
              "INSTALL_FAILED_INVALID_APK",
              "cannot merge the splits: ${e.message}",
            )
          }
          target
        }
      val installed = device.install(apk)
      device.log("installed ${installed.packageName}")
      out.line("Success")
    } catch (e: Exception) {
      out.failure("INSTALL_FAILED_INTERNAL_ERROR", e.message ?: e.toString())
    } finally {
      merged?.delete()
    }
  }

  private fun listPackages(args: List<String>, out: ShellOutput): Int {
    val showPath = "-f" in args
    val thirdParty = "-3" in args
    val system = "-s" in args
    val filter = args.lastOrNull {
      !it.startsWith("-") && it != "0" && args.getOrNull(args.indexOf(it) - 1) != "--user"
    }
    val all = buildList {
      if (!thirdParty) add(VirtualDevice.SYSTEM_PACKAGE to device.config.systemApk.path)
      if (!system) packagesOnDevice().forEach { add(it to "/data/app/$it/base.apk") }
    }
    for ((pkg, path) in all) {
      if (filter != null && !pkg.contains(filter)) continue
      out.line(if (showPath) "package:$path=$pkg" else "package:$pkg")
    }
    return 0
  }

  /** What `adb install` put here: the app, then what is beside it. */
  private fun packagesOnDevice(): List<String> =
    listOfNotNull(device.installed?.packageName) + device.helpers.keys.sorted()

  /** `pm list instrumentation [<target package>]`. */
  private fun listInstrumentation(args: List<String>, out: ShellOutput): Int {
    val target = args.lastOrNull { !it.startsWith("-") }
    for (helper in device.helpers.values.sortedBy { it.packageName }) {
      for (declared in helper.signals.instrumentations) {
        if (target != null && declared.targetPackage != target) continue
        val component = "${helper.packageName}/${declared.name}"
        out.line("instrumentation:$component (target=${declared.targetPackage})")
      }
    }
    return 0
  }

  /**
   * `dumpsys package <pkg>`: what tools read of an installed one. Null when the simulator has more
   * to tell, or knows of the package and this does not.
   */
  fun dump(pkg: String, out: ShellOutput): Int? {
    val helper = device.helpers[pkg]
    val signals =
      helper?.signals
        ?: device.installed?.takeIf { it.packageName == pkg }?.let { ApkRole.signalsOf(it.apk) }
        ?: return null
    out.line("Packages:")
    out.line("  Package [$pkg] (${Integer.toHexString(pkg.hashCode())}):")
    out.line("    codePath=/data/app/$pkg")
    out.line("    versionCode=${signals.versionCode ?: 0}")
    signals.versionName?.let { out.line("    versionName=$it") }
    // The simulator tells the rest of the app, which it runs; it knows no other package.
    return if (helper != null) 0 else null
  }

  fun apkOf(pkg: String): String? =
    when {
      pkg in packagesOnDevice() -> "/data/app/$pkg/base.apk"
      pkg == VirtualDevice.SYSTEM_PACKAGE -> "/system/app/Simulator/Simulator.apk"
      else -> null
    }

  fun features(): List<String> = buildList {
    add("android.hardware.bluetooth")
    add("android.hardware.bluetooth_le")
    add("android.hardware.faketouch")
    add("android.hardware.location")
    add("android.hardware.location.gps")
    add("android.hardware.screen.portrait")
    add("android.hardware.touchscreen")
    add("android.hardware.wifi")
    add("android.software.app_widgets")
    if (device.config.formFactor == ApkFormFactor.WEAR) {
      add("android.hardware.type.watch")
    } else if (device.config.formFactor == ApkFormFactor.TV) {
      add("android.hardware.screen.landscape")
      add(ApkFormFactor.LEANBACK_FEATURE)
      add("android.hardware.type.television")
    } else if (device.config.formFactor == ApkFormFactor.GLIMMER) {
      add("android.hardware.screen.landscape")
      add("android.hardware.type.xr_peripheral")
    } else if (device.config.formFactor == ApkFormFactor.XR) {
      add("android.hardware.screen.landscape")
      add("android.software.xr.api.spatial")
      add("android.software.xr.api.openxr")
    } else if (device.config.formFactor == ApkFormFactor.QUEST) {
      add("android.hardware.screen.landscape")
      add(ApkFormFactor.VR_HEADTRACKING_FEATURE)
      add("oculus.hardware.standalone_vr")
    } else if (device.config.formFactor == ApkFormFactor.CAR) {
      add("android.hardware.screen.landscape")
      add(ApkFormFactor.AUTOMOTIVE_FEATURE)
      add("android.hardware.touchscreen.multitouch")
      add("android.hardware.touchscreen.multitouch.distinct")
      add("android.hardware.touchscreen.multitouch.jazzhand")
    } else {
      add("android.hardware.screen.landscape")
      add("android.software.home_screen")
      add("android.hardware.touchscreen.multitouch")
      add("android.hardware.touchscreen.multitouch.distinct")
      add("android.hardware.touchscreen.multitouch.jazzhand")
      if (device.config.isFoldable) {
        add("android.hardware.sensor.hinge_angle")
      }
    }
  }

  private fun devicePath(path: String): File? = device.storage.resolve(path)?.takeIf { it.isFile }

  private class Options(val size: Long?, val positional: List<String>) {
    companion object {
      /** `pm install` options that take a value; every other option is a flag. */
      private val WITH_VALUE =
        setOf(
          "-S",
          "-i",
          "-p",
          "--user",
          "--install-reason",
          "--pkg",
          "--abi",
          "--originating-uri",
          "--referrer",
          "--install-location",
          "--force-uuid",
          "--staged-ready-timeout",
          "--update-ownership",
          "--apex-timeout",
        )

      fun parse(args: List<String>): Options {
        var size: Long? = null
        val positional = mutableListOf<String>()
        var i = 0
        while (i < args.size) {
          val arg = args[i]
          when {
            arg == "-S" -> size = args.getOrNull(++i)?.toLongOrNull()
            arg in WITH_VALUE -> i++
            arg.startsWith("-") && arg != "-" -> Unit
            else -> positional += arg
          }
          i++
        }
        return Options(size, positional)
      }
    }
  }

  private companion object {
    fun copy(input: InputStream, output: java.io.OutputStream, size: Long): Long {
      val buffer = ByteArray(64 * 1024)
      var left = size
      while (left > 0) {
        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
        if (n < 0) break
        output.write(buffer, 0, n)
        left -= n
      }
      return size - left
    }
  }
}
