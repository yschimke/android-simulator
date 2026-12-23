package ee.schimke.composeai.cli.simulator.device

import com.google.protobuf.CodedOutputStream
import ee.schimke.composeai.cli.simulator.ApkFormFactor
import ee.schimke.composeai.cli.simulator.ManifestSignals
import java.io.ByteArrayOutputStream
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
  /**
   * No screen a person starts, and nothing the system UI shows for it either: kept beside the app,
   * as the package a tool's instrumentation targets. `am start` of one makes it the app
   * ([VirtualDevice.promote]).
   */
  COMPANION,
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
      return if (launched || showsElsewhere(signals)) APP else COMPANION
    }

    /** Whether an APK with no launcher activity still puts something on a screen: a surface. */
    private fun showsElsewhere(signals: ManifestSignals): Boolean =
      !signals.hasCode ||
        ApkFormFactor.WATCH_FEATURE in signals.features ||
        ApkFormFactor.WATCH_FACE_FORMAT_PROPERTY in signals.properties ||
        signals.projectedActivities.isNotEmpty() ||
        signals.components.any { component -> component.actions.any { it in SURFACE_ACTIONS } }

    fun signalsOf(apk: File): ManifestSignals? = runCatching {
      ZipFile(apk).use { zip ->
        zip.getEntry("AndroidManifest.xml")?.let {
          ManifestSignals.read(zip.getInputStream(it).readBytes())
        }
      }
    }
      .getOrNull()

    /** What the system UI, a car or a glasses host binds or broadcasts to for something to show. */
    private val SURFACE_ACTIONS =
      ApkFormFactor.WEAR_SURFACE_ACTIONS +
        setOf(
          ApkFormFactor.CAR_APP_SERVICE,
          "androidx.wear.tiles.action.BIND_TILE_PROVIDER",
          "android.appwidget.action.APPWIDGET_UPDATE",
          "android.service.wallpaper.WallpaperService",
          "android.service.dreams.DreamService",
          "android.service.quicksettings.action.QS_TILE",
        )

    private const val INPUT_METHOD_ACTION = "android.view.InputMethod"
    private val LAUNCHER_CATEGORIES =
      listOf(
        "android.intent.category.LAUNCHER",
        ApkFormFactor.LEANBACK_LAUNCHER_CATEGORY,
        ApkFormFactor.OCULUS_VR_CATEGORY,
      )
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
  /** The keys of [results] whose value was an `int` in the bundle; only `-m` tells them apart. */
  val integers: Set<String> = emptySet(),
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
        integers =
          (json["results"] as? JsonObject)
            .orEmpty()
            .filterValues { it is JsonPrimitive && !it.isString && it.intOrNull != null }
            .keys,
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
  /** `-m`: the output is `InstrumentationData.Session` messages, for a program to read. */
  val proto: Boolean,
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
      var proto = false
      val arguments = linkedMapOf<String, String>()
      var i = 0
      fun value(option: String): String =
        args.getOrNull(++i) ?: throw IllegalArgumentException("Argument expected after \"$option\"")
      while (i < args.size) {
        when (val arg = args[i]) {
          "-w" -> wait = true
          "-r" -> raw = true
          "-m" -> {
            proto = true
            wait = true
          }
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
      return InstrumentOptions(target, wait, raw, proto, arguments)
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
    val target =
      if (declared.targetPackage == pkg) null
      else {
        device.companion(declared.targetPackage)
          ?: return notFound(
            options,
            if (declared.targetPackage == device.installed?.packageName) {
              "$pkg instruments the app, ${declared.targetPackage}; the simulator's adb device " +
                "runs only instrumentation of a package beside it. Run an app's tests with: " +
                "android-simulator <app.apk> --instrument <test.apk>"
            } else {
              "Unable to find instrumentation target package: ${declared.targetPackage}"
            },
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
            *listOfNotNull(
                target?.let {
                  "target" to
                    JsonObject(
                      mapOf(
                        "package" to JsonPrimitive(it.packageName),
                        "apk" to JsonPrimitive(it.apk.absolutePath),
                        "classes" to JsonPrimitive(it.classes.absolutePath),
                      ),
                    )
                },
              )
              .toTypedArray(),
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
            if (options.proto) {
              out.write(InstrumentationProto.aborted("System has crashed."))
              return 0
            }
            return out.line("INSTRUMENTATION_ABORTED: System has crashed.")
          }
          try {
            if (options.proto) {
              out.write(InstrumentationProto.session(event))
              out.stdout.flush()
            } else {
              print(event, options.raw, out)
            }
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
    if (options.proto) {
      out.write(InstrumentationProto.aborted(error))
    } else if (options.wait) {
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

/**
 * `am instrument -m`'s output: `InstrumentationData.Session` messages
 * (`frameworks/base/cmds/am/proto/instrumentation_data.proto`), one for each status and one for the
 * end, which concatenated are one message.
 */
internal object InstrumentationProto {
  // Session
  private const val TEST_STATUS = 1
  private const val SESSION_STATUS = 2
  // SessionStatus
  private const val STATUS_CODE = 1
  private const val ERROR_TEXT = 2
  // SessionStatus and TestStatus
  private const val RESULT_CODE = 3
  private const val RESULTS = 4
  private const val SESSION_ABORTED = 1L

  fun session(event: InstrumentationEvent): ByteArray =
    if (event.finished) {
      // SESSION_FINISHED is 0, which proto2 writes when set.
      message(SESSION_STATUS) {
        writeUInt64(STATUS_CODE, 0L)
        outcome(event)
      }
    } else message(TEST_STATUS) { outcome(event) }

  fun aborted(error: String): ByteArray =
    message(SESSION_STATUS) {
      writeUInt64(STATUS_CODE, SESSION_ABORTED)
      writeString(ERROR_TEXT, error)
    }

  private fun CodedOutputStream.outcome(event: InstrumentationEvent) {
    writeSInt32(RESULT_CODE, event.code)
    val bundle = encode {
      for ((key, value) in event.results.toSortedMap()) {
        val entry = encode {
          writeString(1, key)
          if (key in event.integers) writeSInt32(3, value.toInt()) else writeString(2, value)
        }
        writeByteArray(1, entry)
      }
    }
    writeByteArray(RESULTS, bundle)
  }

  private fun message(field: Int, body: CodedOutputStream.() -> Unit): ByteArray = encode {
    writeByteArray(field, encode(body))
  }

  private fun encode(body: CodedOutputStream.() -> Unit): ByteArray {
    val bytes = ByteArrayOutputStream()
    val out = CodedOutputStream.newInstance(bytes)
    out.body()
    out.flush()
    return bytes.toByteArray()
  }
}
