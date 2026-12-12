package ee.schimke.composeai.simulator.world

import ee.schimke.composeai.simulator.launch.DataLayerHub
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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
class NotificationServiceTest {
  private lateinit var hub: DataLayerHub
  private lateinit var notifications: NotificationService
  private lateinit var world: World
  private val nodes = LinkedHashMap<String, Node>()

  @BeforeTest
  fun setUp() {
    hub = DataLayerHub().start()
    notifications = NotificationService()
    world = World(emptyList(), parts = listOf(notifications)).connect(hub.port.toString())
    awaitConnected(1)
  }

  @AfterTest
  fun tearDown() {
    nodes.values.forEach(Node::close)
    world.close()
    hub.close()
  }

  private fun node(address: String): Node =
    nodes.getOrPut(address) { Node(hub.port, address).also { awaitConnected(nodes.size + 2) } }

  @Test
  fun answersTheTranscriptsRequestsAsItsRepliesSay() {
    val entries = transcript()
    val replies =
      entries
        .map { it.getValue("frame").jsonObject }
        .filter { it.getValue("type").jsonPrimitive.content == "reply" }
        .associateBy { it.getValue("id").jsonPrimitive.long }
    var replayed = 0
    for (entry in entries) {
      val frame = entry.getValue("frame").jsonObject
      if (frame.getValue("type").jsonPrimitive.content != "request") continue
      if (frame.getValue("to").jsonPrimitive.content != World.SYSTEM) continue
      // An interaction needs its owner to answer: anInteractionGoesToTheOwnerAndBack.
      if (frame.getValue("op").jsonPrimitive.content == NotificationService.INTERACT) continue
      val note = entry.getValue("note").jsonPrimitive.content
      val answer =
        node(frame.getValue("from").jsonPrimitive.content)
          .request(
            World.SYSTEM,
            frame.getValue("op").jsonPrimitive.content,
            frame.getValue("body").jsonObject,
          )
      val expected = replies.getValue(frame.getValue("id").jsonPrimitive.long)
      assertEquals(expected.getValue("body"), answer, note)
      replayed++
    }
    assertTrue(replayed >= 6, "replayed $replayed")
    assertEquals(listOf("com.example.chat|99", "com.example.builds|nightly:1"), listed())
  }

  @Test
  fun aRepostReplacesTheNotificationInPlace() {
    val app = node(BUILDS)
    app.request(World.SYSTEM, NotificationService.POST, post(BUILDS, "1", postTime = 10))
    app.request(World.SYSTEM, NotificationService.POST, post(BUILDS, "2", postTime = 20))
    app.request(World.SYSTEM, NotificationService.POST, post(BUILDS, "1", postTime = 10, "again"))
    assertEquals(listOf("$BUILDS|2", "$BUILDS|1"), listed())
    assertEquals(
      "again",
      notifications.notifications().last().body.getValue("title").jsonPrimitive.content,
    )
  }

  @Test
  fun anAppCannotPostOrRemoveAnothersNotifications() {
    node(BUILDS).request(World.SYSTEM, NotificationService.POST, post(BUILDS, "1"))
    val chat = node(CHAT)
    val post = chat.request(World.SYSTEM, NotificationService.POST, post(BUILDS, "2"))
    assertEquals("$CHAT cannot post or remove $BUILDS's notifications", post.error())
    val remove =
      chat.request(
        World.SYSTEM,
        NotificationService.REMOVE,
        buildJsonObject {
          put("package", BUILDS)
          put("key", "1")
          put("reason", "cancel")
        },
      )
    assertTrue(remove.error()!!.startsWith("$CHAT cannot"))
    assertEquals(listOf("$BUILDS|1"), listed())
  }

  @Test
  fun aPostWithoutWhatTheShadeNeedsIsRefused() {
    val answer =
      node(BUILDS)
        .request(
          World.SYSTEM,
          NotificationService.POST,
          buildJsonObject {
            put("package", BUILDS)
            put("key", "1")
          },
        )
    assertEquals("a post says whether it is shown", answer.error())
    assertEquals(emptyList(), listed())
  }

  @Test
  fun aGroupsSummaryIsNotListed() {
    val app = node(CHAT)
    app.request(World.SYSTEM, NotificationService.POST, post(CHAT, "1", summary = true))
    app.request(World.SYSTEM, NotificationService.POST, post(CHAT, "2"))
    assertEquals(listOf("$CHAT|2"), listed())
  }

  @Test
  fun aProcessThatLeavesTakesItsNotifications() {
    node(BUILDS).request(World.SYSTEM, NotificationService.POST, post(BUILDS, "1"))
    node(CHAT).request(World.SYSTEM, NotificationService.POST, post(CHAT, "1"))
    val changes = java.util.concurrent.atomic.AtomicInteger()
    notifications.onChange { changes.incrementAndGet() }
    nodes.remove(CHAT)!!.close()
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (listed().size > 1 && System.nanoTime() < deadline) Thread.sleep(10)
    assertEquals(listOf("$BUILDS|1"), listed())
    assertEquals(1, changes.get())
  }

  @Test
  fun theListCarriesViewsOnlyWhenAsked() {
    val app = node(BUILDS)
    app.request(World.SYSTEM, NotificationService.POST, post(BUILDS, "1"))
    val plain = app.request(World.SYSTEM, NotificationService.LIST, JsonObject(emptyMap()))
    val drawn =
      app.request(World.SYSTEM, NotificationService.LIST, buildJsonObject { put("views", true) })
    assertEquals(null, plain.only()["views"])
    assertEquals(VIEWS, drawn.only()["views"])
  }

  @Test
  fun aShadeListsTheOtherAppsPostsInFull() {
    val builds = node(BUILDS)
    val chat = node(CHAT)
    builds.request(World.SYSTEM, NotificationService.POST, post(BUILDS, "1", postTime = 10))
    chat.request(World.SYSTEM, NotificationService.POST, post(CHAT, "2", postTime = 20))
    val others =
      chat.request(
        World.SYSTEM,
        NotificationService.LIST,
        buildJsonObject {
          put("full", true)
          put("others", true)
        },
      )
    assertEquals(post(BUILDS, "1", postTime = 10), others.only())
    val all =
      chat.request(World.SYSTEM, NotificationService.LIST, buildJsonObject { put("full", true) })
    assertEquals(2, all.getValue("notifications").jsonArray.size)
  }

  @Test
  fun eachChangeIsBroadcast() {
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

  @Test
  fun anInteractionGoesToTheOwnerAndBack() {
    val builds = node(BUILDS)
    val chat = node(CHAT)
    builds.request(World.SYSTEM, NotificationService.POST, post(BUILDS, "1"))
    val answer = CompletableFuture.supplyAsync {
      chat.request(
        World.SYSTEM,
        NotificationService.INTERACT,
        buildJsonObject {
          put("package", BUILDS)
          put("key", "1")
          put("interaction", "reply")
          put("action", 0)
          put("text", "On my way")
        },
      )
    }
    val asked = builds.nextRequest("notificationReply")
    assertEquals(World.SYSTEM, asked.getValue("from").jsonPrimitive.content)
    assertEquals(
      buildJsonObject {
        put("key", "1")
        put("action", 0)
        put("text", "On my way")
      },
      asked.getValue("body"),
    )
    builds.reply(asked, buildJsonObject { put("sent", true) })
    assertEquals(buildJsonObject { put("sent", true) }, answer.get(5, TimeUnit.SECONDS))
  }

  @Test
  fun anInteractionWithNoNotificationOrKindIsRefused() {
    val chat = node(CHAT)
    chat.request(World.SYSTEM, NotificationService.POST, post(CHAT, "1"))
    fun interact(key: String, kind: String) =
      chat
        .request(
          World.SYSTEM,
          NotificationService.INTERACT,
          buildJsonObject {
            put("package", BUILDS)
            put("key", key)
            put("interaction", kind)
          },
        )
        .error()
    assertEquals("no notification 9 of $BUILDS", interact("9", "tap"))
    assertEquals("no interaction poke", interact("9", "poke"))
  }

  private fun listed(): List<String> = notifications.notifications().map { "${it.pkg}|${it.key}" }

  private fun awaitConnected(count: Int) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (hub.connected < count && System.nanoTime() < deadline) Thread.sleep(10)
    assertEquals(count, hub.connected)
  }

  private companion object {
    const val BUILDS = "com.example.builds"
    const val CHAT = "com.example.chat"

    val VIEWS = buildJsonObject {
      put("widthPx", 1008)
      put("density", 2.625)
    }

    fun post(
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

    fun JsonObject.error(): String? = this["busError"]?.jsonPrimitive?.content

    fun JsonObject.only(): JsonObject = getValue("notifications").jsonArray.single().jsonObject

    /** `fixtures/wire/sim-sysui.jsonl`, found from the module up. */
    fun transcript(): List<JsonObject> {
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
  }
}
