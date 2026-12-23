package ee.schimke.composeai.simulator.scenario

import java.io.File
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * Records live simulator inputs (from the desktop window, `--control stdio`, or the service web
 * viewer) as declarative scenario steps, resolving tap coordinates to stable UI selectors,
 * collapsing scrolls into `scrollTo`, inserting `waitFor: { screen: ... }` on screen changes,
 * capturing crash expectations from `error` events, and writing the starting `--state` fixture.
 */
class ScenarioRecorder(
  val name: String,
  /** Optional synchronous query to the live simulator (`hierarchy`, `nodeAt`, `info`, etc.). */
  private val query: ((JsonObject) -> JsonObject?)? = null,
  /** Starting `--state` sections (from launch flags or initial device state). */
  initialState: Map<String, JsonElement> = emptyMap(),
) {

  data class RecordingResult(
    val scenarioYaml: String,
    val stateYaml: String?,
    val stepCount: Int,
    val crash: JsonObject?,
  )

  private val lock = Any()
  private val steps = mutableListOf<JsonObject>()
  private val stateSections = LinkedHashMap<String, JsonElement>(initialState)
  private var lastFingerprint: String? = null
  private var observedCrash: JsonObject? = null

  // Pointer gesture tracking for `touch` down/move/up sequences.
  private var severalFingers = false
  private var downX: Int? = null
  private var downY: Int? = null
  private var downHierarchy: JsonObject? = null
  private var movedDistance: Double = 0.0
  private var lastMoveX: Int? = null
  private var lastMoveY: Int? = null

  // Pre-scroll screen labels so consecutive swipes/scrolls can collapse into `scrollTo`.
  private var preScrollLabels: Set<String>? = null
  private var pendingScrollStartIndex: Int? = null

  /** Number of steps currently recorded. */
  fun stepCount(): Int = synchronized(lock) { steps.size }

  /** Current recorded steps (defensive copy). */
  fun snapshotSteps(): List<JsonObject> = synchronized(lock) { steps.toList() }

  /** Records or updates a starting `--state` section (e.g. `permissions`, `auth`, `network`). */
  fun recordInitialState(section: String, value: JsonElement) =
    synchronized(lock) { stateSections[section] = value }

  /**
   * Observes an inbound simulator event (`ready`, `error`, `activity`, ...).
   *
   * On `ready`, captures the starting `screenFingerprint`. On an app `error` event, records the
   * crash expectation so the resulting scenario matches the crash on replay.
   */
  fun onEvent(event: JsonObject) =
    synchronized(lock) {
      val type = (event["event"] as? JsonPrimitive)?.contentOrNull ?: return@synchronized
      when (type) {
        "ready" -> {
          val fp = (event["screenFingerprint"] as? JsonPrimitive)?.contentOrNull
          if (!fp.isNullOrEmpty()) lastFingerprint = fp
        }
        "error" -> {
          if (ScenarioPhoneSteps.appErrors(listOf(event)).isNotEmpty() && observedCrash == null) {
            observedCrash = CrashMatcher.extractExpectation(event)
          }
        }
      }
    }

  /**
   * Observes an outbound control command before (or as) it is dispatched to the simulator.
   *
   * [preHierarchy] may be passed directly by callers that already have a snapshot; otherwise
   * [query] is used on demand.
   */
  fun onCommand(command: JsonObject, preHierarchy: JsonObject? = null) =
    synchronized(lock) {
      val cmd = (command["cmd"] as? JsonPrimitive)?.contentOrNull ?: return@synchronized
      if (cmd in IGNORED_COMMANDS) return@synchronized

      when (cmd) {
        "touch" -> handleTouch(command, preHierarchy)
        "tap" -> {
          val hierarchy = preHierarchy ?: queryHierarchy()
          maybeInsertScreenWait(hierarchy)
          val tapValue = resolveTapCommand(command, hierarchy)
          maybeCollapseScrollTo(tapValue)
          steps += buildJsonObject { put("tap", tapValue) }
          updateFingerprint(hierarchy)
        }
        "longPress" -> {
          val hierarchy = preHierarchy ?: queryHierarchy()
          maybeInsertScreenWait(hierarchy)
          clearPendingScroll()
          val args = stripMeta(command)
          steps += buildJsonObject { put("longPress", args) }
          updateFingerprint(hierarchy)
        }
        "swipe" -> {
          val hierarchy = preHierarchy ?: queryHierarchy()
          maybeInsertScreenWait(hierarchy)
          beginPendingScroll(hierarchy)
          steps += buildJsonObject { put("swipe", stripMeta(command)) }
          updateFingerprint(hierarchy)
        }
        "scroll" -> {
          val hierarchy = preHierarchy ?: queryHierarchy()
          maybeInsertScreenWait(hierarchy)
          beginPendingScroll(hierarchy)
          steps += buildJsonObject { put("scroll", stripMeta(command)) }
          updateFingerprint(hierarchy)
        }
        "text" -> {
          val text = (command["text"] as? JsonPrimitive)?.contentOrNull ?: return@synchronized
          val replace = (command["replace"] as? JsonPrimitive)?.booleanOrNull == true
          clearPendingScroll()
          val last = steps.lastOrNull()
          val lastText = (last?.get("text") as? JsonPrimitive)?.takeIf { it.isString }?.content
          if (!replace && last != null && last.size == 1 && lastText != null) {
            steps[steps.lastIndex] = buildJsonObject { put("text", lastText + text) }
          } else {
            val hierarchy = preHierarchy ?: queryHierarchy()
            maybeInsertScreenWait(hierarchy)
            if (replace) {
              steps += buildJsonObject { put("text", stripMeta(command)) }
            } else {
              steps += buildJsonObject { put("text", text) }
            }
            updateFingerprint(hierarchy)
          }
        }
        "back" -> {
          val hierarchy = preHierarchy ?: queryHierarchy()
          maybeInsertScreenWait(hierarchy)
          clearPendingScroll()
          steps += buildJsonObject { put("back", true) }
          updateFingerprint(hierarchy)
        }
        "key" -> {
          val keyVal = command["key"] ?: return@synchronized
          val meta = command["meta"] as? JsonArray
          val keyStr = (keyVal as? JsonPrimitive)?.contentOrNull
          val hierarchy = preHierarchy ?: queryHierarchy()
          maybeInsertScreenWait(hierarchy)
          clearPendingScroll()
          if (
            (keyStr.equals("BACK", ignoreCase = true) || keyStr == "4") &&
              (meta == null || meta.isEmpty())
          ) {
            steps += buildJsonObject { put("back", true) }
          } else if (meta == null || meta.isEmpty()) {
            steps += buildJsonObject { put("key", keyVal) }
          } else {
            steps += buildJsonObject { put("key", stripMeta(command)) }
          }
          updateFingerprint(hierarchy)
        }
        in DEVICE_SHORTHAND_COMMANDS -> {
          clearPendingScroll()
          val args = stripMeta(command)
          if (args.isNotEmpty()) {
            steps += buildJsonObject { put(cmd, args) }
          }
        }
        else -> {
          // Other state-changing commands recorded generically if needed.
        }
      }
    }

  /**
   * Produces the final scenario YAML and optional `--state` fixture YAML. If a crash was observed
   * during the recording, attaches `expect: { crash: ... }` to the final step.
   */
  fun finish(stateFileName: String? = null): RecordingResult =
    synchronized(lock) {
      val finalSteps = steps.toMutableList()
      val crash = observedCrash
      if (crash != null) {
        val expectObj = buildJsonObject { put("crash", crash) }
        if (finalSteps.isNotEmpty()) {
          val last = finalSteps.last()
          if ("expect" !in last) {
            val merged = LinkedHashMap(last)
            merged["expect"] = expectObj
            finalSteps[finalSteps.lastIndex] = JsonObject(merged)
          } else {
            finalSteps += buildJsonObject { put("expect", expectObj) }
          }
        } else {
          finalSteps += buildJsonObject { put("expect", expectObj) }
        }
      }

      val hasState = stateSections.isNotEmpty()
      val resolvedStateName = if (hasState) stateFileName ?: "$name.state.yaml" else null
      val stateYaml = if (hasState) ScenarioYaml.renderState("$name-state", stateSections) else null
      val scenarioYaml =
        ScenarioYaml.renderScenario(
          name = name,
          steps = finalSteps,
          statePath = resolvedStateName,
        )
      RecordingResult(
        scenarioYaml = scenarioYaml,
        stateYaml = stateYaml,
        stepCount = finalSteps.size,
        crash = crash,
      )
    }

  /** Writes the scenario YAML (and sibling `.state.yaml` when non-empty) to disk. */
  fun writeTo(scenarioFile: File): RecordingResult {
    val stateFile =
      File(scenarioFile.parentFile ?: File("."), "${scenarioFile.nameWithoutExtension}.state.yaml")
    val result = finish(stateFileName = stateFile.name)
    scenarioFile.absoluteFile.parentFile?.mkdirs()
    scenarioFile.writeText(result.scenarioYaml)
    if (result.stateYaml != null) {
      stateFile.writeText(result.stateYaml)
    }
    return result
  }

  /** A coordinate the viewer sent: a page's pointer is in fractional pixels. */
  private fun JsonPrimitive.pixel(): Int? = doubleOrNull?.takeIf { it.isFinite() }?.roundToInt()

  private fun handleTouch(command: JsonObject, preHierarchy: JsonObject?) {
    val action = (command["action"] as? JsonPrimitive)?.contentOrNull ?: return
    val x = (command["x"] as? JsonPrimitive)?.pixel() ?: return
    val y = (command["y"] as? JsonPrimitive)?.pixel() ?: return
    when (action) {
      "down" -> {
        severalFingers = false
        downX = x
        downY = y
        lastMoveX = x
        lastMoveY = y
        movedDistance = 0.0
        downHierarchy = preHierarchy ?: queryHierarchy()
      }
      "move" -> {
        val px = lastMoveX
        val py = lastMoveY
        if (px != null && py != null) {
          movedDistance += hypot((x - px).toDouble(), (y - py).toDouble())
        }
        lastMoveX = x
        lastMoveY = y
      }
      // Several fingers, or a gesture taken away: neither a tap nor a swipe, and no step says it.
      "pointerDown",
      "cancel" -> {
        severalFingers = action == "pointerDown"
        downX = null
        downY = null
        lastMoveX = null
        lastMoveY = null
        downHierarchy = null
        movedDistance = 0.0
      }
      "up" -> {
        if (severalFingers) {
          severalFingers = false
          return
        }
        val sx = downX ?: x
        val sy = downY ?: y
        val hierarchy = downHierarchy ?: preHierarchy ?: queryHierarchy()
        val dist = maxOf(movedDistance, hypot((x - sx).toDouble(), (y - sy).toDouble()))
        downX = null
        downY = null
        lastMoveX = null
        lastMoveY = null
        downHierarchy = null
        movedDistance = 0.0

        maybeInsertScreenWait(hierarchy)
        if (dist < TAP_SLOP_PX) {
          val tapValue = resolveTapPoint(sx, sy, hierarchy)
          maybeCollapseScrollTo(tapValue)
          steps += buildJsonObject { put("tap", tapValue) }
        } else {
          beginPendingScroll(hierarchy)
          steps += buildJsonObject {
            put(
              "swipe",
              buildJsonObject {
                put("x1", sx)
                put("y1", sy)
                put("x2", x)
                put("y2", y)
              },
            )
          }
        }
        updateFingerprint(hierarchy)
      }
    }
  }

  private fun maybeInsertScreenWait(currentHierarchy: JsonObject?) {
    if (steps.isEmpty()) return
    val fp = fingerprintOf(currentHierarchy) ?: return
    val prev = lastFingerprint
    if (prev != null && fp.isNotEmpty() && fp != prev) {
      val last = steps.lastOrNull()
      if (last == null || "waitFor" !in last) {
        steps += buildJsonObject { put("waitFor", buildJsonObject { put("screen", fp) }) }
      }
    }
  }

  private fun updateFingerprint(hierarchy: JsonObject?) {
    val fp = fingerprintOf(hierarchy)
    if (!fp.isNullOrEmpty()) lastFingerprint = fp
  }

  private fun beginPendingScroll(hierarchy: JsonObject?) {
    if (pendingScrollStartIndex == null) {
      pendingScrollStartIndex = steps.size
      preScrollLabels = hierarchy?.let { ScenarioPhoneSteps.texts(it).toSet() } ?: emptySet()
    }
  }

  private fun clearPendingScroll() {
    pendingScrollStartIndex = null
    preScrollLabels = null
  }

  private fun maybeCollapseScrollTo(tapValue: JsonElement) {
    val startIdx = pendingScrollStartIndex ?: return
    val beforeLabels = preScrollLabels.orEmpty()
    clearPendingScroll()

    val label =
      when (tapValue) {
        is JsonPrimitive -> tapValue.contentOrNull
        is JsonObject ->
          (tapValue["text"] as? JsonPrimitive)?.contentOrNull
            ?: (tapValue["desc"] as? JsonPrimitive)?.contentOrNull
        else -> null
      }
    val resourceId =
      (tapValue as? JsonObject)?.get("resourceId")?.let { (it as? JsonPrimitive)?.contentOrNull }

    // If the tapped label wasn't visible before scrolling, collapse the scroll/swipe run into
    // scrollTo.
    if (label != null && label !in beforeLabels && startIdx <= steps.size) {
      while (steps.size > startIdx) steps.removeAt(steps.lastIndex)
      steps += buildJsonObject { put("scrollTo", label) }
    } else if (resourceId != null && startIdx < steps.size && beforeLabels.isNotEmpty()) {
      // Only collapse by resourceId if the run was exclusively scroll/swipe steps.
      val allScrolls =
        (startIdx until steps.size).all { "swipe" in steps[it] || "scroll" in steps[it] }
      if (allScrolls) {
        while (steps.size > startIdx) steps.removeAt(steps.lastIndex)
        steps += buildJsonObject {
          put("scrollTo", buildJsonObject { put("resourceId", resourceId) })
        }
      }
    }
  }

  private fun resolveTapCommand(command: JsonObject, hierarchy: JsonObject?): JsonElement {
    // Already uses a selector? Keep it cleanly.
    val selectorKeys =
      setOf(
        "text",
        "desc",
        "textContains",
        "descContains",
        "resourceId",
        "cls",
        "clickable",
        "index",
      )
    val existing = command.filterKeys { it in selectorKeys }
    if (existing.isNotEmpty()) {
      if (existing.size == 1 && "text" in existing) {
        return existing.getValue("text")
      }
      return JsonObject(existing)
    }
    val x = (command["x"] as? JsonPrimitive)?.pixel()
    val y = (command["y"] as? JsonPrimitive)?.pixel()
    if (x != null && y != null) {
      return resolveTapPoint(x, y, hierarchy)
    }
    return stripMeta(command)
  }

  private fun resolveTapPoint(x: Int, y: Int, hierarchy: JsonObject?): JsonElement {
    if (hierarchy != null) {
      val selector = selectorForPoint(hierarchy, x, y)
      if (selector != null) return selector
    }
    // Fall back to live `nodeAt` if hierarchy wasn't available.
    val nodeReply =
      query?.invoke(
        buildJsonObject {
          put("cmd", "nodeAt")
          put("x", x)
          put("y", y)
        },
      )
    val node = nodeReply?.get("node") as? JsonObject
    if (node != null) {
      val id = cleanResourceId((node["resourceId"] as? JsonPrimitive)?.contentOrNull)
      if (id != null) return buildJsonObject { put("resourceId", id) }
      val text = (node["text"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
      if (text != null) return JsonPrimitive(text)
      val desc = (node["desc"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
      if (desc != null) return buildJsonObject { put("desc", desc) }
    }
    return buildJsonObject {
      put("x", x)
      put("y", y)
    }
  }

  private fun queryHierarchy(): JsonObject? {
    val reply = query?.invoke(buildJsonObject { put("cmd", "hierarchy") }) ?: return null
    return (reply["result"] as? JsonObject) ?: reply
  }

  private fun fingerprintOf(hierarchy: JsonObject?): String? {
    if (hierarchy != null) {
      val fp = ScenarioPhoneSteps.screenFingerprint(hierarchy)
      if (fp.isNotEmpty()) return fp
    }
    val infoReply = query?.invoke(buildJsonObject { put("cmd", "info") }) ?: return null
    val info = (infoReply["result"] as? JsonObject) ?: infoReply
    return (info["screenFingerprint"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
  }

  private fun stripMeta(command: JsonObject): JsonObject =
    JsonObject(command.filterKeys { it != "cmd" && it != "id" && it != "device" })

  companion object {
    private const val TAP_SLOP_PX = 24.0

    private val IGNORED_COMMANDS =
      setOf(
        "ping",
        "info",
        "hierarchy",
        "composition",
        "theme",
        "data",
        "nodeAt",
        "find",
        "screenshot",
        "screenrecord",
        "displays",
        "logcat",
        "wait",
        "resize",
        "audio",
      )

    private val DEVICE_SHORTHAND_COMMANDS =
      setOf(
        "permissions",
        "network",
        "location",
        "clock",
        "battery",
        "weather",
        "ambient",
        "broadcast",
        "notification",
        "bluetooth",
        "usb",
        "auth",
        "playServices",
        "firebase",
        "health",
        "accel",
        "watchface",
        "screen",
        "tiles",
      )

    /**
     * Resolves a screen coordinate `(x, y)` in a `hierarchy` JSON reply to the best selector:
     * `resourceId` -> `text` -> `desc` (walking up ancestors if the deepest hit node is an
     * unlabeled child), adding `index` when multiple nodes match the same selector.
     */
    fun selectorForPoint(hierarchy: JsonObject, x: Int, y: Int): JsonElement? {
      val windows =
        (hierarchy["windows"] as? JsonArray) ?: (hierarchy["nodes"] as? JsonArray) ?: return null
      val allNodes = mutableListOf<JsonObject>()
      for (w in windows) if (w is JsonObject) collectAll(w, allNodes)

      // Walk windows top-most first (windows list is top-most last).
      var hitChain: List<JsonObject>? = null
      for (i in windows.indices.reversed()) {
        val win = windows[i] as? JsonObject ?: continue
        val chain = findHitChain(win, x, y)
        if (chain != null) {
          hitChain = chain
          break
        }
      }
      if (hitChain == null) return null

      // Prefer the deepest node with an identifier, walking up ancestors if unlabeled.
      for (node in hitChain.asReversed()) {
        val id = cleanResourceId((node["resourceId"] as? JsonPrimitive)?.contentOrNull)
        if (id != null) {
          val matches = allNodes.filter {
            cleanResourceId((it["resourceId"] as? JsonPrimitive)?.contentOrNull) == id
          }
          val idx = matches.indexOfFirst { it === node }
          return if (matches.size <= 1 || idx <= 0) {
            buildJsonObject { put("resourceId", id) }
          } else {
            buildJsonObject {
              put("resourceId", id)
              put("index", idx)
            }
          }
        }

        val text = (node["text"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        if (text != null) {
          val matches = allNodes.filter { (it["text"] as? JsonPrimitive)?.contentOrNull == text }
          val idx = matches.indexOfFirst { it === node }
          return if (matches.size <= 1) {
            JsonPrimitive(text)
          } else {
            buildJsonObject {
              put("text", text)
              put("index", idx.coerceAtLeast(0))
            }
          }
        }

        val desc = (node["desc"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        if (desc != null) {
          val matches = allNodes.filter { (it["desc"] as? JsonPrimitive)?.contentOrNull == desc }
          val idx = matches.indexOfFirst { it === node }
          return if (matches.size <= 1) {
            buildJsonObject { put("desc", desc) }
          } else {
            buildJsonObject {
              put("desc", desc)
              put("index", idx.coerceAtLeast(0))
            }
          }
        }
      }
      return null
    }

    private fun cleanResourceId(raw: String?): String? {
      if (raw.isNullOrBlank()) return null
      val sep = raw.indexOf(":id/")
      return if (sep >= 0) raw.substring(sep + 4).takeIf { it.isNotBlank() } else raw
    }

    private fun collectAll(node: JsonObject, into: MutableList<JsonObject>) {
      into += node
      val children = node["children"] as? JsonArray ?: return
      for (child in children) if (child is JsonObject) collectAll(child, into)
    }

    private fun findHitChain(node: JsonObject, x: Int, y: Int): List<JsonObject>? {
      val bounds = node["bounds"] as? JsonArray ?: return null
      if (bounds.size != 4) return null
      val left = (bounds[0] as? JsonPrimitive)?.intOrNull ?: return null
      val top = (bounds[1] as? JsonPrimitive)?.intOrNull ?: return null
      val right = (bounds[2] as? JsonPrimitive)?.intOrNull ?: return null
      val bottom = (bounds[3] as? JsonPrimitive)?.intOrNull ?: return null
      if (x < left || x >= right || y < top || y >= bottom) return null

      val children = node["children"] as? JsonArray
      if (children != null) {
        for (i in children.indices.reversed()) {
          val child = children[i] as? JsonObject ?: continue
          val sub = findHitChain(child, x, y)
          if (sub != null) return listOf(node) + sub
        }
      }
      return listOf(node)
    }
  }
}
