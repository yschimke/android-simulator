package ee.schimke.composeai.simulator.world

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The device's battery, networks and wall clock: what `BatteryService`, `ConnectivityService` and
 * `AlarmManagerService`'s clock keep in `system_server`, here one state that every app on the
 * device reads, so two apps cannot show two batteries (`docs/design/SIMULATOR_SYSUI_WORLD.md`). It
 * answers the device-state ops of `sim-sysui/1` (`docs/schema/sim-sysui.schema.json`): [GET], the
 * whole state, and [SET], a part an app changed (a `battery`, `network` or `clock` command to it,
 * its quick settings, a setting it wrote). After each [SET] it broadcasts [CHANGED] with the parts
 * set, in the order it took them; every app, the one that set them too, makes its own state the
 * device's, sending the system broadcasts a device would (`ACTION_BATTERY_CHANGED`,
 * `CONNECTIVITY_ACTION`, `ACTION_TIME_CHANGED`, …). Each app then sends `TIME_TICK` as its clock
 * enters a new minute, which is now the device's minute.
 *
 * Each set is the state's next [VERSION], which [GET] and [CHANGED] carry: a reply and a broadcast
 * travel separately, so an app joining the device may hear a later change before the state it asked
 * for, and keeps the later one.
 *
 * The world does not interpret a part: the app's simulator owns what a field means, and the schema
 * names the fields. A part is replaced whole.
 */
public class DeviceStateService : WorldOps {

  override val ops: Set<String> = setOf(GET, SET)

  private val lock = Any()
  private val parts = LinkedHashMap<String, JsonObject>()
  private var version = 0L
  @Volatile private var world: World? = null

  override fun onAttach(world: World) {
    this.world = world
  }

  /** The device's [part] (`battery`, `network` or `clock`), or null before an app set it. */
  public fun part(part: String): JsonObject? = synchronized(lock) { parts[part] }

  override fun onRequest(op: String, body: JsonObject, call: WorldCall): JsonObject =
    when (op) {
      GET ->
        synchronized(lock) {
          JsonObject(LinkedHashMap(parts) + (VERSION to JsonPrimitive(version)))
        }
      SET -> set(body, call)
      else -> throw BusError.noOp("no op $op")
    }

  private fun set(body: JsonObject, call: WorldCall): JsonObject {
    if (body.isEmpty()) throw BusError.badRequest("a set names a part: ${PARTS.joinToString()}")
    for ((name, value) in body) {
      if (name !in PARTS) throw BusError.badRequest("no device state part $name")
      if (value !is JsonObject) throw BusError.badRequest("$name is an object")
    }
    // Under the lock, so the broadcasts go out in the order the parts were taken.
    synchronized(lock) {
      for ((name, value) in body) parts[name] = value as JsonObject
      version++
      world?.broadcast(
        CHANGED,
        buildJsonObject {
          for ((name, value) in body) put(name, value)
          put("by", call.from)
          put(VERSION, version)
        },
      )
    }
    return EMPTY
  }

  public companion object {
    public const val GET: String = "deviceState"
    public const val SET: String = "deviceStateSet"
    public const val CHANGED: String = "deviceStateChanged"

    public const val BATTERY: String = "battery"
    public const val NETWORK: String = "network"
    public const val CLOCK: String = "clock"
    public const val VERSION: String = "version"
    public val PARTS: Set<String> = setOf(BATTERY, NETWORK, CLOCK)

    private val EMPTY = JsonObject(emptyMap())
  }
}
