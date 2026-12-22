package ee.schimke.composeai.simulator.service

import ee.schimke.composeai.simulator.scenario.BROWSER_NONE
import ee.schimke.composeai.simulator.scenario.ScenarioRunner
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Runs a scenario, `android-simulator --scenario`'s format and its runner ([ScenarioRunner]),
 * against a live hosted session: `POST …/sessions/{id}/scenario`.
 *
 * The runner is the CLI's, so a scenario written for the CLI runs here, but what it may do is the
 * caller's, not the host's:
 * - **Every command it sends** goes through [runCommand], checked by [SimulatorControlPolicy] at
 *   the session's tier, as if the caller had sent it: a viewer's scenario taps, types, waits and
 *   reads; the operator's may also set device state. Anything the policy does not name (a shell,
 *   files, a peer) is refused, and that step fails.
 * - **Nothing reads this host's files:** an `include` of a file and a `state` path are refused when
 *   the document is parsed ([ScenarioRunner.parseScenario] with `files = false`), only its own
 *   `groups` are expanded, and `launch` and `matrix` (which start simulators) are refused.
 * - **Snapshots** come from the session's own frames, written to a private directory and returned
 *   in the reply; the simulator is never asked to write a file.
 * - **Bounded:** [MAX_BYTES], [MAX_STEPS], [MAX_SNAPSHOTS], [MAX_SLEEP_MS] a step and
 *   [MAX_RUN_MILLIS] a run, never past the session's own lifetime; one run at a time per session.
 */
internal object SimulatorScenarios {
  const val MAX_BYTES = 64 * 1024
  const val MAX_STEPS = 200
  const val MAX_SNAPSHOTS = 16
  const val MAX_SLEEP_MS = 10_000L
  const val MAX_RUN_MILLIS = 5 * 60_000L
  private const val MAX_EVENTS = 2_000

  /** Where an event too old to keep was, in a run's event list. */
  private val EVICTED = JsonObject(mapOf("event" to JsonPrimitive("evicted")))

  /** Steps that drive something beside the simulator: a host process, or the host's browser. */
  private val REFUSED_STEPS = setOf("peer", "browser")

  class Invalid(message: String) : Exception(message)

  /** The scenario in [text] (JSON or YAML), or [Invalid] saying why this service won't run it. */
  fun parse(text: String): ScenarioRunner.ScenarioSpec {
    if (text.length > MAX_BYTES) throw Invalid("a scenario is at most ${MAX_BYTES / 1024} KB")
    val spec =
      try {
        ScenarioRunner.parseScenario(text, files = false, maxSteps = MAX_STEPS)
      } catch (e: Exception) {
        throw Invalid(e.message ?: "not a scenario")
      }
    if (spec.launch != null) throw Invalid("launch starts simulators; a session's are running")
    if (spec.matrix != null) throw Invalid("matrix starts simulators; a session's are running")
    if (spec.steps.size > MAX_STEPS) throw Invalid("a scenario has at most $MAX_STEPS steps")
    for ((i, step) in spec.steps.withIndex()) {
      val where = "step ${i + 1}"
      REFUSED_STEPS.firstOrNull { it in step }
        ?.let {
          throw Invalid("$where: \"$it\" drives something on the host, which this service does not")
        }
      val sleep =
        when (val s = step["sleep"]) {
          is JsonPrimitive -> s.longOrNull
          is JsonObject -> (s["ms"] as? JsonPrimitive)?.longOrNull
          else -> null
        } ?: 0
      val wall = ((step["wait"] as? JsonObject)?.get("wallMs") as? JsonPrimitive)?.longOrNull ?: 0
      if (sleep + wall !in 0..MAX_SLEEP_MS) {
        throw Invalid("$where: sleeps at most ${MAX_SLEEP_MS}ms")
      }
    }
    return spec
  }

  /**
   * Runs [spec] against [session], at the session's tier; the report, as `report.json` has it but
   * with no paths, and each snapshot's PNG, base64.
   */
  fun run(
    simulator: ServeSimulator,
    session: SimulatorSessions.Session,
    spec: ScenarioRunner.ScenarioSpec,
    actor: SimulatorActor? = null,
    clock: () -> Long = System::currentTimeMillis,
  ): JsonObject {
    val dir = Files.createTempDirectory("sim-scenario").toFile()
    val deadline = minOf(clock() + MAX_RUN_MILLIS, session.deadlineMillis)
    try {
      val report =
        SessionTransport(simulator, session, dir, deadline, clock, actor).use { transport ->
          ScenarioRunner.execute(
            spec = spec,
            reportDir = dir,
            transport = transport,
            expectedDevices = session.devices.size,
            browserMode = BROWSER_NONE,
            remainingMillis = { deadline - clock() },
          )
        }
      val json = report.toJson()
      val snapshots =
        report.snapshots.values.associate { snap ->
          snap.name to JsonPrimitive(Base64.getEncoder().encodeToString(snap.file.readBytes()))
        }
      return JsonObject(
        mapOf(
          "report" to JsonObject(json + ("snapshots" to withoutPaths(json["snapshots"]))),
          "snapshots" to JsonObject(snapshots),
        ),
      )
    } finally {
      dir.deleteRecursively()
    }
  }

  private fun withoutPaths(snapshots: JsonElement?): JsonElement =
    JsonArray(
      (snapshots as? JsonArray).orEmpty().map { s ->
        (s as? JsonObject)?.let { JsonObject(it - "path") } ?: s
      },
    )

  /**
   * The runner's way to the session: [runCommand] for every command, the session's frames for
   * screenshots, and its events since the run began.
   */
  private class SessionTransport(
    private val simulator: ServeSimulator,
    private val session: SimulatorSessions.Session,
    private val dir: File,
    private val deadline: Long,
    private val clock: () -> Long,
    private val actor: SimulatorActor?,
  ) : ScenarioRunner.Transport {
    private val events = ArrayDeque<JsonObject>()
    /** Events dropped from the front of [events], to keep it at [MAX_EVENTS]. */
    private var evicted = 0
    private var shots = 0
    // What the session's socket would show its tier, and nothing more: a viewer's scenario could
    // otherwise print an event it may not see into an expectation's `actual`.
    // Nor what happens once an agent whose run it is may no longer look.
    private val listener: (SimulatorDevice, JsonObject) -> Unit = { device, event ->
      SimulatorControlPolicy.event(event, session.tier, simulator.sessions.runtime.hostRoots())
        ?.takeUnless { session.sharing.revoked(actor) }
        ?.let { shown ->
          synchronized(events) {
            events.addLast(JsonObject(shown + ("device" to JsonPrimitive(device.id))))
            while (events.size > MAX_EVENTS) {
              events.removeFirst()
              evicted++
            }
          }
        }
    }

    init {
      session.listeners += listener
    }

    override fun awaitReady(expectedDevices: Int, timeoutMs: Long) {
      val until = minOf(clock() + timeoutMs, deadline)
      while (!simulator.sessions.wake(session)) {
        if (session.stage.ended) error("the session is ${session.stage.id}")
        if (clock() > until) error("the session did not come back in time")
        Thread.sleep(200)
      }
    }

    override fun send(command: JsonObject, timeoutMs: Long): JsonObject {
      if (clock() > deadline) return failed("the scenario ran out of time")
      val cmd = (command["cmd"] as? JsonPrimitive)?.contentOrNull
      if (session.sharing.revoked(actor)) return failed(SimulatorSharing.REVOKED)
      if (cmd == "screenshot") return screenshot(command)
      return try {
        runCommand(simulator, session, command, actor)
      } catch (e: Exception) {
        failed(
          (SimulatorControlPolicy.redact(
              JsonPrimitive(e.message ?: "$e"),
              simulator.sessions.runtime.hostRoots(),
            ) as JsonPrimitive)
            .content,
        )
      }
    }

    /** The session's frame, written where the runner asked if that is in this run's directory. */
    private fun screenshot(command: JsonObject): JsonObject {
      if (++shots > MAX_SNAPSHOTS)
        return failed("a scenario takes at most $MAX_SNAPSHOTS snapshots")
      val path = (command["path"] as? JsonPrimitive)?.contentOrNull ?: return failed("no path")
      val out = File(path).canonicalFile
      if (out.parentFile != dir.canonicalFile) return failed("not this run's snapshot")
      val device =
        when (val d = command["device"]) {
          null -> session.devices.first()
          else ->
            (d as? JsonPrimitive)?.contentOrNull?.let(SimulatorDevice::of)?.takeIf {
              it in session.devices
            } ?: return failed("this session has no device $d")
        }
      if (!simulator.sessions.wake(session)) return failed("the session is ${session.stage.id}")
      command["vision"]?.let { vision ->
        return visionScreenshot(out, device, vision, command["radius"])
      }
      val frame =
        runCatching { simulator.sessions.frame(session, device, force = true) }.getOrNull()
          ?: return failed("the simulator returned no screenshot")
      if (session.sharing.revoked(actor)) return failed(SimulatorSharing.REVOKED)
      out.writeBytes(Base64.getDecoder().decode(frame.pngBase64))
      return shot(frame.widthPx, frame.heightPx, null)
    }

    /**
     * A `vision` screenshot: the simulator filters it, so it is its own command rather than the
     * frame a viewer is streamed, which never carries a filter.
     */
    private fun visionScreenshot(
      out: File,
      device: SimulatorDevice,
      vision: JsonElement,
      radius: JsonElement?,
    ): JsonObject {
      val result =
        try {
          simulator.sessions.visionShot(session, device, vision, radius)
        } catch (e: Exception) {
          return failed(
            (SimulatorControlPolicy.redact(
                JsonPrimitive(e.message ?: "$e"),
                simulator.sessions.runtime.hostRoots(),
              ) as JsonPrimitive)
              .content,
          )
        } ?: return failed("the simulator returned no screenshot")
      val data =
        (result["data"] as? JsonPrimitive)?.contentOrNull
          ?: (result["png"] as? JsonPrimitive)?.contentOrNull
          ?: return failed("the simulator returned no screenshot")
      if (session.sharing.revoked(actor)) return failed(SimulatorSharing.REVOKED)
      out.writeBytes(Base64.getDecoder().decode(data))
      fun int(key: String) = (result[key] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
      return shot(int("width"), int("height"), result["vision"])
    }

    private fun shot(width: Int, height: Int, vision: JsonElement?): JsonObject =
      JsonObject(
        mapOf(
          "ok" to JsonPrimitive(true),
          "result" to
            JsonObject(
              buildMap {
                put("width", JsonPrimitive(width))
                put("height", JsonPrimitive(height))
                if (vision != null) put("vision", vision)
              },
            ),
        ),
      )

    /**
     * Every event since the run began, by position: the runner keeps `events().size` as a cursor
     * and takes what is past it as new, so an evicted event keeps its place, as [EVICTED].
     */
    override fun events(): List<JsonObject> =
      synchronized(events) { List(evicted) { EVICTED } + events }

    override fun close() {
      session.listeners -= listener
    }

    private fun failed(why: String) =
      JsonObject(mapOf("ok" to JsonPrimitive(false), "error" to JsonPrimitive(why)))
  }
}
