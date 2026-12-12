package ee.schimke.composeai.simulator.world

import ee.schimke.composeai.simulator.launch.DataLayerHub
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * [NotificationBridge]: a phone's and a watch's worlds, each on its device's bus, bridging over the
 * pair's Data Layer hub, as the CLI runs them with `--world` and a watch.
 */
class NotificationBridgeTest {
  private lateinit var phoneBus: DataLayerHub
  private lateinit var watchBus: DataLayerHub
  private lateinit var pair: DataLayerHub
  private lateinit var phoneNotifications: NotificationService
  private lateinit var watchNotifications: NotificationService
  private lateinit var phoneBridge: NotificationBridge
  private lateinit var watchBridge: NotificationBridge
  private lateinit var worlds: List<World>
  private lateinit var chat: Node
  private lateinit var watchApp: Node

  @BeforeTest
  fun setUp() {
    phoneBus = DataLayerHub().start()
    watchBus = DataLayerHub().start()
    pair = DataLayerHub().start()
    phoneNotifications = NotificationService(PendingIntentService())
    watchNotifications = NotificationService(PendingIntentService())
    phoneBridge = NotificationBridge(phoneNotifications, PHONE, sends = true)
    watchBridge = NotificationBridge(watchNotifications, WATCH, sends = false)
    worlds =
      listOf(
        World(emptyList(), parts = listOf(phoneNotifications, phoneBridge))
          .connect(phoneBus.port.toString()),
        World(emptyList(), parts = listOf(watchNotifications, watchBridge))
          .connect(watchBus.port.toString()),
      )
    // The watch's world joins the pair first: the phone's answers its hello when it joins.
    watchBridge.connect(pair.port)
    await { pair.connected == 1 }
    phoneBridge.connect(pair.port)
    await { pair.connected == 2 }
    chat = Node(phoneBus.port, CHAT)
    watchApp = Node(watchBus.port, CHAT)
    await { phoneBus.connected == 2 && watchBus.connected == 2 }
  }

  @AfterTest
  fun tearDown() {
    chat.close()
    watchApp.close()
    phoneBridge.close()
    watchBridge.close()
    worlds.forEach(World::close)
    listOf(phoneBus, watchBus, pair).forEach(DataLayerHub::close)
  }

  @Test
  fun aPhonesNotificationIsOnItsWatchAndAnActThereIsDoneByThePhonesApp() {
    chat.request(World.SYSTEM, NotificationService.POST, post("1", "Coffee?"))
    // What the phone does not bridge: local only, or ongoing.
    chat.request(World.SYSTEM, NotificationService.POST, post("2", "Syncing", localOnly = true))
    chat.request(World.SYSTEM, NotificationService.POST, post("3", "Playing", ongoing = true))

    await { watchList().size == 1 }
    val bridged = watchList().single()
    assertEquals("Coffee?", bridged.getValue("title").jsonPrimitive.content)
    // Named by the node that bridged it; not the phone's process, nor the phone's drawings.
    assertEquals(JsonPrimitive(PHONE), bridged["node"])
    assertNull(bridged["process"])
    assertNull(bridged["views"])

    // A dismissal on the watch is the phone app's to do.
    val answer = CompletableFuture.supplyAsync {
      watchApp.request(
        World.SYSTEM,
        NotificationService.ACT,
        buildJsonObject {
          put("package", CHAT)
          put("key", "1")
          put("act", "dismiss")
          put("node", PHONE)
        },
      )
    }
    val request = chat.nextRequest(NotificationService.ACT)
    val asked = request.getValue("body").jsonObject
    assertEquals("dismiss", asked.getValue("act").jsonPrimitive.content)
    assertNull(asked["node"])
    chat.reply(request, JsonObject(emptyMap()))
    assertEquals(JsonObject(emptyMap()), answer.get(5, TimeUnit.SECONDS))

    // The phone app cancels it: it goes from the watch too.
    chat.request(
      World.SYSTEM,
      NotificationService.REMOVE,
      buildJsonObject {
        put("package", CHAT)
        put("key", "1")
        put("reason", "cancel")
      },
    )
    await { watchList().isEmpty() }

    // The phone's world leaves the pair: the hub's bye takes what it bridged off the watch.
    chat.request(World.SYSTEM, NotificationService.POST, post("4", "Still there?"))
    await { watchList().size == 1 }
    phoneBridge.close()
    await { watchList().isEmpty() }
  }

  @Test
  fun aWatchAppsBridgingConfigKeepsItsPhoneAppsNotificationsOffTheWatch() {
    chat.request(World.SYSTEM, NotificationService.POST, post("1", "Coffee?", bridgeTag = "chat"))
    chat.request(World.SYSTEM, NotificationService.POST, post("2", "Lunch?"))
    await { watchList().size == 2 }

    fun config(enabled: Boolean, vararg tags: String) =
      watchApp.request(
        World.SYSTEM,
        NotificationBridge.CONFIG,
        buildJsonObject {
          put("package", CHAT)
          put("enabled", enabled)
          put("excludedTags", buildJsonArray { tags.forEach { add(JsonPrimitive(it)) } })
        },
      )

    assertEquals(JsonObject(emptyMap()), config(true, "chat"))
    assertEquals(listOf("2"), watchList().map { it.getValue("key").jsonPrimitive.content })
    config(false)
    assertEquals(emptyList(), watchList())

    // An app configures its own package's bridging only.
    val other =
      Node(watchBus.port, "com.example.other").use {
        await { watchBus.connected == 3 }
        it.request(
          World.SYSTEM,
          NotificationBridge.CONFIG,
          buildJsonObject {
            put("package", CHAT)
            put("enabled", true)
          },
        )
      }
    assertEquals(
      "com.example.other cannot configure $CHAT's bridging",
      other["busError"]?.jsonPrimitive?.content,
    )
  }

  private fun watchList(): List<JsonObject> =
    watchApp
      .request(World.SYSTEM, NotificationService.LIST, JsonObject(emptyMap()))
      .getValue("notifications")
      .jsonArray
      .map { it.jsonObject }

  private fun await(done: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (!done()) {
      check(System.nanoTime() < deadline) { "timed out" }
      Thread.sleep(10)
    }
  }

  private companion object {
    const val PHONE = "phone-sim"
    const val WATCH = "watch-sim"
    const val CHAT = "com.example.chat"

    fun post(
      key: String,
      title: String,
      localOnly: Boolean = false,
      ongoing: Boolean = false,
      bridgeTag: String? = null,
    ): JsonObject = buildJsonObject {
      put("package", CHAT)
      put("key", key)
      put("id", key.toInt())
      put("title", title)
      put("shown", true)
      put("headsUp", false)
      put("postTime", key.toLong())
      put("localOnly", localOnly)
      put("ongoing", ongoing)
      put("bridgeTag", bridgeTag)
      put("views", buildJsonObject { put("collapsed", JsonPrimitive("drawn")) })
    }
  }
}
