package ee.schimke.composeai.simulator.world

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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
 * (`docs/schema/sim-sysui.schema.json`): [POST], [REMOVE] and [LIST], and [ACT], which takes a
 * person's tap, action, reply or dismissal in one app's shade to the app that posted the
 * notification. After each change it broadcasts [CHANGED], for each app's shade to list the
 * device's notifications again.
 *
 * A notification is named by its `package` and its key within the app (`<id>` or `<tag>:<id>`, as
 * the `notification` command names it). The app decides whether a device shows it (`shown`); the
 * world keeps it either way, as `NotificationManagerService` keeps a blocked channel's posts.
 *
 * A notification's intents are [PendingIntentService] records, so it outlives the process that
 * posted it, as on a device ([onGone]): a person's act on it then goes to the world, which sends
 * its records itself (starting the app). A foreground service's notification goes with its process,
 * as the service does.
 */
public class NotificationService(
  /** The device's `PendingIntent` records, which a notification's intents name. */
  private val pendingIntents: PendingIntentService,
) : WorldOps {

  /** One posted notification: the post's body, and the process that posted it. */
  public class Posted
  internal constructor(
    /** The app or process that posted it, by bus address: null once it left the device. */
    public val from: String?,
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

    /** The post as [LIST] gives it: with the process that posted it, while it lives. */
    internal fun listed(): JsonObject =
      if (from == null) body else JsonObject(body + ("process" to JsonPrimitive(from)))
  }

  override val ops: Set<String> = setOf(POST, REMOVE, LIST, ACT)

  private val lock = Any()
  private val posted = LinkedHashMap<Pair<String, String>, Posted>()
  private var seq = 0L
  private val listeners = CopyOnWriteArrayList<Runnable>()
  @Volatile private var world: World? = null

  override fun onAttach(world: World) {
    this.world = world
  }

  /**
   * Notifications another device shows here: a paired phone's, on its watch ([NotificationBridge]).
   */
  public interface Bridged {
    /** Each bridged post, as the other device's world listed it, with its `node`. */
    public fun posts(): List<JsonObject>

    /**
     * A person's act on one, done by the device [node] that bridged it: its answer. [body] is the
     * act as that device's own shade sends it, without `node`.
     */
    public fun act(node: String, body: JsonObject): JsonObject
  }

  /** The notifications bridged to this device, listed after its own, or null. */
  @Volatile public var bridged: Bridged? = null

  /** The bridged notifications changed: every shade lists the device's again. */
  public fun bridgedChanged() {
    changed()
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
      LIST -> list()
      ACT -> act(body)
      else -> throw BusError.noOp("no op $op")
    }

  private fun post(body: JsonObject, call: WorldCall): JsonObject {
    val pkg = body.string("package") ?: throw BusError.badRequest("a post names its package")
    val key = body.string("key") ?: throw BusError.badRequest("a post names its key")
    if (body["shown"] !is JsonPrimitive)
      throw BusError.badRequest("a post says whether it is shown")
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
    val pkg = body.string("package") ?: throw BusError.badRequest("a removal names its package")
    val key = body.string("key") ?: throw BusError.badRequest("a removal names its key")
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
      throw BusError.denied("${call.pkg} cannot post or remove $pkg's notifications")
    } else {
      null
    }

  /**
   * Each notification's whole post, in the shade's order: what a shade draws another app's from.
   */
  private fun list(): JsonObject {
    val bridged = this.bridged?.posts().orEmpty().filter { !it.flag("groupSummary") }
    // The shade's order over both: interrupting first, then newest; a stable sort keeps the
    // device's own order between equals.
    val all =
      (notifications().map { it.listed() } + bridged).sortedWith(
        compareByDescending<JsonObject> { it.flag("headsUp") }
          .thenByDescending { (it["postTime"] as? JsonPrimitive)?.longOrNull ?: 0 },
      )
    return buildJsonObject { put("notifications", buildJsonArray { all.forEach(::add) }) }
  }

  /**
   * A person's tap, action, reply or dismissal of a notification, in the shade of whichever app is
   * on screen: sent as it is to the process that posted it, which acts on it as its own shade does,
   * and its answer returned. Once that process has left, the world acts on it ([orphaned]).
   */
  internal fun act(body: JsonObject): JsonObject {
    val pkg = body.string("package") ?: throw BusError.badRequest("an act names its package")
    val key = body.string("key") ?: throw BusError.badRequest("an act names its key")
    val act = body.string("act")
    if (act !in ACTS) throw BusError.badRequest("no act $act")
    // Another device's notification, bridged here: that device does it.
    body.string("node")?.let { node ->
      val bridged =
        bridged ?: throw BusError.illegalState("no device $node bridges notifications here")
      return bridged.act(node, JsonObject(body - "node"))
    }
    val item =
      synchronized(lock) { posted[pkg to key] }
        ?: throw BusError.illegalState("no notification $key of $pkg")
    val owner = item.from ?: return orphaned(item, act!!, body)
    val world = world ?: throw BusError.gone("not on the bus")
    return try {
      world.request(owner, ACT, body).get(OWNER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    } catch (e: ExecutionException) {
      throw BusError.of(e)
    } catch (e: TimeoutException) {
      throw BusError.timedOut("$owner did not answer $ACT")
    }
  }

  /**
   * A person's [act] on [item], whose process has left: the world sends its records as `SystemUI`
   * sends a notification's intents, which starts the app if it has to. A tap sends the content
   * intent (and removes an auto-cancel one), an action its intent; a dismissal removes it and sends
   * its delete intent. A reply and a control's click need the app's own notification, which a new
   * process of it does not have: refused.
   */
  private fun orphaned(item: Posted, act: String, body: JsonObject): JsonObject {
    val post = item.body
    return when (act) {
      "tap" -> {
        val answer = sendRecord(post["contentIntent"], item) ?: return EMPTY
        if (item.body.flag("autoCancel")) drop(item)
        answer
      }
      "action" -> {
        val index = (body["action"] as? JsonPrimitive)?.intOrNull ?: -1
        // A paired watch's act names one of the actions it showed: the WearableExtender's.
        val list = if (body.flag("wearable")) "wearableActions" else "actions"
        val action =
          (post[list] as? JsonArray)?.getOrNull(index) as? JsonObject
            ?: throw BusError.badRequest("${item.key} has no action $index")
        sendRecord(action["intent"], item)
          ?: throw BusError.illegalState("action $index has no intent")
      }
      "dismiss" -> {
        if (post.flag("ongoing")) throw BusError.illegalState("${item.key} is ongoing")
        drop(item)
        sendRecord(post["deleteIntent"], item)
        EMPTY
      }
      else -> throw BusError.gone("${item.pkg} is not running to take a $act of ${item.key}")
    }
  }

  /** Sends the record [ref] names, for [item]: what it started, or null for no intent. */
  private fun sendRecord(ref: JsonElement?, item: Posted): JsonObject? {
    val id = ((ref as? JsonObject)?.get("id") as? JsonPrimitive)?.longOrNull ?: return null
    val answer = pendingIntents.send(id, 0, null, null)
    if ((answer["canceled"] as? JsonPrimitive)?.booleanOrNull == true) {
      throw BusError.illegalState("${item.pkg} cancelled ${item.key}'s PendingIntent")
    }
    return answer
  }

  private fun drop(item: Posted) {
    val removed = synchronized(lock) { posted.remove(item.pkg to item.key, item) }
    if (removed) changed()
  }

  /**
   * [address] left the device: its notifications stay, as a device's outlive their process, but for
   * a foreground service's, which goes with the service.
   */
  override fun onGone(address: String) {
    var changed = false
    synchronized(lock) {
      for ((name, item) in posted.entries.toList()) {
        if (item.from != address) continue
        changed = true
        if (item.body.flag("foregroundService")) posted.remove(name)
        else posted[name] = Posted(null, item.body, item.seq)
      }
    }
    if (changed) changed()
  }

  private fun changed() {
    world?.broadcast(CHANGED, EMPTY)
    for (listener in listeners) listener.run()
  }

  public companion object {
    public const val POST: String = "notificationPost"
    public const val REMOVE: String = "notificationRemove"
    public const val LIST: String = "notificationList"
    public const val ACT: String = "notificationAct"

    /** The broadcast after each change to the list: each shade lists the notifications again. */
    public const val CHANGED: String = "notificationsChanged"

    /** What a person does to a notification ([ACT]'s `act`). */
    public val ACTS: Set<String> = setOf("tap", "action", "reply", "dismiss", "click")

    private const val OWNER_TIMEOUT_SECONDS = 30L

    private val EMPTY = JsonObject(emptyMap())

    private fun JsonObject.string(name: String): String? =
      (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun JsonObject.flag(name: String): Boolean =
      (this[name] as? JsonPrimitive)?.booleanOrNull ?: false
  }
}
