package ee.schimke.composeai.simulator.testing

import ee.schimke.composeai.simulator.launch.AppSimulatorDevice
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlinx.serialization.json.JsonObject

/**
 * A classic Bluetooth device the app opens RFCOMM sockets to (a headset's control channel, a
 * serial-port device), played by the test. It connects as headphones do (`bluetooth connect`),
 * offering the services in [uuids]; each socket the app connects to one is the test's: what the app
 * writes goes to the [onData] handler, and what that returns is written back on the same socket.
 *
 * ```
 * val headset = RfcommPeer(sim, "A4:C1:38:00:5A:02", "Pool Phones", uuids = listOf(OPENSWIM), battery = 70)
 * headset.onData { frame -> listOf(answer(frame)) }
 * headset.connect()
 * val socket = headset.awaitOpen()
 * ```
 *
 * [profiles] are its audio profiles (null: the simulator's default, A2DP and HFP; empty for a
 * device without audio); [spec] goes to `bluetooth connect` as is (`rfcomm`, `deviceClass`, …).
 */
public class RfcommPeer(
  private val sim: Simulator,
  address: String,
  public val name: String,
  uuids: List<String> = emptyList(),
  public val profiles: List<String>? = null,
  public val battery: Int? = null,
  private val spec: Map<String, Any?> = emptyMap(),
  private val on: AppSimulatorDevice = sim.device,
) {
  public val address: String = address.uppercase()
  public val uuids: List<String> = uuids.map { it.lowercase() }

  /** Every write the app made, in order: the socket and its bytes. */
  public val received: MutableList<Pair<Int, ByteArray>> = CopyOnWriteArrayList()

  /** The sockets open now: their id to their service UUID. */
  public val sockets: MutableMap<Int, String> = ConcurrentHashMap()

  @Volatile private var handler: ((ByteArray) -> List<ByteArray>?)? = null

  // One at a time and in order, off the event thread: an answer is commands whose replies arrive
  // on the reader.
  private val worker = Executors.newSingleThreadExecutor { r ->
    Thread(r, "rfcomm-$name").apply { isDaemon = true }
  }

  init {
    // The worker's thread would outlive the session, holding it and its events.
    sim.onClose { worker.shutdownNow() }
    sim.onEvent("rfcomm") { event ->
      if (!isMine(event)) return@onEvent
      val socket = event.int("socket") ?: return@onEvent
      when (event.string("op")) {
        "open" -> sockets[socket] = event.string("uuid").orEmpty()
        "close" -> sockets.remove(socket)
        "write" -> {
          val hex = event.string("value") ?: return@onEvent
          val value = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
          received += socket to value
          val answer = handler ?: return@onEvent
          worker.execute {
            val replies = runCatching {
              answer(value)
            }
              .onFailure { System.err.println("simulator-testing: $name data handler failed: $it") }
              .getOrNull()
            replies?.forEach { reply ->
              runCatching { send(reply, socket) }
                .onFailure { System.err.println("simulator-testing: $name write failed: $it") }
            }
          }
        }
      }
    }
  }

  /** Connects it, bonded, as headphones connect; from then the app's sockets to [uuids] open. */
  public fun connect() {
    val args = buildList {
      add("op" to "connect")
      add("address" to address)
      add("name" to name)
      spec.forEach { (k, v) -> add(k to v) }
      if (uuids.isNotEmpty()) add("uuids" to uuids)
      if (profiles != null) add("profiles" to profiles)
      if (battery != null) add("battery" to battery)
    }
    sim.command("bluetooth", *args.toTypedArray(), on = on)
  }

  /** It disconnects: its sockets close, and the app's reads return -1. */
  public fun disconnect() {
    sim.command("bluetooth", "op" to "disconnect", "address" to address, on = on)
  }

  /** It leaves: disconnected, and gone from discovery. */
  public fun outOfRange() {
    sim.command("bluetooth", "op" to "remove", "address" to address, on = on)
  }

  /**
   * Calls [handler] with each value the app writes, one at a time and in order, off the event
   * thread; what it returns is written back on the socket the value came from. A frame the app
   * split over writes arrives as those writes.
   */
  public fun onData(handler: (ByteArray) -> List<ByteArray>?) {
    this.handler = handler
  }

  /** Writes [value] for the app to read on [socket] (default: the newest open one). */
  public fun send(value: ByteArray, socket: Int? = null) {
    sim.command(
      "bluetooth",
      "op" to "rfcomm",
      "address" to address,
      "value" to value,
      *socketArg(socket),
      on = on,
    )
  }

  /** Closes [socket] (default: the newest open one) from the device's side. */
  public fun close(socket: Int? = null) {
    sim.command(
      "bluetooth",
      "op" to "rfcommClose",
      "address" to address,
      *socketArg(socket),
      on = on,
    )
  }

  /** The id of the first socket the app opened to it at or after [since]. */
  public fun awaitOpen(since: Int = 0, timeoutMillis: Long = 20_000): Int =
    sim
      .awaitEvent("rfcomm", since, timeoutMillis) { isMine(it) && it.string("op") == "open" }
      .int("socket")!!

  /** The `close` event of [socket] (of any of its sockets, for null) at or after [since]. */
  public fun awaitClosed(socket: Int? = null, since: Int = 0, timeoutMillis: Long = 20_000) {
    sim.awaitEvent("rfcomm", since, timeoutMillis) {
      isMine(it) && it.string("op") == "close" && (socket == null || it.int("socket") == socket)
    }
  }

  /** The values the app wrote on [socket], or on any. */
  public fun writes(socket: Int? = null): List<ByteArray> =
    received.filter { socket == null || it.first == socket }.map { it.second }

  private fun isMine(event: JsonObject): Boolean =
    event.string("address")?.uppercase() == address &&
      event.string("device").let { it == null || it == on.id }

  private fun socketArg(socket: Int?): Array<Pair<String, Any?>> =
    if (socket == null) emptyArray() else arrayOf("socket" to socket)
}
