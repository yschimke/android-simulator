package ee.schimke.composeai.simulator.scenario

import java.awt.image.BufferedImage
import java.io.File
import java.io.PipedReader
import java.io.PipedWriter
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Declarative scenario runner for `compose-preview android-simulator --scenario <file>
 * [--report-dir <dir>]`.
 *
 * Parses JSON or YAML scenario documents, drives the simulator's JSON-lines control channel across
 * platform inputs (`clock`, `health`, `battery`, `weather`, `accel`, `ambient`, `watchface`, `tap`,
 * `tiles`, `notification`, etc.), captures named PNG snapshots, evaluates structured state, color
 * tolerance (`#RRGGBB±tol`), and pixel-level frame assertions (`frame.changedFrom`,
 * `frame.unchangedFrom`, `frame.litPixelRatio`, `frame.regionColor`), and writes `report.json`.
 */
/** `--browser host`: the host's Chromium, driven by the CLI's browser broker. */
const val BROWSER_HOST: String = "host"

/** `--browser device`: a browser screen on the device, its page a host Chromium's. */
const val BROWSER_DEVICE: String = "device"

/** `--browser none`: no browser; a link is handed off (a `handoff` event) and forgotten. */
const val BROWSER_NONE: String = "none"

/** `--input-mode touch`: default direct touch taps. */
const val INPUT_MODE_TOUCH: String = "touch"

/** `--input-mode screen-reader`: rerun label flows via simulated TalkBack traversal and actions. */
const val INPUT_MODE_SCREEN_READER: String = "screen-reader"

/** `--input-mode keyboard`: rerun label flows via real Tab focus traversal and Enter/Space. */
const val INPUT_MODE_KEYBOARD: String = "keyboard"

/**
 * `--input-mode switch`: rerun label flows via switch-access linear scanning over actionable
 * controls.
 */
const val INPUT_MODE_SWITCH: String = "switch"

object ScenarioRunner {

  const val REPORT_SCHEMA = "compose-preview-scenario-report/v1"
  private const val DEFAULT_READY_TIMEOUT_MS = 120_000L
  private const val DEFAULT_COMMAND_TIMEOUT_MS = 45_000L

  private val prettyJson = Json {
    prettyPrint = true
    encodeDefaults = true
  }

  interface Transport : AutoCloseable {
    fun awaitReady(expectedDevices: Int = 1, timeoutMs: Long = DEFAULT_READY_TIMEOUT_MS)

    fun send(command: JsonObject, timeoutMs: Long = DEFAULT_COMMAND_TIMEOUT_MS): JsonObject

    fun events(): List<JsonObject>
  }

  data class ScenarioSpec(
    val name: String,
    /** The steps, each `include` expanded. */
    val steps: List<JsonObject>,
    /** `state`: the `--state` fixtures the scenario starts from, resolved against its file. */
    val state: List<File> = emptyList(),
    /**
     * `launch`: flags as a fixture's `launch` sets them; `browser: <mode>` and `snapshot: <name>`
     * (`from-snapshot`) are short for one.
     */
    val launch: JsonObject? = null,
    /** `matrix`: each axis (`device`, `locale`, `fontScale`, `theme`) and its values. */
    val matrix: JsonObject? = null,
    /** `store`: Play Store screenshot output layout, device framing, captions, and demo state. */
    val store: StoreConfig? = null,
    /**
     * `goldens`: the directory of `frame.matchesGolden` PNGs, relative to the file; by default
     * `goldens/<name>` beside it. Null for a document whose runner reads no files.
     */
    val goldenDir: File? = null,
  )

  data class SnapshotRecord(
    val name: String,
    val file: File,
    val sha256: String,
    val width: Int,
    val height: Int,
    val litPixelRatio: Double,
    val image: BufferedImage,
  )

  data class AssertionOutcome(
    val key: String,
    val passed: Boolean,
    val expected: JsonElement,
    val actual: String,
    val detail: String? = null,
  )

  data class StepOutcome(
    val index: Int,
    val action: String,
    val passed: Boolean,
    val durationMs: Long,
    val error: String? = null,
    val snapshot: String? = null,
    val assertions: List<AssertionOutcome> = emptyList(),
    /** The file, in the report's directory, of the simulator's threads as this step failed. */
    val threads: String? = null,
  )

  data class ScenarioReport(
    val name: String,
    val passed: Boolean,
    val durationMs: Long,
    val steps: List<StepOutcome>,
    val snapshots: Map<String, SnapshotRecord>,
    val reportFile: File,
    /** Assistive-tech transcript, unlabelled/unreachable controls, and focus traps, when used. */
    val accessibility: JsonObject? = null,
  ) {
    fun toJson(): JsonObject = buildJsonObject {
      put("schema", REPORT_SCHEMA)
      put("name", name)
      put("ok", passed)
      put("durationMs", durationMs)
      accessibility?.let { put("accessibility", it) }
      put(
        "snapshots",
        buildJsonArray {
          for (snap in snapshots.values) {
            add(
              buildJsonObject {
                put("name", snap.name)
                put("path", snap.file.absolutePath)
                put("sha256", snap.sha256)
                put("width", snap.width)
                put("height", snap.height)
                put("litPixelRatio", snap.litPixelRatio)
              },
            )
          }
        },
      )
      put(
        "steps",
        buildJsonArray {
          for (step in steps) {
            add(
              buildJsonObject {
                put("index", step.index)
                put("action", step.action)
                put("ok", step.passed)
                put("durationMs", step.durationMs)
                step.snapshot?.let { put("snapshot", it) }
                step.error?.let { put("error", it) }
                step.threads?.let { put("threads", it) }
                if (step.assertions.isNotEmpty()) {
                  put(
                    "assertions",
                    buildJsonArray {
                      for (a in step.assertions) {
                        add(
                          buildJsonObject {
                            put("key", a.key)
                            put("ok", a.passed)
                            put("expected", a.expected)
                            put("actual", a.actual)
                            a.detail?.let { put("detail", it) }
                          },
                        )
                      }
                    },
                  )
                }
              },
            )
          }
        },
      )
    }
  }

  /**
   * Runs [scenarioFile] against a live [PairedLaunch] factory, returning `0` when every step and
   * assertion succeeds or `2` when any step or assertion fails.
   */
  fun runWithPairedSession(
    scenarioFile: File,
    reportDir: File,
    expectedDevices: Int = 1,
    verbose: Boolean = false,
    browserMode: String = BROWSER_NONE,
    inputMode: String = INPUT_MODE_TOUCH,
    /** Steps run before the scenario's own: a matrix cell's locale and theme ([ScenarioMatrix]). */
    prologue: List<JsonObject> = emptyList(),
    /** The topology's device aliases (a package for its app), once the launch has made them. */
    deviceAliases: () -> Map<String, String> = { emptyMap() },
    /** Locale tag for `storeShot` output paths and captions (e.g. `en-US`, `de-DE`). */
    storeLocale: String = "en-US",
    /** Device class for `storeShot` output paths and framing (e.g. `phone`, `tablet`, `wear`). */
    storeDevice: String? = null,
    /** Base directory for `storeShot` output (e.g. the matrix's parent report directory). */
    storeOutBase: File? = null,
    /** Optional CLI override for `store.layout` (`fastlane` or `gpp`). */
    storeLayoutOverride: StoreLayout? = null,
    /** Optional CLI override for `store.out` (the exact store root directory). */
    storeOutOverride: File? = null,
    /** Optional CLI override for `store.clean` (prune stale files in updated dirs on pass). */
    storeCleanOverride: Boolean? = null,
    /** `--update-goldens`: write each `frame.matchesGolden` golden from this run. */
    updateGoldens: Boolean = false,
    /** A matrix cell's name: its goldens are kept in a subdirectory of that name. */
    goldenCell: String? = null,
    launchRunner: (input: java.io.Reader, output: (String) -> Unit) -> Int,
  ): Int {
    val parsed = parseScenarioFile(scenarioFile)
    val spec = parsed.copy(steps = prologue + parsed.steps)
    reportDir.mkdirs()
    val writer = PipedWriter()
    val reader = PipedReader(writer, 65_536)
    val outboundLines = LinkedBlockingQueue<String>()
    val sessionExit = CompletableFuture.supplyAsync {
      launchRunner(reader) { line ->
        if (verbose) System.err.println("compose-preview scenario <- $line")
        outboundLines.put(line)
      }
    }

    val transport = PipedSessionTransport(writer, outboundLines, sessionExit, verbose)
    val report =
      try {
        execute(
          spec = spec,
          reportDir = reportDir,
          transport = transport,
          expectedDevices = expectedDevices,
          browserMode = browserMode,
          inputMode = inputMode,
          deviceAliases = deviceAliases,
          storeLocale = storeLocale,
          storeDevice = storeDevice,
          storeOutBase = storeOutBase,
          storeLayoutOverride = storeLayoutOverride,
          storeOutOverride = storeOutOverride,
          storeCleanOverride = storeCleanOverride,
          updateGoldens = updateGoldens,
          goldenCell = goldenCell,
          threadDump = { SimulatorThreads.dump(it) },
        )
      } finally {
        runCatching { transport.close() }
        runCatching { sessionExit.get(15, TimeUnit.SECONDS) }
      }

    printSummary(report)
    return if (report.passed) 0 else 2
  }

  fun execute(
    spec: ScenarioSpec,
    reportDir: File,
    transport: Transport,
    expectedDevices: Int = 1,
    browserMode: String = BROWSER_NONE,
    inputMode: String = INPUT_MODE_TOUCH,
    deviceAliases: () -> Map<String, String> = { emptyMap() },
    /**
     * How long the run has left, in ms: checked before each step, and a step's `sleep` is cut to
     * it. Past it, the remaining steps are not run and the last outcome says so. Unbounded by
     * default, as the CLI's own runs are.
     */
    remainingMillis: () -> Long = { Long.MAX_VALUE },
    /** Locale tag for `storeShot` output paths and captions. */
    storeLocale: String = "en-US",
    /** Device class for `storeShot` output paths and framing. */
    storeDevice: String? = null,
    /** Base directory for `storeShot` output (defaults to [reportDir]). */
    storeOutBase: File? = null,
    /** Optional CLI override for `store.layout`. */
    storeLayoutOverride: StoreLayout? = null,
    /** Optional CLI override for `store.out`. */
    storeOutOverride: File? = null,
    /** Optional CLI override for `store.clean`. */
    storeCleanOverride: Boolean? = null,
    /** `--update-goldens`: write each `frame.matchesGolden` golden from this run. */
    updateGoldens: Boolean = false,
    /** A matrix cell's name: its goldens are kept in a subdirectory of that name. */
    goldenCell: String? = null,
    /**
     * Writes the simulator's threads to the file it is given, returning whether it could: run once,
     * at the run's first failed step, so a hang says where it is stuck ([SimulatorThreads]).
     */
    threadDump: ((File) -> Boolean)? = null,
  ): ScenarioReport {
    reportDir.mkdirs()
    var dumped = false
    /** The simulator's threads at the first failure, as `threads-<name>.txt`; null after it. */
    fun threadsAt(name: String): String? {
      if (dumped || threadDump == null) return null
      dumped = true
      val file = File(reportDir, "threads-$name.txt")
      val written = runCatching { threadDump(file) }.getOrDefault(false)
      if (!written) return null
      System.err.println(
        "scenario: the simulator's threads at the first failure ($name): ${file.path}",
      )
      return file.name
    }
    val goldens =
      GoldenScreenshots.Context(
        dir = spec.goldenDir?.let { dir -> goldenCell?.let { File(dir, it) } ?: dir },
        update = updateGoldens,
        reportDir = reportDir,
      )
    val phone =
      ScenarioPhoneSteps(transport, browserMode, aliases = deviceAliases, inputMode = inputMode)
    val startNs = System.nanoTime()
    val snapshots = LinkedHashMap<String, SnapshotRecord>()
    val stepOutcomes = mutableListOf<StepOutcome>()
    val storeFilesByDir = LinkedHashMap<File, MutableSet<File>>()
    var lastCommandResult: JsonObject? = null
    var latestFrame: SnapshotRecord? = null
    var demoStateApplied = false
    var usedAssistiveTech = inputMode != INPUT_MODE_TOUCH

    try {
      transport.awaitReady(expectedDevices)
      if (inputMode == INPUT_MODE_SCREEN_READER || inputMode == INPUT_MODE_SWITCH) {
        phone.send(
          "screenReader",
          mapOf("op" to JsonPrimitive("enable")),
          ScenarioPhoneSteps.Target(null, null),
        )
      }
    } catch (e: Exception) {
      stepOutcomes +=
        StepOutcome(
          index = 0,
          action = "boot",
          passed = false,
          durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs),
          error = e.message ?: "$e",
          threads = threadsAt("boot"),
        )
      val reportFile = File(reportDir, "report.json")
      val failedReport =
        ScenarioReport(
          name = spec.name,
          passed = false,
          durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs),
          steps = stepOutcomes,
          snapshots = snapshots,
          reportFile = reportFile,
        )
      reportFile.writeText(prettyJson.encodeToString(failedReport.toJson()))
      return failedReport
    }

    for ((idx, step) in spec.steps.withIndex()) {
      if (remainingMillis() <= 0) {
        stepOutcomes +=
          StepOutcome(
            index = idx + 1,
            action = describeStepAction(step),
            passed = false,
            durationMs = 0,
            error = "the run is out of time; ${spec.steps.size - idx} step(s) not run",
          )
        break
      }
      val stepStart = System.nanoTime()
      val device = (step["device"] as? JsonPrimitive)?.contentOrNull
      val target = ScenarioPhoneSteps.Target(device, (step["display"] as? JsonPrimitive)?.intOrNull)
      val eventsBefore = transport.events().size
      val actionLabel = describeStepAction(step)
      var stepError: String? = null
      var snapshotNameRecorded: String? = null
      val assertions = mutableListOf<AssertionOutcome>()
      if (
        "a11yNext" in step ||
          "a11yPrevious" in step ||
          "a11yPrev" in step ||
          "a11yTo" in step ||
          "a11yActivate" in step ||
          "a11yScroll" in step ||
          "screenReader" in step ||
          "focus" in step
      ) {
        usedAssistiveTech = true
      }

      val expectAll = step["expect"] as? JsonObject
      val expectsCrash =
        expectAll != null &&
          "crash" in expectAll &&
          (expectAll["crash"] as? JsonPrimitive)?.booleanOrNull != false
      var commandCrashError: String? = null

      try {
        try {
          // 1. Dispatch any command part of the step (a step can also carry snapshot + expect).
          val commands = buildCommandsForStep(step, device)
          for (cmd in commands) {
            // A tap on a selector waits, as a label's does, for its node to be uncovered.
            if ((cmd["cmd"] as? JsonPrimitive)?.contentOrNull == "tap" && "x" !in cmd) {
              val selector = cmd.filterKeys { it in TAP_SELECTOR_KEYS }
              if (selector.isNotEmpty()) {
                val index = (cmd["index"] as? JsonPrimitive)?.intOrNull ?: 0
                phone.awaitUncovered(selector, index, target)
              }
            }
            val reply = transport.send(cmd)
            if ((reply["ok"] as? JsonPrimitive)?.booleanOrNull == false) {
              val err = (reply["error"] as? JsonPrimitive)?.contentOrNull ?: reply.toString()
              throw IllegalStateException(
                "command '${cmd["cmd"]?.jsonPrimitive?.contentOrNull}' failed: $err",
              )
            }
            lastCommandResult = (reply["result"] as? JsonObject) ?: reply
          }

          // 1b. A phone app's actions: scrollTo, a tap on a label, assistive-tech steps, the
          // browser, then waiting for a label, screen fingerprint or event.
          step["scrollTo"]?.let { lastCommandResult = phone.scrollTo(it, target) }
          step["tap"]?.takeIf(::isLabelTap)?.let { tap ->
            phone.tap(tap, target)?.let { lastCommandResult = it }
          }
          step["a11yNext"]?.let { lastCommandResult = phone.a11yNext(it, target, reverse = false) }
          (step["a11yPrevious"] ?: step["a11yPrev"])?.let {
            lastCommandResult = phone.a11yNext(it, target, reverse = true)
          }
          step["a11yTo"]?.let { lastCommandResult = phone.a11yTo(it, target) }
          step["a11yActivate"]?.let { lastCommandResult = phone.a11yActivate(it, target) }
          step["a11yScroll"]?.let { lastCommandResult = phone.a11yScroll(it, target) }
          (step["browser"] as? JsonObject)?.let { browser ->
            phone.browser(browser, target, eventsBefore)?.let { lastCommandResult = it }
          }
          step["waitFor"]?.let { lastCommandResult = phone.waitFor(it, target, eventsBefore) }
          step["noTrackingBeforeConsent"]?.let {
            lastCommandResult = phone.noTrackingBeforeConsent(it, target)
          }
        } catch (e: Exception) {
          if (expectsCrash) {
            commandCrashError = e.message ?: "$e"
          } else {
            throw e
          }
        }

        // Optional wall-clock sleep (`sleep: 1500` or `wait: { ms: 250, wallMs: 1500 }`) so real
        // background threads such as Dispatchers.IO complete before pumping the main looper.
        val sleepEl = step["sleep"]
        val waitEl = step["wait"]
        val wallMs =
          when (sleepEl) {
            is JsonPrimitive -> sleepEl.longOrNull ?: 0L
            is JsonObject -> (sleepEl["ms"] as? JsonPrimitive)?.longOrNull ?: 0L
            else -> 0L
          } +
            ((waitEl as? JsonObject)?.let { (it["wallMs"] as? JsonPrimitive)?.longOrNull ?: 0L }
              ?: 0L)
        if (wallMs > 0L) {
          val left = remainingMillis().coerceAtLeast(0)
          Thread.sleep(minOf(wallMs, left))
          // A sleep the deadline cut short is a step not done, the last one included.
          if (wallMs > left) error("the run ran out of time ${left}ms into a ${wallMs}ms sleep")
        }

        // Optional host wait (`wait: 250` or `wait: { ms: 250 }`).
        if (waitEl != null) {
          val ms =
            when (waitEl) {
              is JsonPrimitive -> waitEl.longOrNull ?: 0L
              is JsonObject -> (waitEl["ms"] as? JsonPrimitive)?.longOrNull ?: 0L
              else -> 0L
            }
          if (ms > 0L) {
            val waitCmd = buildJsonObject {
              put("cmd", "wait")
              put("ms", ms)
              device?.let { put("device", it) }
            }
            val reply = transport.send(waitCmd)
            if ((reply["ok"] as? JsonPrimitive)?.booleanOrNull == false) {
              val err = (reply["error"] as? JsonPrimitive)?.contentOrNull ?: "wait failed"
              if (expectsCrash) {
                commandCrashError = commandCrashError ?: err
              } else {
                throw IllegalStateException("wait failed: $err")
              }
            } else {
              lastCommandResult = (reply["result"] as? JsonObject) ?: reply
            }
          }
        }

        // 2. Capture named snapshot if requested.
        // `snapshot: <name>`, or `snapshot: {name, vision, radius}` for the screen as a vision
        // deficiency sees it (the `screenshot` command's `vision` and `radius`).
        val snapSpec = step["snapshot"] as? JsonObject
        val snapName =
          ((snapSpec?.get("name") ?: step["snapshot"]) as? JsonPrimitive)?.contentOrNull
        if (!snapName.isNullOrBlank()) {
          val filter =
            JsonObject(snapSpec.orEmpty().filterKeys { it == "vision" || it == "radius" })
          val snap = captureSnapshot(snapName, reportDir, device, transport, filter)
          snapshots[snapName] = snap
          latestFrame = snap
          snapshotNameRecorded = snapName
        }

        // 2b. Capture framed/localized store screenshot if requested (`storeShot: <name>` or
        // object).
        val storeShotEl = step["storeShot"]
        if (storeShotEl != null) {
          val baseConfig = spec.store ?: StoreConfig()
          val storeConfig =
            baseConfig.copy(
              layout = storeLayoutOverride ?: baseConfig.layout,
              outDir = storeOutOverride ?: baseConfig.outDir,
              clean = storeCleanOverride ?: baseConfig.clean,
            )
          if (storeConfig.demoState && !demoStateApplied) {
            StoreScreenshots.applyDemoState(transport, device)
            demoStateApplied = true
          }
          val (shotName, inlineCaption, frameOverride, deviceOverride) =
            when (storeShotEl) {
              is JsonPrimitive -> Quad(storeShotEl.content, null, null, null)
              is JsonObject ->
                Quad(
                  (storeShotEl["name"] as? JsonPrimitive)?.contentOrNull
                    ?: throw IllegalArgumentException("storeShot object requires 'name'"),
                  (storeShotEl["caption"] as? JsonPrimitive)?.contentOrNull,
                  (storeShotEl["frame"] as? JsonPrimitive)?.booleanOrNull,
                  (storeShotEl["device"] as? JsonPrimitive)?.contentOrNull,
                )
              else -> throw IllegalArgumentException("storeShot takes a name string or an object")
            }
          val rawSnap =
            if (snapName != null && latestFrame != null) latestFrame!!
            else captureSnapshot("_store_$shotName", reportDir, device, transport)
          latestFrame = rawSnap
          val deviceClass =
            StoreDeviceClass.fromDevice(
              deviceOverride ?: storeDevice,
              rawSnap.width,
              rawSnap.height,
            )
          val caption =
            StoreScreenshots.resolveCaption(
              storeConfig.captions,
              storeLocale,
              shotName,
              inlineCaption,
            )
          val composed =
            StoreScreenshots.compose(
              screenshot = rawSnap.image,
              deviceClass = deviceClass,
              frame = storeConfig.effectiveFrame(deviceClass, frameOverride),
              caption = caption,
              background = storeConfig.background,
              captionColor = storeConfig.captionColor,
            )
          val outRoot = storeConfig.resolveOutRoot(storeOutBase ?: reportDir)
          val outFile =
            StoreScreenshots.outputFile(
              outRoot,
              storeConfig.layout,
              storeLocale,
              deviceClass,
              shotName,
            )
          StoreScreenshots.writePng(composed, outFile)
          outFile.absoluteFile.parentFile?.let { parent ->
            storeFilesByDir.getOrPut(parent) { LinkedHashSet() } += outFile.absoluteFile
          }
          val record =
            SnapshotRecord(
              name = "store:$shotName",
              file = outFile,
              sha256 = sha256(outFile),
              width = composed.width,
              height = composed.height,
              litPixelRatio = computeLitPixelRatio(composed),
              image = composed,
            )
          snapshots[record.name] = record
          snapshotNameRecorded = snapshotNameRecorded ?: record.name
        }

        // 3. Evaluate `expect` block if present.
        if (expectAll != null && "announced" in expectAll) usedAssistiveTech = true
        // A phone app's expectations ask the screen, `info` and the events, never `watchface`.
        val phoneKeys = expectAll?.keys?.filter(::isPhoneExpectation).orEmpty()
        if (expectAll != null && phoneKeys.isNotEmpty()) {
          assertions +=
            phoneExpectations(
              JsonObject(expectAll.filterKeys { it in phoneKeys }),
              phone,
              target,
              transport.events(),
              commandCrashError,
            )
        }
        val expectObj =
          expectAll?.filterKeys { it !in phoneKeys }?.takeIf { it.isNotEmpty() }?.let(::JsonObject)
        if (expectObj != null) {
          val needsFrame = expectObj.keys.any { it == "frame" || it.startsWith("frame.") }
          val frameForExpect =
            if (needsFrame) {
              if (snapName != null && latestFrame != null) latestFrame
              else
                captureSnapshot("_step_${idx + 1}", reportDir, device, transport).also {
                  latestFrame = it
                }
            } else {
              latestFrame
            }
          val needsStatus =
            expectObj.keys.any {
              it != "frame" &&
                !it.startsWith("frame.") &&
                it != "last" &&
                !it.startsWith("last.") &&
                it != "event" &&
                it != "events" &&
                !it.startsWith("events.")
            }
          val statusObj =
            if (needsStatus) {
              val statusReply =
                transport.send(
                  buildJsonObject {
                    put("cmd", "watchface")
                    put("op", "status")
                    device?.let { put("device", it) }
                  },
                )
              (statusReply["result"] as? JsonObject)
                ?: statusReply.takeIf { (it["ok"] as? JsonPrimitive)?.booleanOrNull != false }
                ?: buildJsonObject {}
            } else {
              buildJsonObject {}
            }
          assertions +=
            evaluateExpectations(
              expectObj = expectObj,
              status = statusObj,
              last = lastCommandResult ?: buildJsonObject {},
              events = transport.events(),
              currentFrame = frameForExpect,
              snapshots = snapshots,
              goldens = goldens,
              stepSnapshot = snapName,
            )
        }
      } catch (e: Exception) {
        stepError = e.message ?: "$e"
      }

      val passed = stepError == null && assertions.all { it.passed }
      val threads = if (passed) null else threadsAt("step${idx + 1}")
      stepOutcomes +=
        StepOutcome(
          index = idx + 1,
          action = actionLabel,
          passed = passed,
          durationMs =
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs).let {
              TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stepStart)
            },
          error = stepError,
          snapshot = snapshotNameRecorded,
          assertions = assertions,
          threads = threads,
        )
    }

    val a11yReport =
      if (usedAssistiveTech) phone.accessibilityReport(ScenarioPhoneSteps.Target(null, null))
      else null
    val totalMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
    val allPassed = stepOutcomes.all { it.passed }
    val effectiveClean = storeCleanOverride ?: spec.store?.clean ?: false
    if (allPassed && effectiveClean && storeFilesByDir.isNotEmpty()) {
      for ((dir, kept) in storeFilesByDir) {
        StoreScreenshots.cleanStale(dir, kept)
      }
    }
    val reportFile = File(reportDir, "report.json")
    val report =
      ScenarioReport(
        name = spec.name,
        passed = allPassed,
        durationMs = totalMs,
        steps = stepOutcomes,
        snapshots = snapshots,
        reportFile = reportFile,
        accessibility = a11yReport,
      )
    reportFile.writeText(prettyJson.encodeToString(report.toJson()))
    return report
  }

  private fun captureSnapshot(
    name: String,
    reportDir: File,
    device: String?,
    transport: Transport,
    filter: JsonObject = JsonObject(emptyMap()),
  ): SnapshotRecord {
    val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
    val outFile = File(reportDir, "$safeName.png").absoluteFile
    outFile.parentFile?.mkdirs()
    val shotReply =
      transport.send(
        buildJsonObject {
          put("cmd", "screenshot")
          put("path", outFile.absolutePath)
          device?.let { put("device", it) }
          filter.forEach { (k, v) -> put(k, v) }
        },
      )
    if ((shotReply["ok"] as? JsonPrimitive)?.booleanOrNull == false) {
      throw IllegalStateException(
        "screenshot '$name' failed: ${(shotReply["error"] as? JsonPrimitive)?.contentOrNull ?: shotReply}",
      )
    }
    if (!outFile.isFile) {
      throw IllegalStateException("screenshot '$name' did not write $outFile")
    }
    val img =
      ImageIO.read(outFile)
        ?: throw IllegalStateException("screenshot '$name' at $outFile is not a readable PNG")
    return SnapshotRecord(
      name = name,
      file = outFile,
      sha256 = sha256(outFile),
      width = img.width,
      height = img.height,
      litPixelRatio = computeLitPixelRatio(img),
      image = img,
    )
  }

  /** Every control command [spec]'s steps send, to tell beforehand whether a backend has them. */
  fun commandsOf(spec: ScenarioSpec): List<JsonObject> =
    spec.steps.flatMap { buildCommandsForStep(it, device = null) }

  /** Whether a step of [spec] compares the screen with a golden. */
  fun comparesGoldens(spec: ScenarioSpec): Boolean =
    spec.steps.any { "matchesGolden\"" in it.toString() }

  internal fun buildCommandsForStep(step: JsonObject, device: String?): List<JsonObject> {
    val commands = mutableListOf<JsonObject>()
    fun withDevice(base: Map<String, JsonElement>): JsonObject {
      val merged = LinkedHashMap(base)
      if (
        (merged["cmd"] as? JsonPrimitive)?.contentOrNull == "watchface" &&
          (merged["op"] as? JsonPrimitive)?.contentOrNull == "config" &&
          "id" in merged &&
          "configId" !in merged
      ) {
        merged["configId"] = merged.remove("id")!!
      }
      if (device != null && "device" !in merged) {
        merged["device"] = JsonPrimitive(device)
      }
      return JsonObject(merged)
    }

    if ("cmd" in step) {
      val filtered = step.filterKeys { it !in STEP_KEYS }
      commands += withDevice(filtered)
      return commands
    }

    val directCommands =
      listOf(
        "clock" to "clock",
        "health" to "health",
        "battery" to "battery",
        "weather" to "weather",
        "accel" to "accel",
        "watchface" to "watchface",
        "display" to "display",
        "screen" to "screen",
        "tiles" to "tiles",
        "notification" to "notification",
        "notifications" to "notification",
        "broadcast" to "broadcast",
        "permissions" to "permissions",
        "bluetooth" to "bluetooth",
        "usb" to "usb",
        "peer" to "peer",
        "location" to "location",
        "network" to "network",
        "idle" to "idle",
        "standby" to "standby",
        "auth" to "auth",
        "playServices" to "playServices",
        "firebase" to "firebase",
        "swipe" to "swipe",
        "scroll" to "scroll",
        "longPress" to "longPress",
        "http" to "http",
        "screenReader" to "screenReader",
        "focus" to "focus",
        // `text` and `key` have their own handling below: listed here as well, each step was sent
        // twice (typed text doubled, a key pressed twice).
      )
    for ((stepKey, cmdName) in directCommands) {
      val payload = step[stepKey] ?: continue
      if (payload is JsonObject) {
        val map = LinkedHashMap<String, JsonElement>()
        map["cmd"] = JsonPrimitive(cmdName)
        map.putAll(payload)
        commands += withDevice(map)
      } else if (payload is JsonPrimitive) {
        when (stepKey) {
          "screenReader" -> {
            val enabled = payload.booleanOrNull ?: (payload.contentOrNull == "true")
            commands +=
              withDevice(
                mapOf("cmd" to JsonPrimitive("screenReader"), "enabled" to JsonPrimitive(enabled)),
              )
          }
        }
      }
    }

    val textEl = step["text"]
    if (textEl != null) {
      when (textEl) {
        is JsonPrimitive ->
          commands += withDevice(mapOf("cmd" to JsonPrimitive("text"), "text" to textEl))
        is JsonObject -> {
          val map = LinkedHashMap<String, JsonElement>()
          map["cmd"] = JsonPrimitive("text")
          map.putAll(textEl)
          commands += withDevice(map)
        }
        else -> {}
      }
    }

    val backEl = step["back"]
    if ((backEl as? JsonPrimitive)?.booleanOrNull == true) {
      commands += withDevice(mapOf("cmd" to JsonPrimitive("back")))
    }

    val keyEl = step["key"]
    if (keyEl != null) {
      when (keyEl) {
        is JsonPrimitive ->
          commands += withDevice(mapOf("cmd" to JsonPrimitive("key"), "key" to keyEl))
        is JsonObject -> {
          val map = LinkedHashMap<String, JsonElement>()
          map["cmd"] = JsonPrimitive("key")
          map.putAll(keyEl)
          commands += withDevice(map)
        }
        else -> {}
      }
    }

    val ambientEl = step["ambient"]
    if (ambientEl != null) {
      // The simulator's `ambient` command takes `value`, plus `burnIn` / `lowBit` for the next
      // `onEnterAmbient`; without `value` it toggles, so the shorthand always sends one.
      when (ambientEl) {
        is JsonPrimitive -> {
          val enabled = ambientEl.booleanOrNull ?: (ambientEl.contentOrNull == "true")
          commands +=
            withDevice(mapOf("cmd" to JsonPrimitive("ambient"), "value" to JsonPrimitive(enabled)))
        }
        is JsonObject -> {
          val enabled =
            (ambientEl["enabled"] as? JsonPrimitive)?.booleanOrNull
              ?: (ambientEl["value"] as? JsonPrimitive)?.booleanOrNull
              ?: true
          val amb = LinkedHashMap<String, JsonElement>()
          amb["cmd"] = JsonPrimitive("ambient")
          amb["value"] = JsonPrimitive(enabled)
          ambientEl["burnIn"]?.let { amb["burnIn"] = it }
          ambientEl["lowBit"]?.let { amb["lowBit"] = it }
          commands += withDevice(amb)
        }
        else -> {}
      }
    }

    val tapEl = step["tap"]
    if (tapEl is JsonObject && !isLabelTap(tapEl)) {
      if ("slot" in tapEl) {
        val wfTap = LinkedHashMap<String, JsonElement>()
        wfTap["cmd"] = JsonPrimitive("watchface")
        wfTap["op"] = JsonPrimitive("tap")
        wfTap.putAll(tapEl)
        commands += withDevice(wfTap)
      } else {
        val rawTap = LinkedHashMap<String, JsonElement>()
        rawTap["cmd"] = JsonPrimitive("tap")
        rawTap.putAll(tapEl)
        commands += withDevice(rawTap)
      }
    }

    return commands
  }

  private fun evaluateExpectations(
    expectObj: JsonObject,
    status: JsonObject,
    last: JsonObject,
    events: List<JsonObject>,
    currentFrame: SnapshotRecord?,
    snapshots: Map<String, SnapshotRecord>,
    goldens: GoldenScreenshots.Context? = null,
    stepSnapshot: String? = null,
  ): List<AssertionOutcome> {
    val outcomes = mutableListOf<AssertionOutcome>()
    val root = buildJsonObject {
      put("status", status)
      put("last", last)
      put("events", JsonArray(events))
    }

    // Flatten nested `frame: { ... }` if written as an object instead of `frame.changedFrom`.
    val flattened = LinkedHashMap<String, JsonElement>()
    for ((k, v) in expectObj) {
      if (k == "frame" && v is JsonObject) {
        for ((fk, fv) in v) {
          flattened["frame.$fk"] = fv
        }
      } else {
        flattened[k] = v
      }
    }

    val statusError =
      (status["error"] as? JsonPrimitive)
        ?.takeIf { it.isString }
        ?.content
        ?.takeIf { it.isNotBlank() }
    if (statusError != null && "error" !in flattened && "status.error" !in flattened) {
      outcomes +=
        AssertionOutcome(
          key = "status.error",
          passed = false,
          expected = JsonNull,
          actual = statusError,
          detail = "watch face reported render error: $statusError",
        )
    }

    for ((key, expected) in flattened) {
      when (key) {
        "frame.matchesGolden" -> {
          outcomes += matchGolden(key, expected, currentFrame, goldens, stepSnapshot)
        }
        "frame.changedFrom" -> {
          val refName = (expected as? JsonPrimitive)?.contentOrNull.orEmpty()
          val ref = snapshots[refName]
          if (currentFrame == null || ref == null) {
            outcomes +=
              AssertionOutcome(
                key = key,
                passed = false,
                expected = expected,
                actual = if (ref == null) "missing snapshot '$refName'" else "no current frame",
              )
          } else {
            val diffPixels = countDifferentPixels(currentFrame.image, ref.image)
            outcomes +=
              AssertionOutcome(
                key = key,
                passed = diffPixels > 0,
                expected = expected,
                actual = "diffPixels=$diffPixels",
                detail =
                  if (diffPixels > 0) "$diffPixels pixels changed vs '$refName'"
                  else "frame is identical to '$refName'",
              )
          }
        }
        "frame.unchangedFrom" -> {
          val refName = (expected as? JsonPrimitive)?.contentOrNull.orEmpty()
          val ref = snapshots[refName]
          if (currentFrame == null || ref == null) {
            outcomes +=
              AssertionOutcome(
                key = key,
                passed = false,
                expected = expected,
                actual = if (ref == null) "missing snapshot '$refName'" else "no current frame",
              )
          } else {
            val diffPixels = countDifferentPixels(currentFrame.image, ref.image)
            outcomes +=
              AssertionOutcome(
                key = key,
                passed = diffPixels == 0,
                expected = expected,
                actual = "diffPixels=$diffPixels",
              )
          }
        }
        "frame.litPixelRatio" -> {
          if (currentFrame == null) {
            outcomes += AssertionOutcome(key, false, expected, "no current frame")
          } else {
            val ratio = currentFrame.litPixelRatio
            val ok = matchesValue(JsonPrimitive(ratio), expected)
            outcomes +=
              AssertionOutcome(
                key = key,
                passed = ok,
                expected = expected,
                actual = "%.4f".format(java.util.Locale.ROOT, ratio),
              )
          }
        }
        "frame.regionColor" -> {
          if (currentFrame == null || expected !is JsonObject) {
            outcomes += AssertionOutcome(key, false, expected, "missing frame or region spec")
          } else {
            val x = (expected["x"] as? JsonPrimitive)?.intOrNull ?: (currentFrame.width / 2)
            val y = (expected["y"] as? JsonPrimitive)?.intOrNull ?: (currentFrame.height / 2)
            val radius = (expected["radius"] as? JsonPrimitive)?.intOrNull ?: 4
            val colorSpec = (expected["color"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val avgHex = sampleRegionHex(currentFrame.image, x, y, radius)
            val ok = matchColorSpec(avgHex, colorSpec)
            outcomes +=
              AssertionOutcome(
                key = key,
                passed = ok,
                expected = expected,
                actual = avgHex,
                detail = "region ($x,$y r=$radius) avg=$avgHex",
              )
          }
        }
        "events.contains" -> {
          val matched =
            if (expected is JsonObject) {
              events.any { ev -> jsonSubsetMatches(ev, expected) }
            } else {
              val eventName = (expected as? JsonPrimitive)?.contentOrNull
              eventName != null &&
                events.any { (it["event"] as? JsonPrimitive)?.contentOrNull == eventName }
            }
          outcomes +=
            AssertionOutcome(
              key = key,
              passed = matched,
              expected = expected,
              actual = "events=${events.size}",
            )
        }
        else -> {
          val resolved =
            resolvePath(root, key)
              ?: (if (!key.startsWith("status.") && !key.startsWith("last."))
                resolvePath(status, key)
              else null)
          val ok = matchesValue(resolved, expected)
          outcomes +=
            AssertionOutcome(
              key = key,
              passed = ok,
              expected = expected,
              actual = resolved?.toString() ?: "null",
            )
        }
      }
    }
    return outcomes
  }

  private fun resolvePath(root: JsonElement, dottedPath: String): JsonElement? {
    var cur: JsonElement? = root
    for (segment in dottedPath.split('.')) {
      if (cur == null || cur is JsonNull) return null
      cur =
        when (cur) {
          is JsonObject -> cur[segment]
          is JsonArray -> {
            if (segment.startsWith("[") && segment.endsWith("]")) {
              val idx = segment.substring(1, segment.length - 1).toIntOrNull()
              if (idx != null && idx in cur.indices) cur[idx] else null
            } else {
              val byIdentifier = cur.firstOrNull { item ->
                item is JsonObject &&
                  ((item["id"] as? JsonPrimitive)?.contentOrNull == segment ||
                    (item["slotId"] as? JsonPrimitive)?.contentOrNull == segment ||
                    (item["slot"] as? JsonPrimitive)?.contentOrNull == segment)
              }
              if (byIdentifier != null) {
                byIdentifier
              } else {
                val idx = segment.toIntOrNull()
                if (idx != null && idx in cur.indices) cur[idx] else null
              }
            }
          }
          else -> null
        }
    }
    return cur
  }

  private fun matchesValue(actual: JsonElement?, expected: JsonElement): Boolean {
    if (expected is JsonNull) return actual == null || actual is JsonNull
    if (expected is JsonObject) {
      if ("exists" in expected) {
        val wantExists = (expected["exists"] as? JsonPrimitive)?.booleanOrNull ?: true
        val exists = actual != null && actual !is JsonNull
        if (exists != wantExists) return false
      }
      if ("contains" in expected) {
        val needle = (expected["contains"] as? JsonPrimitive)?.contentOrNull ?: return false
        val hay = (actual as? JsonPrimitive)?.contentOrNull ?: actual?.toString() ?: return false
        if (!hay.contains(needle)) return false
      }
      if ("notEquals" in expected) {
        if (matchesValue(actual, expected.getValue("notEquals"))) return false
      }
      if ("nearColor" in expected) {
        val target = (expected["nearColor"] as? JsonPrimitive)?.contentOrNull ?: return false
        val tol = (expected["tolerance"] as? JsonPrimitive)?.intOrNull ?: 24
        val actualStr = (actual as? JsonPrimitive)?.contentOrNull ?: return false
        if (!matchColorSpec(actualStr, "$target±$tol")) return false
      }
      val specialKeys = setOf("exists", "contains", "notEquals", "nearColor", "tolerance")
      val subsetKeys = expected.filterKeys { it !in specialKeys }
      if (subsetKeys.isNotEmpty()) {
        if (actual !is JsonObject) return false
        return jsonSubsetMatches(actual, JsonObject(subsetKeys))
      }
      return true
    }
    if (actual == null || actual is JsonNull) return false

    if (expected is JsonPrimitive && actual is JsonPrimitive) {
      val expStr = expected.contentOrNull ?: return actual == expected
      val actStr = actual.contentOrNull ?: return false

      // Hex color with optional tolerance: `#4F378B` or `#4F378B±24` or `#4F378B+-24`.
      if (expStr.startsWith("#") && actStr.startsWith("#")) {
        return matchColorSpec(actStr, expStr)
      }

      // Numeric comparison expression: `< 0.15`, `<= 10`, `> 0`, `>= 72`.
      val cmpMatch = NUMERIC_COMPARISON_REGEX.matchEntire(expStr.trim())
      if (cmpMatch != null) {
        val op = cmpMatch.groupValues[1]
        val rhs = cmpMatch.groupValues[2].toDoubleOrNull()
        val lhs = actual.doubleOrNull ?: actStr.toDoubleOrNull()
        if (lhs != null && rhs != null) {
          return when (op) {
            "<" -> lhs < rhs
            "<=" -> lhs <= rhs
            ">" -> lhs > rhs
            ">=" -> lhs >= rhs
            "==" -> abs(lhs - rhs) < 1e-6
            "!=" -> abs(lhs - rhs) >= 1e-6
            else -> false
          }
        }
      }

      val expNum = expected.doubleOrNull
      val actNum = actual.doubleOrNull
      if (!expected.isString && expNum != null && actNum != null) {
        return abs(expNum - actNum) < 1e-6
      }
      val expBool = expected.booleanOrNull
      val actBool = actual.booleanOrNull
      if (!expected.isString && expBool != null && actBool != null) {
        return expBool == actBool
      }
      return actStr == expStr
    }
    return actual == expected
  }

  /** [actual] has each of [subset]'s fields, matched as an `expect` value is. */
  fun subsetMatches(actual: JsonObject, subset: JsonObject): Boolean =
    jsonSubsetMatches(actual, subset)

  /** A step's keys that are not its command's arguments. */
  private val STEP_KEYS =
    setOf(
      "snapshot",
      "storeShot",
      "expect",
      "wait",
      "sleep",
      "waitFor",
      "scrollTo",
      "noTrackingBeforeConsent",
    )

  private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

  /**
   * A `tap` the label rules answer ([ScenarioPhoneSteps.tap]): a string, or an object with `label`,
   * `optional` or a negative `index`. Any other object is the `tap` command's own (a point, a
   * selector, a watch face slot), sent as it is.
   */
  private fun isLabelTap(tap: JsonElement): Boolean =
    when (tap) {
      is JsonPrimitive -> tap.isString
      is JsonObject ->
        "slot" !in tap &&
          ("label" in tap ||
            "optional" in tap ||
            ((tap["index"] as? JsonPrimitive)?.intOrNull ?: 0) < 0)
      else -> false
    }

  private val TAP_SELECTOR_KEYS =
    setOf("text", "desc", "textContains", "descContains", "resourceId", "cls", "clickable")

  private val PHONE_EXPECTATIONS = setOf("shown", "notShown", "appErrors", "crash", "announced")

  private fun isPhoneExpectation(key: String): Boolean =
    key in PHONE_EXPECTATIONS || key == "info" || key.startsWith("info.")

  /**
   * `shown` / `notShown` (a label, a selector or a list of them, by the label rules), `appErrors`
   * (how many of the events are the app's errors, Play services' startup noise left out), `crash`
   * (matches an `error` event's exception class and stack frames), `announced` (text expected in
   * the screen-reader transcript), and `info.<path>` (the `info` command's reply: `info.activity`,
   * `info.screenFingerprint`).
   */
  private fun phoneExpectations(
    expect: JsonObject,
    phone: ScenarioPhoneSteps,
    target: ScenarioPhoneSteps.Target,
    events: List<JsonObject>,
    fallbackCrashError: String? = null,
  ): List<AssertionOutcome> {
    val out = mutableListOf<AssertionOutcome>()
    val info by lazy { phone.send("info", emptyMap(), target) }
    for ((key, expected) in expect) {
      when (key) {
        "shown",
        "notShown" -> {
          val want = key == "shown"
          val labels = expected as? JsonArray ?: JsonArray(listOf(expected))
          for (label in labels) {
            val found = phone.find(label, target)
            val ok = (found != null) == want
            out +=
              AssertionOutcome(
                key = "$key ${ScenarioPhoneSteps.describe(label)}",
                passed = ok,
                expected = label,
                actual =
                  found?.let { "${it.second.size} node(s) by ${JsonObject(it.first)}" }
                    ?: "not shown",
                detail = if (ok) null else phone.screen(target),
              )
          }
        }
        "announced" -> {
          val announcements =
            events
              .filter { (it["event"] as? JsonPrimitive)?.contentOrNull == "screenReader" }
              .mapNotNull { (it["text"] as? JsonPrimitive)?.contentOrNull }
              .ifEmpty {
                runCatching {
                    val rep =
                      phone.send("screenReader", mapOf("op" to JsonPrimitive("transcript")), target)
                    (rep["transcript"] as? JsonArray)
                      ?.mapNotNull {
                        ((it as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull
                      }
                      .orEmpty()
                  }
                  .getOrDefault(emptyList())
              }
          val items = expected as? JsonArray ?: JsonArray(listOf(expected))
          for (item in items) {
            val needle =
              when (item) {
                is JsonPrimitive -> item.contentOrNull.orEmpty()
                is JsonObject -> (item["contains"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                else -> item.toString()
              }
            val ok = announcements.any { it.contains(needle, ignoreCase = true) }
            out +=
              AssertionOutcome(
                key = "announced \"$needle\"",
                passed = ok,
                expected = item,
                actual =
                  if (announcements.isEmpty()) "no announcements"
                  else announcements.joinToString(" | "),
              )
          }
        }
        "appErrors" -> {
          val errors = ScenarioPhoneSteps.appErrors(events)
          out +=
            AssertionOutcome(
              key = key,
              passed = matchesValue(JsonPrimitive(errors.size), expected),
              expected = expected,
              actual = "${errors.size}",
              detail = errors.firstOrNull()?.toString()?.take(400),
            )
        }
        "crash" -> {
          out += CrashMatcher.evaluate(expected, events, fallbackCrashError)
        }
        else -> {
          val resolved = if (key == "info") info else resolvePath(info, key.removePrefix("info."))
          out +=
            AssertionOutcome(
              key = key,
              passed = matchesValue(resolved, expected),
              expected = expected,
              actual = resolved?.toString() ?: "null",
            )
        }
      }
    }
    return out
  }

  private fun jsonSubsetMatches(actual: JsonObject, subset: JsonObject): Boolean {
    for ((k, v) in subset) {
      if (!matchesValue(actual[k], v)) return false
    }
    return true
  }

  fun matchColorSpec(actualHex: String, spec: String): Boolean {
    val actualRgb = parseHexRgb(actualHex) ?: return false
    val normalized = spec.replace("+-", "±")
    val targetPart = normalized.substringBefore('±').trim()
    val tol = if ('±' in normalized) normalized.substringAfter('±').trim().toIntOrNull() ?: 0 else 0
    val targetRgb = parseHexRgb(targetPart) ?: return false
    return abs(actualRgb[0] - targetRgb[0]) <= tol &&
      abs(actualRgb[1] - targetRgb[1]) <= tol &&
      abs(actualRgb[2] - targetRgb[2]) <= tol
  }

  private fun parseHexRgb(hex: String): IntArray? {
    val clean = hex.trim().removePrefix("#")
    val rgb =
      when (clean.length) {
        6 -> clean.toLongOrNull(16)?.toInt() ?: return null
        8 -> (clean.toLongOrNull(16) ?: return null).toInt()
        else -> return null
      }
    return intArrayOf((rgb ushr 16) and 0xFF, (rgb ushr 8) and 0xFF, rgb and 0xFF)
  }

  fun computeLitPixelRatio(img: BufferedImage): Double {
    val total = img.width.toLong() * img.height.toLong()
    if (total <= 0L) return 0.0
    var lit = 0L
    for (y in 0 until img.height) {
      for (x in 0 until img.width) {
        val argb = img.getRGB(x, y)
        val a = (argb ushr 24) and 0xFF
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        if (a > 16 && (r > 16 || g > 16 || b > 16)) {
          lit++
        }
      }
    }
    return lit.toDouble() / total.toDouble()
  }

  private fun matchGolden(
    key: String,
    expected: JsonElement,
    currentFrame: SnapshotRecord?,
    goldens: GoldenScreenshots.Context?,
    stepSnapshot: String?,
  ): AssertionOutcome {
    if (currentFrame == null) return AssertionOutcome(key, false, expected, "no current frame")
    if (goldens == null) return AssertionOutcome(key, false, expected, "no golden directory")
    val options =
      try {
        GoldenScreenshots.Options.parse(expected, stepSnapshot)
      } catch (e: IllegalArgumentException) {
        return AssertionOutcome(key, false, expected, "invalid", e.message)
      }
    val outcome = GoldenScreenshots.check(currentFrame.image, options, goldens)
    return AssertionOutcome(key, outcome.passed, expected, outcome.actual, outcome.detail)
  }

  fun countDifferentPixels(a: BufferedImage, b: BufferedImage): Int {
    if (a.width != b.width || a.height != b.height) {
      return max(a.width * a.height, b.width * b.height)
    }
    var diff = 0
    for (y in 0 until a.height) {
      for (x in 0 until a.width) {
        if (a.getRGB(x, y) != b.getRGB(x, y)) diff++
      }
    }
    return diff
  }

  private fun sampleRegionHex(img: BufferedImage, cx: Int, cy: Int, radius: Int): String {
    val x0 = max(0, cx - radius)
    val x1 = min(img.width - 1, cx + radius)
    val y0 = max(0, cy - radius)
    val y1 = min(img.height - 1, cy + radius)
    var rSum = 0L
    var gSum = 0L
    var bSum = 0L
    var count = 0L
    for (y in y0..y1) {
      for (x in x0..x1) {
        val argb = img.getRGB(x, y)
        rSum += (argb ushr 16) and 0xFF
        gSum += (argb ushr 8) and 0xFF
        bSum += argb and 0xFF
        count++
      }
    }
    if (count == 0L) return "#000000"
    return "#%02X%02X%02X"
      .format((rSum / count).toInt(), (gSum / count).toInt(), (bSum / count).toInt())
  }

  private fun describeStepAction(step: JsonObject): String {
    val keys = step.keys.filter { it != "device" }
    return keys
      .joinToString("+") { key ->
        val value = step[key]
        when {
          key in LABEL_STEPS && (value as? JsonPrimitive)?.isString == true ->
            "$key \"${value.content}\""
          key in LABEL_STEPS && value is JsonObject && "label" in value ->
            "$key ${ScenarioPhoneSteps.describe(value)}"
          else -> key
        }
      }
      .ifEmpty { "noop" }
  }

  private fun printSummary(report: ScenarioReport) {
    val statusWord = if (report.passed) "PASSED" else "FAILED"
    println(
      "Scenario '${report.name}': $statusWord (${report.steps.count { it.passed }}/${report.steps.size} steps, " +
        "${report.snapshots.size} snapshots, ${report.durationMs} ms)",
    )
    for (step in report.steps) {
      val mark = if (step.passed) "PASS" else "FAIL"
      val snapSuffix = step.snapshot?.let { " [snapshot: $it]" }.orEmpty()
      println("  [$mark] step ${step.index}: ${step.action}$snapSuffix (${step.durationMs} ms)")
      if (step.error != null) {
        println("         error: ${step.error}")
      }
      for (a in step.assertions.filter { !it.passed }) {
        println("         expect ${a.key}: expected ${a.expected}, got ${a.actual}")
      }
    }
    println("  Report: ${report.reportFile.absolutePath}")
  }

  /**
   * Parses a `.jsonl` (one step object per line), `.json` or `.yaml`/`.yml` scenario file into
   * [ScenarioSpec], its `include`s resolved against the file's directory.
   */
  fun parseScenarioFile(file: File): ScenarioSpec {
    require(file.isFile) { "no such scenario file: $file" }
    val text = file.readText()
    val dir = file.absoluteFile.parentFile
    if (file.extension.equals("jsonl", ignoreCase = true)) {
      return parseJsonLines(text, defaultName = file.nameWithoutExtension, baseDir = dir)
    }
    val isJson =
      file.extension.equals("json", ignoreCase = true) || text.trimStart().startsWith("{")
    return parseScenario(
      text,
      jsonFormat = isJson,
      defaultName = file.nameWithoutExtension,
      baseDir = dir,
    )
  }

  /**
   * JSON Lines: each non-blank line that is not a `#` or `//` comment is one step object, in the
   * same shape as an entry of a JSON or YAML scenario's `steps` list.
   */
  fun parseJsonLines(
    text: String,
    defaultName: String = "scenario",
    baseDir: File? = null,
  ): ScenarioSpec {
    val steps = parseJsonLinesSteps(text, "scenario '$defaultName'")
    return ScenarioSpec(
      name = defaultName,
      goldenDir = baseDir?.let { resolveAgainst(it, "goldens/${safeGoldenDirName(defaultName)}") },
      steps =
        Includes(files = true)
          .expand(steps, emptyMap(), baseDir, "scenario '$defaultName'", "<root>"),
    )
  }

  private fun parseJsonLinesSteps(text: String, where: String): JsonArray {
    val steps = mutableListOf<JsonElement>()
    for ((lineNo, raw) in text.lines().withIndex()) {
      val line = raw.trim()
      if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) continue
      val el =
        try {
          Json.parseToJsonElement(line)
        } catch (e: IllegalArgumentException) {
          throw IllegalArgumentException(
            "$where line ${lineNo + 1} is not valid JSON: ${e.message}",
            e,
          )
        }
      steps +=
        el as? JsonObject
          ?: throw IllegalArgumentException("$where line ${lineNo + 1} must be a JSON object")
    }
    return JsonArray(steps)
  }

  fun parseYamlObject(text: String): JsonObject = MiniYamlParser.parseObject(text)

  /**
   * A JSON or YAML scenario: `name` and `steps`, and optionally `groups` (named step lists that an
   * `include` step names), `state` (`--state` fixtures, relative to [baseDir]), `launch` and
   * `browser` (launch flags, as a fixture's `launch`) and `matrix`.
   */
  fun parseScenario(
    text: String,
    jsonFormat: Boolean = text.trimStart().startsWith("{"),
    defaultName: String = "scenario",
    baseDir: File? = null,
    /**
     * False for a document from someone who may not read this host's files (a hosted session's
     * caller): an `include` of a file, or a `state` path, is an error rather than read.
     */
    files: Boolean = true,
    /**
     * The most steps the document may expand to, groups and includes included: enforced while
     * expanding, so a document whose groups include each other many times over fails at the budget
     * rather than after building every step.
     */
    maxSteps: Int = Int.MAX_VALUE,
  ): ScenarioSpec {
    // maxSteps also bounds the includes followed: see Includes.
    val root =
      if (jsonFormat) {
        Json.parseToJsonElement(text).jsonObject
      } else {
        MiniYamlParser.parseObject(text)
      }
    val name = (root["name"] as? JsonPrimitive)?.contentOrNull ?: defaultName
    val where = "scenario '$name'"
    val stepsEl =
      root["steps"] as? JsonArray
        ?: throw IllegalArgumentException("$where must contain a 'steps' list")
    val steps =
      Includes(files, maxSteps).expand(stepsEl, groupsOf(root, where), baseDir, where, "<root>")
    val state =
      when (val el = root["state"]) {
          null,
          is JsonNull -> emptyList()
          is JsonPrimitive -> listOf(el.content)
          is JsonArray ->
            el.map {
              (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
                ?: throw IllegalArgumentException("$where: state takes paths")
            }
          else -> throw IllegalArgumentException("$where: state takes a path or a list")
        }
        .also {
          require(files || it.isEmpty()) {
            "$where: state names files, which this runner does not read"
          }
        }
        .map { resolveAgainst(baseDir, it) }
    val launchEl = root["launch"]
    require(launchEl == null || launchEl is JsonObject) {
      "$where: launch must map flags to values"
    }
    val browser = (root["browser"] as? JsonPrimitive)?.contentOrNull
    // `snapshot: <name>` starts from a saved snapshot (`--from-snapshot`): a name, or a directory
    // relative to the scenario.
    val snapshot =
      (root["snapshot"] as? JsonPrimitive)?.contentOrNull?.let {
        if ('/' in it || it.startsWith(".")) resolveAgainst(baseDir, it).path else it
      }
    val shorthands =
      listOfNotNull(
          browser?.let { "browser" to JsonPrimitive(it) },
          snapshot?.let { "from-snapshot" to JsonPrimitive(it) },
        )
        .toMap()
    val launch =
      if (shorthands.isEmpty()) launchEl as JsonObject?
      else JsonObject(shorthands + (launchEl as JsonObject? ?: emptyMap()))
    val matrix = root["matrix"]
    require(matrix == null || matrix is JsonObject) { "$where: matrix must map axes to values" }
    val storeEl = root["store"]
    require(storeEl == null || storeEl is JsonObject) { "$where: store must be an object" }
    val store = storeEl?.let { StoreConfig.parse(it as JsonObject, baseDir, files) }
    val goldensPath = (root["goldens"] as? JsonPrimitive)?.contentOrNull
    require(files || goldensPath == null) {
      "$where: goldens names a directory, which this runner does not read"
    }
    val goldenDir =
      when {
        !files || baseDir == null && goldensPath == null -> null
        goldensPath != null -> resolveAgainst(baseDir, goldensPath)
        else -> resolveAgainst(baseDir, "goldens/${safeGoldenDirName(name)}")
      }
    return ScenarioSpec(
      name = name,
      steps = steps,
      state = state,
      launch = launch,
      matrix = matrix as JsonObject?,
      store = store,
      goldenDir = goldenDir,
    )
  }

  private fun safeGoldenDirName(name: String): String = name.replace(Regex("[^A-Za-z0-9._-]"), "_")

  private fun resolveAgainst(dir: File?, path: String): File {
    val f = File(path)
    return (if (f.isAbsolute || dir == null) f else File(dir, path)).absoluteFile.normalize()
  }

  private fun groupsOf(root: JsonObject, where: String): Map<String, JsonArray> {
    val groups = root["groups"] ?: return emptyMap()
    val obj =
      groups as? JsonObject
        ?: throw IllegalArgumentException("$where: groups must map names to step lists")
    return obj.mapValues { (name, steps) ->
      steps as? JsonArray
        ?: throw IllegalArgumentException("$where: group '$name' must be a list of steps")
    }
  }

  /**
   * Expands `include` steps: `include: <group>` (one of the file's `groups`), `include: <file>`
   * (another scenario file's `steps`, relative to the including file), `include: { file, group }`
   * (a group of another file), or a list of them. A `device` beside it applies to each included
   * step that names none. A cycle is an error.
   */
  private class Includes(private val files: Boolean, private val maxSteps: Int = Int.MAX_VALUE) {
    /** Steps made so far, across every level: each final step is made once, at its deepest. */
    private var made = 0
    /**
     * Includes followed so far. Bounded too, by the same budget: groups of nothing that include
     * each other many times over make no steps, but following them is still exponential work.
     */
    private var followed = 0
    private val stack = ArrayDeque<String>()

    fun expand(
      steps: JsonArray,
      groups: Map<String, JsonArray>,
      dir: File?,
      where: String,
      scope: String,
    ): List<JsonObject> {
      val out = mutableListOf<JsonObject>()
      steps.forEachIndexed { idx, el ->
        val obj =
          el as? JsonObject
            ?: throw IllegalArgumentException("$where step ${idx + 1} must be an object")
        val include = obj["include"]
        if (include == null) {
          require(++made <= maxSteps) { "$where: expands to more than $maxSteps steps" }
          out += withRouteFile(obj, dir)
          return@forEachIndexed
        }
        val extra = obj.keys - setOf("include", "device")
        require(extra.isEmpty()) {
          "$where step ${idx + 1}: include takes only a device beside it, not " +
            extra.joinToString()
        }
        val device = obj["device"]
        val refs = include as? JsonArray ?: JsonArray(listOf(include))
        for (ref in refs) {
          require(++followed <= maxSteps) { "$where: follows more than $maxSteps includes" }
          val included = resolve(ref, groups, dir, where, scope)
          out +=
            if (device == null) included
            else included.map { if ("device" in it) it else JsonObject(it + ("device" to device)) }
        }
      }
      return out
    }

    /**
     * A `location` step's `route` file (`location: { route: run.gpx }` or `cmd: location`) relative
     * to the scenario's directory; a preset (`run`, `cycle`, `drive`) stays as it is.
     */
    private fun withRouteFile(step: JsonObject, dir: File?): JsonObject {
      if (dir == null) return step
      fun resolved(entry: JsonObject): JsonObject? {
        val route = (entry["route"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (route.isNullOrBlank() || route.lowercase() in setOf("run", "cycle", "drive")) {
          return null
        }
        if (File(route).isAbsolute) return null
        val file = File(dir, route).absoluteFile.normalize()
        return JsonObject(entry + ("route" to JsonPrimitive(file.path)))
      }
      val shorthand = step["location"] as? JsonObject
      if (shorthand != null) {
        return resolved(shorthand)?.let { JsonObject(step + ("location" to it)) } ?: step
      }
      if ((step["cmd"] as? JsonPrimitive)?.contentOrNull == "location") {
        return resolved(step) ?: step
      }
      return step
    }

    private fun resolve(
      ref: JsonElement,
      groups: Map<String, JsonArray>,
      dir: File?,
      where: String,
      scope: String,
    ): List<JsonObject> {
      val (fileName, groupName) =
        when (ref) {
          is JsonPrimitive -> ref.content.let { if (it in groups) null to it else it to null }
          is JsonObject ->
            (ref["file"] as? JsonPrimitive)?.contentOrNull to
              (ref["group"] as? JsonPrimitive)?.contentOrNull
          else -> throw IllegalArgumentException("$where: include takes a group, a file or a list")
        }
      if (fileName == null) {
        val name =
          groupName ?: throw IllegalArgumentException("$where: include names no group or file")
        val body = groups[name] ?: throw IllegalArgumentException("$where: no group '$name'")
        return within("$scope#$name") { expand(body, groups, dir, "$where group '$name'", scope) }
      }
      require(files) {
        "$where: include of a file ($fileName); this runner reads only the document's own groups"
      }
      val file = resolveAgainst(dir, fileName)
      require(file.isFile) { "$where: no such include file: $file" }
      val text = file.readText()
      val fileWhere = "include ${file.name}"
      return within("${file.path}#${groupName.orEmpty()}") {
        if (file.extension.equals("jsonl", ignoreCase = true)) {
          require(groupName == null) { "$fileWhere: a JSON Lines file has no groups" }
          expand(
            parseJsonLinesSteps(text, fileWhere),
            emptyMap(),
            file.parentFile,
            fileWhere,
            file.path,
          )
        } else {
          val root = parseDocument(text, json = file.extension.equals("json", ignoreCase = true))
          val fileGroups = groupsOf(root, fileWhere)
          val body =
            if (groupName != null) {
              fileGroups[groupName]
                ?: throw IllegalArgumentException("$fileWhere: no group '$groupName'")
            } else {
              root["steps"] as? JsonArray
                ?: throw IllegalArgumentException("$fileWhere has no 'steps' list")
            }
          expand(body, fileGroups, file.parentFile, fileWhere, file.path)
        }
      }
    }

    private fun <T> within(key: String, body: () -> T): T {
      if (key in stack) {
        throw IllegalArgumentException("include cycle: ${(stack + key).joinToString(" -> ")}")
      }
      stack.addLast(key)
      try {
        return body()
      } finally {
        stack.removeLast()
      }
    }
  }

  /** The `tap` / `waitFor` steps whose label [describeStepAction] shows. */
  private val LABEL_STEPS = setOf("tap", "waitFor", "scrollTo", "a11yTo")

  private val NUMERIC_COMPARISON_REGEX = Regex("""^(<=|>=|<|>|==|!=)\s*(-?\d+(?:\.\d+)?)$""")

  private fun sha256(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
      val buf = ByteArray(8192)
      while (true) {
        val r = input.read(buf)
        if (r <= 0) break
        md.update(buf, 0, r)
      }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
  }

  /**
   * Drives a running [PairedLaunch] over piped streams, correlating replies by `"id"` while
   * buffering asynchronous `"event"` JSON objects for `events.contains` assertions.
   */
  class PipedSessionTransport(
    private val writer: PipedWriter,
    private val outboundLines: LinkedBlockingQueue<String>,
    private val sessionExit: CompletableFuture<Int>,
    private val verbose: Boolean,
  ) : Transport {
    private val nextId = AtomicInteger(1)
    private val collectedEvents = mutableListOf<JsonObject>()
    private var readySeen = 0

    override fun awaitReady(expectedDevices: Int, timeoutMs: Long) {
      val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
      while (readySeen < expectedDevices) {
        val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
        if (remainingMs <= 0L) {
          throw IllegalStateException(
            "timed out waiting for simulator ready ($readySeen/$expectedDevices ready)",
          )
        }
        if (sessionExit.isDone && outboundLines.isEmpty()) {
          throw IllegalStateException(
            "simulator exited (${sessionExit.getNow(-1)}) before ready ($readySeen/$expectedDevices)",
          )
        }
        val line = outboundLines.poll(min(remainingMs, 500L), TimeUnit.MILLISECONDS) ?: continue
        val obj = parseJsonObjectOrNull(line) ?: continue
        if ("event" in obj) {
          collectedEvents += obj
          if ((obj["event"] as? JsonPrimitive)?.contentOrNull == "ready") {
            readySeen++
          }
        }
      }
    }

    override fun send(command: JsonObject, timeoutMs: Long): JsonObject {
      val existingId =
        (command["id"] as? JsonPrimitive)
          ?.takeIf { command["id"] !is JsonNull }
          ?.content
          ?.takeIf { it.isNotEmpty() }
      val expectedId = existingId ?: "sc-${nextId.getAndIncrement()}"
      val withId =
        if (existingId != null) command
        else JsonObject(mapOf("id" to JsonPrimitive(expectedId)) + command)
      val serialized = withId.toString()
      if (verbose) System.err.println("compose-preview scenario -> $serialized")
      writer.write(serialized)
      writer.write("\n")
      writer.flush()

      val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
      while (true) {
        val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
        if (remainingMs <= 0L) {
          throw IllegalStateException("timed out waiting for reply to $serialized")
        }
        if (sessionExit.isDone && outboundLines.isEmpty()) {
          throw IllegalStateException("simulator exited while awaiting reply to $serialized")
        }
        val line = outboundLines.poll(min(remainingMs, 500L), TimeUnit.MILLISECONDS) ?: continue
        val obj = parseJsonObjectOrNull(line) ?: continue
        if ("event" in obj && "id" !in obj) {
          collectedEvents += obj
          if ((obj["event"] as? JsonPrimitive)?.contentOrNull == "ready") {
            readySeen++
          }
          continue
        }
        val replyId = (obj["id"] as? JsonPrimitive)?.takeIf { obj["id"] !is JsonNull }?.content
        if (replyId == expectedId || (replyId == null && "ok" in obj)) {
          return obj
        }
      }
    }

    override fun events(): List<JsonObject> = ArrayList(collectedEvents)

    override fun close() {
      runCatching { writer.close() }
    }

    private fun parseJsonObjectOrNull(line: String): JsonObject? {
      val trimmed = line.trim()
      if (!trimmed.startsWith("{")) return null
      return runCatching { Json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
    }
  }

  /**
   * Compact indentation-aware YAML subset parser for scenario files (supports block mappings, `-`
   * sequences, inline JSON `{...}` / `[...]`, quoted/unquoted scalars, numbers, booleans, and `#`
   * comments without pulling an external YAML library onto `:cli`'s classpath).
   */
  /** A scenario or `--state` document, JSON or the YAML subset [MiniYamlParser] reads. */
  fun parseDocument(text: String, json: Boolean): JsonObject =
    if (json || text.trimStart().startsWith("{")) {
      Json.parseToJsonElement(text) as? JsonObject
        ?: throw IllegalArgumentException("the document must be an object")
    } else {
      MiniYamlParser.parseObject(text)
    }

  object MiniYamlParser {
    private data class Line(val indent: Int, val text: String, val lineNumber: Int)

    fun parseObject(yaml: String): JsonObject {
      val lines = preprocess(yaml)
      if (lines.isEmpty()) return buildJsonObject {}
      val (el, _) = parseBlock(lines, 0, lines[0].indent)
      return el as? JsonObject ?: throw IllegalArgumentException("YAML root must be a mapping")
    }

    private fun preprocess(yaml: String): List<Line> {
      val out = mutableListOf<Line>()
      yaml.lines().forEachIndexed { idx, raw ->
        val stripped = stripComment(raw)
        if (stripped.isBlank() || stripped.trim() == "---" || stripped.trim() == "...") {
          return@forEachIndexed
        }
        val indent = stripped.indexOfFirst { !it.isWhitespace() }
        out +=
          Line(indent = indent, text = stripped.substring(indent).trimEnd(), lineNumber = idx + 1)
      }
      return out
    }

    private fun stripComment(line: String): String {
      var inSingle = false
      var inDouble = false
      var i = 0
      while (i < line.length) {
        val c = line[i]
        if (c == '\\' && inDouble && i + 1 < line.length) {
          i += 2
          continue
        }
        if (c == '\'' && !inDouble) inSingle = !inSingle
        else if (c == '"' && !inSingle) inDouble = !inDouble
        else if (c == '#' && !inSingle && !inDouble && (i == 0 || line[i - 1].isWhitespace())) {
          return line.substring(0, i)
        }
        i++
      }
      return line
    }

    private fun parseBlock(lines: List<Line>, start: Int, baseIndent: Int): Pair<JsonElement, Int> {
      val first = lines[start]
      return if (first.text == "-" || first.text.startsWith("- ")) {
        parseSequence(lines, start, baseIndent)
      } else {
        parseMapping(lines, start, baseIndent)
      }
    }

    private fun parseSequence(lines: List<Line>, start: Int, seqIndent: Int): Pair<JsonArray, Int> {
      val items = mutableListOf<JsonElement>()
      var idx = start
      while (idx < lines.size) {
        val line = lines[idx]
        if (line.indent < seqIndent) break
        if (line.indent != seqIndent || !(line.text == "-" || line.text.startsWith("- "))) break

        val afterDash = if (line.text == "-") "" else line.text.substring(2).trimStart()
        if (afterDash.isEmpty()) {
          idx++
          if (idx < lines.size && lines[idx].indent > seqIndent) {
            val (child, nextIdx) = parseBlock(lines, idx, lines[idx].indent)
            items += child
            idx = nextIdx
          } else {
            items += JsonNull
          }
        } else if (isInlineJson(afterDash)) {
          items += parseScalarOrInlineJson(afterDash)
          idx++
        } else if (splitKeyValue(afterDash) != null) {
          // Inline mapping item under `- key: value`, possibly followed by more indented keys!
          val itemIndent = line.indent + 2
          val synthetic = mutableListOf(Line(itemIndent, afterDash, line.lineNumber))
          idx++
          while (idx < lines.size && lines[idx].indent >= itemIndent) {
            synthetic += lines[idx]
            idx++
          }
          val (obj, _) = parseMapping(synthetic, 0, itemIndent)
          items += obj
        } else {
          items += parseScalarOrInlineJson(afterDash)
          idx++
        }
      }
      return JsonArray(items) to idx
    }

    private fun parseMapping(lines: List<Line>, start: Int, mapIndent: Int): Pair<JsonObject, Int> {
      val map = LinkedHashMap<String, JsonElement>()
      var idx = start
      while (idx < lines.size) {
        val line = lines[idx]
        if (line.indent < mapIndent) break
        if (line.indent > mapIndent) {
          throw IllegalArgumentException(
            "unexpected indentation at YAML line ${line.lineNumber}: '${line.text}'",
          )
        }
        if (line.text == "-" || line.text.startsWith("- ")) break
        val kv =
          splitKeyValue(line.text)
            ?: throw IllegalArgumentException(
              "expected 'key: value' at YAML line ${line.lineNumber}: '${line.text}'",
            )
        val key = unquoteKey(kv.first)
        val rawVal = kv.second
        idx++
        if (rawVal.isEmpty()) {
          if (idx < lines.size && lines[idx].indent > mapIndent) {
            val (child, nextIdx) = parseBlock(lines, idx, lines[idx].indent)
            map[key] = child
            idx = nextIdx
          } else {
            map[key] = JsonNull
          }
        } else {
          map[key] = parseScalarOrInlineJson(rawVal)
        }
      }
      return JsonObject(map) to idx
    }

    private fun splitKeyValue(text: String): Pair<String, String>? {
      var inSingle = false
      var inDouble = false
      var braceDepth = 0
      var bracketDepth = 0
      var i = 0
      while (i < text.length) {
        val c = text[i]
        if (c == '\\' && inDouble && i + 1 < text.length) {
          i += 2
          continue
        }
        when {
          c == '\'' && !inDouble -> inSingle = !inSingle
          c == '"' && !inSingle -> inDouble = !inDouble
          !inSingle && !inDouble && c == '{' -> braceDepth++
          !inSingle && !inDouble && c == '}' -> braceDepth = max(0, braceDepth - 1)
          !inSingle && !inDouble && c == '[' -> bracketDepth++
          !inSingle && !inDouble && c == ']' -> bracketDepth = max(0, bracketDepth - 1)
          !inSingle && !inDouble && braceDepth == 0 && bracketDepth == 0 && c == ':' -> {
            if (i == text.length - 1 || text[i + 1].isWhitespace()) {
              val key = text.substring(0, i).trim()
              val value = text.substring(i + 1).trim()
              if (key.isNotEmpty()) return key to value
            }
          }
        }
        i++
      }
      return null
    }

    private fun unquoteKey(raw: String): String {
      if (
        raw.length >= 2 &&
          ((raw.startsWith('"') && raw.endsWith('"')) ||
            (raw.startsWith('\'') && raw.endsWith('\'')))
      ) {
        return raw.substring(1, raw.length - 1)
      }
      return raw
    }

    private fun isInlineJson(s: String): Boolean {
      val t = s.trim()
      return (t.startsWith("{") && t.endsWith("}")) || (t.startsWith("[") && t.endsWith("]"))
    }

    private fun parseScalarOrInlineJson(raw: String): JsonElement {
      val t = raw.trim()
      if (isInlineJson(t)) {
        runCatching {
          return Json.parseToJsonElement(t)
        }
        return parseFlowYaml(t)
      }
      if (t == "null" || t == "~") return JsonNull
      if (t == "true") return JsonPrimitive(true)
      if (t == "false") return JsonPrimitive(false)
      if (t.length >= 2 && t.startsWith('"') && t.endsWith('"')) {
        return runCatching { Json.parseToJsonElement(t) as JsonPrimitive }
          .getOrElse { JsonPrimitive(t.substring(1, t.length - 1)) }
      }
      if (t.length >= 2 && t.startsWith('\'') && t.endsWith('\'')) {
        return JsonPrimitive(t.substring(1, t.length - 1).replace("''", "'"))
      }
      t.toLongOrNull()?.let {
        return JsonPrimitive(it)
      }
      t.toDoubleOrNull()?.let {
        return JsonPrimitive(it)
      }
      return JsonPrimitive(t)
    }

    /**
     * Handles YAML flow objects/lists with unquoted keys like `{ time: "10:08", frozen: true }`.
     */
    private fun parseFlowYaml(flow: String): JsonElement {
      val t = flow.trim()
      if (t.startsWith("{") && t.endsWith("}")) {
        val body = t.substring(1, t.length - 1).trim()
        if (body.isEmpty()) return buildJsonObject {}
        val map = LinkedHashMap<String, JsonElement>()
        for (part in splitFlowTopLevel(body)) {
          val kv = splitKeyValue(part.trim()) ?: continue
          map[unquoteKey(kv.first)] = parseScalarOrInlineJson(kv.second)
        }
        return JsonObject(map)
      }
      if (t.startsWith("[") && t.endsWith("]")) {
        val body = t.substring(1, t.length - 1).trim()
        if (body.isEmpty()) return buildJsonArray {}
        return JsonArray(splitFlowTopLevel(body).map { parseScalarOrInlineJson(it) })
      }
      return JsonPrimitive(t)
    }

    private fun splitFlowTopLevel(body: String): List<String> {
      val parts = mutableListOf<String>()
      var start = 0
      var inSingle = false
      var inDouble = false
      var depth = 0
      var i = 0
      while (i < body.length) {
        val c = body[i]
        if (c == '\\' && inDouble && i + 1 < body.length) {
          i += 2
          continue
        }
        when {
          c == '\'' && !inDouble -> inSingle = !inSingle
          c == '"' && !inSingle -> inDouble = !inDouble
          !inSingle && !inDouble && (c == '{' || c == '[') -> depth++
          !inSingle && !inDouble && (c == '}' || c == ']') -> depth = max(0, depth - 1)
          !inSingle && !inDouble && depth == 0 && c == ',' -> {
            parts += body.substring(start, i)
            start = i + 1
          }
        }
        i++
      }
      val tail = body.substring(start).trim()
      if (tail.isNotEmpty()) parts += tail
      return parts
    }
  }
}
