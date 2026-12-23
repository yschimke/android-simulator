package ee.schimke.composeai.cli.simulator.device

import ee.schimke.composeai.cli.simulator.ManifestSignals
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * What an APK `adb install` was given is, by its manifest: the app the simulator runs, or something
 * installed beside it. A Robolectric sandbox is built around one APK, so installing an app replaces
 * the one before it; a device tool's helper must not, since it is there to work on that app.
 */
internal enum class ApkRole {
  APP,
  /** Declares `<instrumentation>` and no screen a person starts: kept beside the app. */
  INSTRUMENTATION,
  /** Nothing but input methods: the simulator types with its own keyboard and binds no other. */
  INPUT_METHOD;

  companion object {
    fun of(signals: ManifestSignals): ApkRole {
      val activities =
        signals.components.filter { it.kind == "activity" || it.kind == "activity-alias" }
      // androidx.test.core declares launcher activities of its own in every test APK's manifest.
      val launched = activities.any {
        LAUNCHER_CATEGORIES.any(it.categories::contains) && !it.name.startsWith("androidx.test.")
      }
      if (signals.instrumentations.isNotEmpty() && !launched) return INSTRUMENTATION
      val services = signals.components.filter { it.kind == "service" }
      if (
        activities.isEmpty() &&
          services.isNotEmpty() &&
          services.all { INPUT_METHOD_ACTION in it.actions }
      ) {
        return INPUT_METHOD
      }
      return APP
    }

    fun signalsOf(apk: File): ManifestSignals? = runCatching {
      ZipFile(apk).use { zip ->
        zip.getEntry("AndroidManifest.xml")?.let {
          ManifestSignals.read(zip.getInputStream(it).readBytes())
        }
      }
    }
      .getOrNull()

    private const val INPUT_METHOD_ACTION = "android.view.InputMethod"
    private val LAUNCHER_CATEGORIES =
      listOf("android.intent.category.LAUNCHER", "android.intent.category.LEANBACK_LAUNCHER")
  }
}

/** An APK installed beside the app for the instrumentation it declares, its classes converted. */
internal class HelperPackage(
  val packageName: String,
  val apk: File,
  val classes: File,
  val signals: ManifestSignals,
)

/** One `instrumentation` event of a run: a status, or its end. */
internal class InstrumentationEvent(
  val finished: Boolean,
  val code: Int,
  val results: Map<String, String>,
)

/** The simulator's `instrumentation` events, to the `am instrument` that started each run. */
internal class InstrumentationHub {
  private val runs = ConcurrentHashMap<String, (InstrumentationEvent) -> Unit>()
  private val ids = AtomicLong()

  fun nextId(): String = "am-${ids.incrementAndGet()}"

  fun subscribe(run: String, listener: (InstrumentationEvent) -> Unit): AutoCloseable {
    runs[run] = listener
    return AutoCloseable { runs.remove(run) }
  }

  /** Whether [line] is an event of a run started here, which it hands to whoever waits for it. */
  fun offer(line: String): Boolean {
    if (!line.contains("\"instrumentation\"")) return false
    val json =
      runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: return false
    if ((json["event"] as? JsonPrimitive)?.contentOrNull != "instrumentation") return false
    val run = (json["run"] as? JsonPrimitive)?.contentOrNull ?: return false
    val listener = runs[run] ?: return false
    listener(
      InstrumentationEvent(
        finished = (json["kind"] as? JsonPrimitive)?.contentOrNull == "finished",
        code = (json["code"] as? JsonPrimitive)?.intOrNull ?: 0,
        results =
          (json["results"] as? JsonObject).orEmpty().mapValues {
            (it.value as? JsonPrimitive)?.contentOrNull ?: it.value.toString()
          },
      ),
    )
    return true
  }
}

/** `am instrument`'s arguments. */
internal class InstrumentOptions(
  val component: String,
  val wait: Boolean,
  val raw: Boolean,
  val arguments: Map<String, String>,
) {
  companion object {
    private val FLAGS =
      setOf(
        "--no-window-animation",
        "--no_window_animation",
        "--no-hidden-api-checks",
        "--no-test-api-access",
        "--no-isolated-storage",
        "--no-logcat",
        "--no-restart",
        "--always-check-signature",
      )

    /** [args] after `instrument`; throws [IllegalArgumentException] with what is wrong. */
    fun parse(args: List<String>): InstrumentOptions {
      var component: String? = null
      var wait = false
      var raw = false
      val arguments = linkedMapOf<String, String>()
      var i = 0
      fun value(option: String): String =
        args.getOrNull(++i) ?: throw IllegalArgumentException("Argument expected after \"$option\"")
      while (i < args.size) {
        when (val arg = args[i]) {
          "-w" -> wait = true
          "-r" -> raw = true
          "-e" -> arguments[value(arg)] = value(arg)
          "--user",
          "--abi" -> value(arg)
          in FLAGS -> Unit
          else -> {
            if (arg.startsWith("-")) throw IllegalArgumentException("Unknown option: $arg")
            component = arg
          }
        }
        i++
      }
      val target =
        component ?: throw IllegalArgumentException("Argument expected after \"instrument\"")
      return InstrumentOptions(target, wait, raw, arguments)
    }
  }
}

/** `am instrument`: a helper APK's instrumentation, run beside the app. */
internal class DeviceInstrumentation(private val device: VirtualDevice) {

  fun run(args: List<String>, out: ShellOutput): Int {
    val options =
      try {
        InstrumentOptions.parse(args)
      } catch (e: IllegalArgumentException) {
        return out.fail("Error: ${e.message}")
      }
    val pkg = options.component.substringBefore('/')
    val name = options.component.substringAfter('/', "")
    val className = if (name.startsWith(".")) pkg + name else name
    val helper = device.helpers[pkg]
    val declared = helper?.signals?.instrumentations?.firstOrNull { it.name == className }
    if (helper == null || declared == null) {
      return notFound(
        options,
        "Unable to find instrumentation info for: ComponentInfo{$pkg/$className}",
        out,
      )
    }
    if (declared.targetPackage != pkg) {
      return notFound(
        options,
        "$pkg instruments ${declared.targetPackage}; the simulator's adb device runs only " +
          "instrumentation that targets its own package. Run an app's tests with: " +
          "android-simulator <app.apk> --instrument <test.apk>",
        out,
      )
    }
    val run = device.instrumentation.nextId()
    val events = LinkedBlockingQueue<InstrumentationEvent>()
    device.instrumentation
      .subscribe(run) { events.put(it) }
      .use {
        val simulator = device.simulator()
        try {
          simulator.request(
            "instrument",
            "op" to JsonPrimitive("start"),
            "run" to JsonPrimitive(run),
            "component" to JsonPrimitive("$pkg/$className"),
            "apk" to JsonPrimitive(helper.apk.absolutePath),
            "classes" to JsonPrimitive(helper.classes.absolutePath),
            "arguments" to JsonObject(options.arguments.mapValues { JsonPrimitive(it.value) }),
          )
        } catch (e: SimulatorLink.SimulatorError) {
          return notFound(options, AdbText.error(e.message ?: "failed"), out)
        }
        if (!options.wait) return 0
        while (true) {
          val event = events.poll(250, TimeUnit.MILLISECONDS)
          if (event == null) {
            // An install, a reboot or a crash took the process the helper ran in.
            if (simulator.alive || events.isNotEmpty()) continue
            return out.line("INSTRUMENTATION_ABORTED: System has crashed.")
          }
          try {
            print(event, options.raw, out)
          } catch (_: IOException) {
            // The client went away; the helper runs on, as on a device.
            return 0
          }
          if (event.finished) return 0
        }
      }
  }

  /** As `am` reports an instrumentation the system does not start. */
  private fun notFound(options: InstrumentOptions, error: String, out: ShellOutput): Int {
    if (options.wait) {
      out.line("INSTRUMENTATION_STATUS: Error=$error")
      out.line("INSTRUMENTATION_STATUS: id=ActivityManagerService")
      out.line("INSTRUMENTATION_STATUS_CODE: -1")
    }
    out.err("android.util.AndroidException: INSTRUMENTATION_FAILED: ${options.component}")
    if (!options.wait) out.err(error)
    return 1
  }

  companion object {
    /** `Instrumentation.REPORT_KEY_STREAMRESULT`: what a runner has formatted for a person. */
    private const val STREAM = "stream"

    /** [event] as `am instrument`'s `TextStatusReporter` prints it, `-r` being [raw]. */
    fun print(event: InstrumentationEvent, raw: Boolean, out: ShellOutput) {
      val pretty = event.results[STREAM].takeIf { !raw }
      val text =
        if (pretty != null) {
          if (event.finished) pretty + "\n" else pretty
        } else {
          val kind = if (event.finished) "RESULT" else "STATUS"
          val code = if (event.finished) "CODE" else "STATUS_CODE"
          event.results.toSortedMap().entries.joinToString("") { (k, v) ->
            "INSTRUMENTATION_$kind: $k=$v\n"
          } + "INSTRUMENTATION_$code: ${event.code}\n"
        }
      out.write(text.toByteArray())
      out.stdout.flush()
    }
  }
}
