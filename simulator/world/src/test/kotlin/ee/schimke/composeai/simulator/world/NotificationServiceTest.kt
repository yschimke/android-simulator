package ee.schimke.composeai.simulator.world

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.launch.DataLayerHub
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/**
 * [NotificationService] on the CLI's own [DataLayerHub]: the published `sim-sysui/1` transcript
 * replayed against it, then what the transcript does not show.
 */
val NotificationServiceTest by testSuite {
  testFixture { NotificationServiceFixture().apply { setUp() } } closeWith
    {
      tearDown()
    } asContextForEach
    {
      test("plays the transcripts world side") {
        // Each request to the world is sent as the transcript sends it; one the world sends on (an
        // act) arrives at the node the transcript names, with its body, and that node answers as
        // the
        // transcript does; each answer from the world is the transcript's.
        val entries = transcript()
        val waiting = HashMap<Long, CompletableFuture<JsonObject>>()
        val forwarded = HashMap<Long, JsonObject>()
        var replayed = 0
        for (entry in entries) {
          val frame = entry.getValue("frame").jsonObject
          val note = entry.getValue("note").jsonPrimitive.content
          val id = frame["id"]?.jsonPrimitive?.long
          val from = frame["from"]?.jsonPrimitive?.content
          val to = frame["to"]?.jsonPrimitive?.content
          val onTheWatch = note.startsWith("on a watch") || note.startsWith("on that watch")
          when (frame.getValue("type").jsonPrimitive.content) {
            "request" ->
              if (to == World.SYSTEM) {
                val node = node(from!!, onTheWatch)
                val op = frame.getValue("op").jsonPrimitive.content
                val body = frame.getValue("body").jsonObject
                waiting[id!!] = CompletableFuture.supplyAsync {
                  // An answer as the transcript writes it: its body, or its error.
                  runCatching { node.request(World.SYSTEM, op, body) }
                    .fold(
                      { buildJsonObject { put("body", it) } },
                      { buildJsonObject { put("error", (it as BusError).toJson()) } },
                    )
                }
              } else {
                val asked = node(to!!).nextRequest(frame.getValue("op").jsonPrimitive.content)
                assertEquals(frame.getValue("body"), asked.getValue("body"), note)
                forwarded[id!!] = asked
              }
            "reply" ->
              if (from == World.SYSTEM) {
                val answer = waiting.remove(id)!!.get(5, TimeUnit.SECONDS)
                assertEquals(
                  JsonObject(frame.filterKeys { it == "body" || it == "error" }),
                  answer,
                  note,
                )
                replayed++
              } else {
                val asked = forwarded.remove(id)!!
                val error = frame["error"]?.jsonObject
                if (error != null) node(from!!).replyError(asked, error)
                else node(from!!).reply(asked, frame.getValue("body").jsonObject)
              }
            "bye" -> {
              // The process leaves; once the world has heard, its app is on the bus again, as the
              // hub
              // starts an app installed but not running when the world asks it something.
              nodes.remove(from!!)!!.close()
              await { hub.connected == nodes.size + 1 }
              await { notifications.notifications().none { it.from == from } }
              node(from)
            }
          }
        }
        assertTrue(replayed >= 12, "replayed $replayed")
        // The watch's act on the phone's notification went to the phone, without its node.
        assertEquals(listOf("phone-sim"), phoneActs.map { it.first })
        assertNull(phoneActs.single().second["node"])
        assertEquals(listOf("com.example.chat|99", "com.example.builds|nightly:1"), listed())
      }

      test("a repost replaces the notification in place") {
        val app = node(BUILDS)
        app.request(World.SYSTEM, NotificationService.POST, post(BUILDS, "1", postTime = 10))
        app.request(World.SYSTEM, NotificationService.POST, post(BUILDS, "2", postTime = 20))
        app.request(
          World.SYSTEM,
          NotificationService.POST,
          post(BUILDS, "1", postTime = 10, "again"),
        )
        assertEquals(listOf("$BUILDS|2", "$BUILDS|1"), listed())
        assertEquals(
          "again",
          notifications.notifications().last().body.getValue("title").jsonPrimitive.content,
        )
      }

      test("an app cannot post or remove anothers notifications") {
        node(BUILDS).request(World.SYSTEM, NotificationService.POST, post(BUILDS, "1"))
        val chat = node(CHAT)
        val post = chat.failure(World.SYSTEM, NotificationService.POST, post(BUILDS, "2"))
        assertEquals("$CHAT cannot post or remove $BUILDS's notifications", post.message)
        assertEquals(BusError.EX_SECURITY, post.code)
        val remove =
          chat.failure(
            World.SYSTEM,
            NotificationService.REMOVE,
            buildJsonObject {
              put("package", BUILDS)
              put("key", "1")
              put("reason", "cancel")
            },
          )
        assertTrue(remove.message!!.startsWith("$CHAT cannot"))
        assertEquals(listOf("$BUILDS|1"), listed())
      }

      test("a post without what the shade needs is refused") {
        val answer =
          node(BUILDS)
            .failure(
              World.SYSTEM,
              NotificationService.POST,
              buildJsonObject {
                put("package", BUILDS)
                put("key", "1")
              },
            )
        assertEquals("a post says whether it is shown", answer.message)
        assertEquals(BusError.EX_ILLEGAL_ARGUMENT, answer.code)
        assertEquals(emptyList(), listed())
      }

      test("a groups summary is not listed") {
        val app = node(CHAT)
        app.request(World.SYSTEM, NotificationService.POST, post(CHAT, "1", summary = true))
        app.request(World.SYSTEM, NotificationService.POST, post(CHAT, "2"))
        assertEquals(listOf("$CHAT|2"), listed())
      }

      test("a process that leaves leaves its notifications but a foreground services") {
        node(BUILDS)
          .request(World.SYSTEM, NotificationService.POST, post(BUILDS, "1", postTime = 10))
        val chat = node(CHAT)
        chat.request(World.SYSTEM, NotificationService.POST, post(CHAT, "1", postTime = 20))
        val service =
          JsonObject(post(CHAT, "2", postTime = 30) + ("foregroundService" to JsonPrimitive(true)))
        chat.request(World.SYSTEM, NotificationService.POST, service)
        val changes = java.util.concurrent.atomic.AtomicInteger()
        notifications.onChange { changes.incrementAndGet() }
        nodes.remove(CHAT)!!.close()
        // The listeners hear the change after the list has it.
        await { changes.get() > 0 }
        assertEquals(listOf("$CHAT|1", "$BUILDS|1"), listed())
        assertEquals(null, notifications.notifications().first().from)
        assertEquals(1, changes.get())
        // The list no longer names its process.
        val list =
          node(BUILDS).request(World.SYSTEM, NotificationService.LIST, JsonObject(emptyMap()))
        val first = list.getValue("notifications").jsonArray.first().jsonObject
        assertEquals(null, first["process"])
      }

      test("the list is each whole post") {
        val builds = node(BUILDS)
        val chat = node(CHAT)
        builds.request(World.SYSTEM, NotificationService.POST, post(BUILDS, "1", postTime = 10))
        chat.request(World.SYSTEM, NotificationService.POST, post(CHAT, "2", postTime = 20))
        val list = chat.request(World.SYSTEM, NotificationService.LIST, JsonObject(emptyMap()))
        fun listedBy(post: JsonObject, process: String) =
          JsonObject(post + ("process" to JsonPrimitive(process)))
        assertEquals(
          listOf(
            listedBy(post(CHAT, "2", postTime = 20), CHAT),
            listedBy(post(BUILDS, "1", postTime = 10), BUILDS),
          ),
          list.getValue("notifications").jsonArray.toList(),
        )
      }

      test("each change is broadcast") {
        val builds = node(BUILDS)
        val chat = node(CHAT)
        builds.request(World.SYSTEM, NotificationService.POST, post(BUILDS, "1"))
        val heard = chat.nextBroadcast(NotificationService.CHANGED)
        assertEquals(World.SYSTEM, heard.getValue("from").jsonPrimitive.content)
        builds.request(
          World.SYSTEM,
          NotificationService.REMOVE,
          buildJsonObject {
            put("package", BUILDS)
            put("key", "1")
            put("reason", "cancel")
          },
        )
        chat.nextBroadcast(NotificationService.CHANGED)
      }

      test("an act is refused with no notification or an unknown act") {
        val chat = node(CHAT)
        chat.request(World.SYSTEM, NotificationService.POST, post(CHAT, "1"))
        fun act(key: String, act: String) =
          chat
            .failure(
              World.SYSTEM,
              NotificationService.ACT,
              buildJsonObject {
                put("package", BUILDS)
                put("key", key)
                put("act", act)
              },
            )
            .message
        assertEquals("no notification 9 of $BUILDS", act("9", "tap"))
        assertEquals("no act poke", act("9", "poke"))
      }

      test("an owner that leaves before answering is a bus error") {
        val builds = node(BUILDS)
        val chat = node(CHAT)
        builds.request(World.SYSTEM, NotificationService.POST, post(BUILDS, "1"))
        val answer = CompletableFuture.supplyAsync {
          chat.failure(
            World.SYSTEM,
            NotificationService.ACT,
            buildJsonObject {
              put("package", BUILDS)
              put("key", "1")
              put("act", "tap")
            },
          )
        }
        builds.nextRequest(NotificationService.ACT)
        builds.close()
        val error = answer.get(5, TimeUnit.SECONDS)
        assertEquals("$BUILDS is gone", error.message)
        assertEquals(BusError.DEAD_OBJECT, error.code)
      }
    }
}

private class NotificationServiceFixture {
  lateinit var hub: DataLayerHub

  lateinit var pendingIntents: PendingIntentService

  lateinit var notifications: NotificationService

  lateinit var world: World

  val nodes = LinkedHashMap<String, Node>()

  /**
   * The transcript's watch, paired with `--world`: its own world, whose paired phone this stands in
   * for, bridging what the transcript's watch lists and taking the acts on it.
   */
  lateinit var watchHub: DataLayerHub

  lateinit var watchWorld: World

  val watchNodes = LinkedHashMap<String, Node>()

  val phoneActs = ArrayList<Pair<String, JsonObject>>()

  fun setUp() {
    hub = DataLayerHub().start()
    pendingIntents = PendingIntentService()
    notifications = NotificationService(pendingIntents)
    world =
      World(emptyList(), parts = listOf(pendingIntents, notifications, DeviceStateService()))
        .connect(hub.port.toString())
    awaitConnected(1)
    watchHub = DataLayerHub().start()
    val watchNotifications = NotificationService(PendingIntentService())
    val bridge = NotificationBridge(watchNotifications, "watch-sim", sends = false)
    watchWorld =
      World(emptyList(), parts = listOf(watchNotifications, bridge))
        .connect(watchHub.port.toString())
    await { watchHub.connected == 1 }
    watchNotifications.bridged =
      object : NotificationService.Bridged {
        override fun posts() = bridgedByThePhone()

        override fun act(node: String, body: JsonObject): JsonObject {
          phoneActs += node to body
          return JsonObject(emptyMap())
        }
      }
  }

  /** What the transcript's watch lists of its phone's: the phone's world bridged those. */
  fun bridgedByThePhone(): List<JsonObject> =
    transcript()
      .map { it.getValue("frame").jsonObject }
      .filter { it["type"]?.jsonPrimitive?.content == "reply" }
      .flatMap { (it["body"]?.jsonObject?.get("notifications")?.jsonArray).orEmpty() }
      .map { it.jsonObject }
      .filter { it.containsKey("node") }

  fun tearDown() {
    nodes.values.forEach(Node::close)
    watchNodes.values.forEach(Node::close)
    world.close()
    watchWorld.close()
    hub.close()
    watchHub.close()
  }

  fun node(address: String): Node =
    nodes.getOrPut(address) { Node(hub.port, address).also { awaitConnected(nodes.size + 2) } }

  fun node(address: String, onTheWatch: Boolean): Node =
    if (!onTheWatch) node(address)
    else
      watchNodes.getOrPut(address) {
        Node(watchHub.port, address).also { await { watchHub.connected == watchNodes.size + 2 } }
      }

  fun listed(): List<String> = notifications.notifications().map { "${it.pkg}|${it.key}" }

  fun await(done: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (!done() && System.nanoTime() < deadline) Thread.sleep(10)
    assertTrue(done(), "timed out")
  }

  fun awaitConnected(count: Int) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (hub.connected < count && System.nanoTime() < deadline) Thread.sleep(10)
    assertEquals(count, hub.connected)
  }
}

private const val BUILDS = "com.example.builds"

private const val CHAT = "com.example.chat"

private val VIEWS = buildJsonObject {
  put("widthPx", 1008)
  put("density", 2.625)
}

private fun post(
  pkg: String,
  key: String,
  postTime: Long = 0,
  title: String = "t",
  summary: Boolean = false,
): JsonObject = buildJsonObject {
  put("package", pkg)
  put("key", key)
  put("id", key.toIntOrNull() ?: 0)
  put("title", title)
  put("shown", true)
  put("headsUp", false)
  put("groupSummary", summary)
  put("postTime", postTime)
  put("views", VIEWS)
}

private fun JsonObject.only(): JsonObject = getValue("notifications").jsonArray.single().jsonObject

/** `fixtures/wire/sim-sysui.jsonl`, found from the module up. */
private fun transcript(): List<JsonObject> {
  var dir: File? = File("").absoluteFile
  while (dir != null && !File(dir, "fixtures/wire").isDirectory) dir = dir.parentFile
  val file =
    File(
      checkNotNull(dir) { "no fixtures/wire above ${File("").absolutePath}" },
      "fixtures/wire/sim-sysui.jsonl",
    )
  return file.readLines().filter(String::isNotBlank).map {
    Json.parseToJsonElement(it).jsonObject
  }
}
