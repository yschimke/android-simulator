package ee.schimke.composeai.simulator.world

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The device's notifications: what `NotificationManagerService` keeps in `system_server`, here the
 * one list every app on the device posts to, so a shade drawn in any app's process can list them
 * all (`docs/design/SIMULATOR_SYSUI_WORLD.md`). It answers the app → world ops of `sim-sysui/1`
 * (`docs/schema/sim-sysui.schema.json`): [POST], [REMOVE] and [LIST], and [INTERACT], which takes a
 * person's tap, action, reply or dismissal in one app's shade to the notification's owner. After
 * each change it broadcasts [CHANGED], for each app's shade to list the device's notifications
 * again.
 *
 * A notification is named by its `package` and its key within the app (`<id>` or `<tag>:<id>`, as
 * the `notification` command names it). The app decides whether a device shows it (`shown`); the
 * world keeps it either way, as `NotificationManagerService` keeps a blocked channel's posts.
 *
 * Until `PendingIntent`s are records the world owns, a notification's intents die with the process
 * that made them, so a process that leaves the bus takes its notifications with it ([onGone]).
 */
public class NotificationService : WorldOps {

  /** One posted notification: the post's body, and the process that posted it. */
  public class Posted
  internal constructor(
    /** The app or process that posted it, by bus address. */
    public val from: String,
    /** The post as `notificationPost` carried it. */
    public val body: JsonObject,
    /** The order it was first posted in: a tie-break for the shade's order. */
    internal val seq: Long,
  ) {
    public val pkg: String
      get() = body.string("package")!!

    public val key: String
      get() = body.string("key")!!

    public val shown: Boolean
      get() = body.flag("shown")

    public val headsUp: Boolean
      get() = body.flag("headsUp")

    public val postTime: Long
      get() = (body["postTime"] as? JsonPrimitive)?.longOrNull ?: 0

    /** A group's summary, which the shade does not list (it lists the group's children). */
    public val groupSummary: Boolean
      get() = body.flag("groupSummary")
  }

  override val ops: Set<String> = setOf(POST, REMOVE, LIST, INTERACT)

  private val lock = Any()
  private val posted = LinkedHashMap<Pair<String, String>, Posted>()
  private var seq = 0L
  private val listeners = CopyOnWriteArrayList<Runnable>()
  @Volatile private var world: World? = null

  override fun onAttach(world: World) {
    this.world = world
  }

  /** Runs [listener] after each change to the list, on the thread that made it. */
  public fun onChange(listener: Runnable) {
    listeners += listener
  }

  /**
   * The device's notifications in the shade's order: interrupting (heads-up) ones first, then the
   * newest first; a group's children, not its summary. Hidden ones are listed too, with `shown`
   * false, as the `notification` command lists them.
   */
  public fun notifications(): List<Posted> =
    synchronized(lock) { posted.values.toList() }
      .filter { !it.groupSummary }
      .sortedWith(
        compareByDescending<Posted> { it.headsUp }
          .thenByDescending { it.postTime }
          .thenByDescending { it.seq },
      )

  override fun onRequest(op: String, body: JsonObject, call: WorldCall): JsonObject =
    when (op) {
      POST -> post(body, call)
      REMOVE -> remove(body, call)
      LIST -> list(body, call)
      INTERACT -> interact(body)
      else -> World.busError("no op $op")
    }

  private fun post(body: JsonObject, call: WorldCall): JsonObject {
    val pkg = body.string("package") ?: return World.busError("a post names its package")
    val key = body.string("key") ?: return World.busError("a post names its key")
    if (body["shown"] !is JsonPrimitive) return World.busError("a post says whether it is shown")
    refuseOthers(pkg, call)?.let {
      return it
    }
    synchronized(lock) {
      val before = posted[pkg to key]
      posted[pkg to key] = Posted(call.from, body, before?.seq ?: seq++)
    }
    changed()
    return EMPTY
  }

  private fun remove(body: JsonObject, call: WorldCall): JsonObject {
    val pkg = body.string("package") ?: return World.busError("a removal names its package")
    val key = body.string("key") ?: return World.busError("a removal names its key")
    refuseOthers(pkg, call)?.let {
      return it
    }
    // Removing what is not there is not an error: the app's cancel raced the process's own exit.
    val removed = synchronized(lock) { posted.remove(pkg to key) } != null
    if (removed) changed()
    return EMPTY
  }

  /**
   * An app posts and removes its own notifications only, as `NotificationManagerService` checks the
   * caller's package: null when [call] may act for [pkg].
   */
  private fun refuseOthers(pkg: String, call: WorldCall): JsonObject? =
    if (call.pkg != null && call.pkg != pkg) {
      World.busError("${call.pkg} cannot post or remove $pkg's notifications")
    } else {
      null
    }

  private fun list(body: JsonObject, call: WorldCall): JsonObject {
    val views = body.flag("views")
    val full = body.flag("full")
    // A shade that draws its own app's notifications itself asks for the others' only.
    val others = body.flag("others") && call.pkg != null
    return buildJsonObject {
      put(
        "notifications",
        buildJsonArray {
          for (item in notifications()) {
            if (others && item.pkg == call.pkg) continue
            add(if (full) item.body else summary(item, views))
          }
        },
      )
    }
  }

  private fun summary(item: Posted, views: Boolean): JsonObject = buildJsonObject {
    for (field in SUMMARY) item.body[field]?.let { put(field, it) }
    if (views) item.body["views"]?.let { put("views", it) }
  }

  /**
   * A person's tap, action, reply or dismissal of a notification, in the shade of whichever app is
   * on screen: sent on to the process that posted it, as the op [OWNER_OPS] names, and its answer
   * returned. Its `PendingIntent`s live there until they are records the world holds (the design's
   * step 3b), so only the owner can send them.
   */
  private fun interact(body: JsonObject): JsonObject {
    val pkg = body.string("package") ?: return World.busError("an interaction names its package")
    val key = body.string("key") ?: return World.busError("an interaction names its key")
    val kind = body.string("interaction")
    val op = OWNER_OPS[kind] ?: return World.busError("no interaction $kind")
    val owner =
      synchronized(lock) { posted[pkg to key] }?.from
        ?: return World.busError("no notification $key of $pkg")
    val world = world ?: return World.busError("not on the bus")
    val forwarded = buildJsonObject {
      put("key", key)
      (body["action"] as? JsonPrimitive)?.intOrNull?.let { put("action", it) }
      body.string("text")?.let { put("text", it) }
      body.string("choice")?.let { put("choice", it) }
      if (body.flag("clearAll")) put("clearAll", true)
    }
    return try {
      world.request(owner, op, forwarded).get(OWNER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    } catch (e: ExecutionException) {
      World.busError("$owner: ${e.cause?.message ?: e}")
    } catch (e: TimeoutException) {
      World.busError("$owner did not answer $op")
    }
  }

  override fun onGone(address: String) {
    val removed = synchronized(lock) { posted.values.removeIf { it.from == address } }
    if (removed) changed()
  }

  private fun changed() {
    world?.broadcast(CHANGED, EMPTY)
    for (listener in listeners) listener.run()
  }

  public companion object {
    public const val POST: String = "notificationPost"
    public const val REMOVE: String = "notificationRemove"
    public const val LIST: String = "notificationList"
    public const val INTERACT: String = "notificationInteract"

    /** The broadcast after each change to the list: each shade lists the notifications again. */
    public const val CHANGED: String = "notificationsChanged"

    /** The world → owner op of each [INTERACT] `interaction`. */
    public val OWNER_OPS: Map<String, String> =
      mapOf(
        "tap" to "notificationTap",
        "action" to "notificationAction",
        "reply" to "notificationReply",
        "dismiss" to "notificationDismiss",
      )

    private const val OWNER_TIMEOUT_SECONDS = 30L

    /** What a [LIST] reply says of each notification (the schema's `summary`). */
    private val SUMMARY = listOf("package", "key", "title", "text", "shown", "headsUp", "postTime")

    private val EMPTY = JsonObject(emptyMap())

    private fun JsonObject.string(name: String): String? =
      (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun JsonObject.flag(name: String): Boolean =
      (this[name] as? JsonPrimitive)?.booleanOrNull ?: false
  }
}
