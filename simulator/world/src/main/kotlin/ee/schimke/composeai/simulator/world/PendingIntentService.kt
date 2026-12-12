package ee.schimke.composeai.simulator.world

import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The device's `PendingIntent`s: what `system_server` keeps as `PendingIntentRecord`s, here records
 * the world owns, so a `PendingIntent` outlives the process that made it
 * (`docs/design/SIMULATOR_SYSUI_WORLD.md`, `docs/schema/sim-sysui.schema.json`).
 *
 * A record is its creator's package, its kind (`activity`, `broadcast`, `service`,
 * `foregroundService`), its request code, its flags and its intents in `android-values/1`. The app
 * that made a `PendingIntent` records it ([RECORD]) when it hands it to the world (a notification's
 * intents) and cancels the record when it cancels the `PendingIntent` ([CANCEL]). A record matching
 * an existing one by `(package, kind, requestCode, Intent.filterEquals)` is that record, with its
 * intents and flags replaced: the creator's own `PendingIntent.get*` has already applied
 * `FLAG_UPDATE_CURRENT` / `FLAG_CANCEL_CURRENT` to them.
 *
 * Anyone sends one ([SEND]): the world consumes a `FLAG_ONE_SHOT` record and asks the creator to
 * run it ([RUN]), the process that recorded it while it lives, else the app, which the hub starts
 * first when it is installed but not running (`--apps`). The creator makes the `PendingIntent`
 * again from the record if it has to, fills in the sender's intent as `Intent.fillIn` does (not
 * into an immutable one) and sends it as itself.
 */
public class PendingIntentService : WorldOps {

  /** One `PendingIntent` the world holds. */
  public class Record
  internal constructor(
    public val id: Long,
    public val pkg: String,
    public val kind: String,
    public val requestCode: Int,
    /** The creator's flags, as `PendingIntent.get*` took them. */
    public val flags: Int,
    /** Its intents, `android-values/1`; an activity's may be several (`getActivities`). */
    public val intents: JsonArray,
    /** The process that recorded it, while it lives: null once it left the device. */
    internal val from: String?,
  ) {
    internal val matchKey: List<Any?>
      get() = listOf(pkg, kind, requestCode, filterKey(intents.last() as JsonObject))

    internal fun toJson(): JsonObject = buildJsonObject {
      put("id", id)
      put("package", pkg)
      put("kind", kind)
      put("requestCode", requestCode)
      put("flags", flags)
      put("intents", intents)
    }
  }

  override val ops: Set<String> = setOf(RECORD, CANCEL, SEND)

  private val lock = Any()
  private val records = LinkedHashMap<Long, Record>()
  private var nextId = 1L
  @Volatile private var world: World? = null

  override fun onAttach(world: World) {
    this.world = world
  }

  /** The record [id] names, or null once it is cancelled or a one-shot one was sent. */
  public fun record(id: Long): Record? = synchronized(lock) { records[id] }

  override fun onRequest(op: String, body: JsonObject, call: WorldCall): JsonObject =
    when (op) {
      RECORD -> record(body, call)
      CANCEL -> cancel(body, call)
      SEND ->
        send(
          body.long("id") ?: throw BusError.badRequest("a send names its record"),
          body.int("code") ?: 0,
          body["fillIn"] as? JsonObject,
          body.string("permission"),
        )
      else -> throw BusError.noOp("no op $op")
    }

  private fun record(body: JsonObject, call: WorldCall): JsonObject {
    val pkg = body.string("package") ?: throw BusError.badRequest("a record names its package")
    val kind = body.string("kind")
    if (kind !in KINDS) throw BusError.badRequest("no kind $kind")
    val intents =
      (body["intents"] as? JsonArray)?.takeIf { it.isNotEmpty() && it.all { i -> i is JsonObject } }
        ?: throw BusError.badRequest("a record carries its intents")
    if (call.pkg != null && call.pkg != pkg) {
      throw BusError.denied("${call.pkg} cannot record $pkg's PendingIntents")
    }
    val requestCode = body.int("requestCode") ?: 0
    val flags = body.int("flags") ?: 0
    val id =
      synchronized(lock) {
        val key = listOf(pkg, kind, requestCode, filterKey(intents.last() as JsonObject))
        val id = records.values.firstOrNull { it.matchKey == key }?.id ?: nextId++
        records[id] = Record(id, pkg, kind!!, requestCode, flags, intents, call.from)
        id
      }
    return buildJsonObject { put("id", id) }
  }

  private fun cancel(body: JsonObject, call: WorldCall): JsonObject {
    val id = body.long("id") ?: throw BusError.badRequest("a cancel names its record")
    synchronized(lock) {
      val record = records[id] ?: return EMPTY
      if (call.pkg != null && call.pkg != record.pkg) {
        throw BusError.denied("${call.pkg} cannot cancel ${record.pkg}'s PendingIntents")
      }
      records.remove(id)
    }
    return EMPTY
  }

  /**
   * Sends record [id] with result [code], filling in [fillIn] (`android-values/1`), a broadcast
   * only to receivers holding [permission]: the creator runs it and says what it `started`, or
   * `{"canceled": true}` when there is no such record.
   */
  public fun send(id: Long, code: Int, fillIn: JsonObject?, permission: String?): JsonObject {
    val record =
      synchronized(lock) {
        val record = records[id] ?: return buildJsonObject { put("canceled", true) }
        // Consumed at once, so two sends racing each other run it once.
        if (record.flags and FLAG_ONE_SHOT != 0) records.remove(id)
        record
      }
    val world = world ?: throw BusError.gone("not on the bus")
    val to = record.from ?: record.pkg
    val body = buildJsonObject {
      put("record", record.toJson())
      put("code", code)
      if (fillIn != null) put("fillIn", fillIn)
      if (permission != null) put("permission", permission)
    }
    return try {
      world.request(to, RUN, body).get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    } catch (e: ExecutionException) {
      throw BusError.of(e)
    } catch (e: TimeoutException) {
      throw BusError.timedOut("$to did not run PendingIntent $id")
    }
  }

  /** [address] left: its records stay, as a device's outlive their process, run by its app now. */
  override fun onGone(address: String) {
    synchronized(lock) {
      for ((id, record) in records.entries.toList()) {
        if (record.from == address) {
          records[id] =
            Record(
              id,
              record.pkg,
              record.kind,
              record.requestCode,
              record.flags,
              record.intents,
              null,
            )
        }
      }
    }
  }

  public companion object {
    public const val RECORD: String = "pendingIntentRecord"
    public const val CANCEL: String = "pendingIntentCancel"
    public const val SEND: String = "pendingIntentSend"

    /** World → creator: run a record as the app's own `PendingIntent`. */
    public const val RUN: String = "pendingIntentRun"

    public val KINDS: Set<String> = setOf("activity", "broadcast", "service", "foregroundService")

    /** `PendingIntent.FLAG_ONE_SHOT`. */
    public const val FLAG_ONE_SHOT: Int = 1 shl 30

    /**
     * How long a run waits for its creator: long enough for the hub to start an app installed but
     * not running (`DeviceBus.START_TIMEOUT_S`).
     */
    private const val RUN_TIMEOUT_SECONDS = 200L

    private val EMPTY = JsonObject(emptyMap())

    /**
     * What `Intent.filterEquals` compares: action, data, type, identifier, package, component and
     * categories, not extras or flags.
     */
    internal fun filterKey(intent: JsonObject): List<JsonElement?> =
      listOf("action", "data", "type", "identifier", "package", "component").map {
        intent[it]?.takeIf { v -> v !is JsonNull }
      } +
        listOf(
          (intent["categories"] as? JsonArray)
            ?.map { it.toString() }
            ?.toSet()
            ?.let { JsonPrimitive(it.sorted().joinToString("\u0000")) },
        )

    private fun JsonObject.string(name: String): String? =
      (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun JsonObject.long(name: String): Long? = (this[name] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.int(name: String): Int? = (this[name] as? JsonPrimitive)?.intOrNull
  }
}
