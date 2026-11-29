package ee.schimke.composeai.simulator.testing

import ee.schimke.composeai.simulator.launch.AppSimulatorDevice
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** A GATT characteristic of a [GattPeripheral]: its UUID, properties and initial value. */
public class Characteristic(
  public val uuid: String,
  public vararg val properties: String,
  public val value: ByteArray? = null,
) {
  internal fun spec(): Map<String, Any?> = buildMap {
    put("uuid", uuid.lowercase())
    put("properties", properties.toList())
    if (value != null) put("value", value)
  }
}

/**
 * A Bluetooth LE peripheral the test plays, in range of the simulated phone: advertised to the
 * app's scans, with a GATT server whose writes the test answers with notifications. The app's real
 * Bluetooth code runs: scan filters, `connectGatt`, discovery, MTU, the CCCD write that subscribes,
 * each write and notification.
 *
 * ```
 * val radio = GattPeripheral(sim, "C0:FF:EE:12:34:56", "MeshCore-SIM1",
 *   services = mapOf(NUS to listOf(Characteristic(RX, "write"), Characteristic(TX, "notify"))))
 * radio.onWrite(RX, replyOn = TX) { frame -> listOf(answer(frame)) }
 * radio.advertise()
 * ```
 */
public class GattPeripheral(
  private val sim: Simulator,
  address: String,
  public val name: String,
  services: Map<String, List<Characteristic>>,
  public val rssi: Int = -60,
  advertised: List<String>? = null,
  private val on: AppSimulatorDevice = sim.device,
) {
  public val address: String = address.uppercase()
  private val services = services.mapKeys { it.key.lowercase() }
  private val advertised = (advertised ?: services.keys.toList()).map { it.lowercase() }

  /** Every write the app made, in order: the characteristic and its bytes. */
  public val received: MutableList<Pair<String, ByteArray>> = CopyOnWriteArrayList()

  private val handlers = mutableMapOf<String, Pair<(ByteArray) -> List<ByteArray>?, String?>>()

  // One at a time, off the event thread: an answer is commands whose replies arrive on the reader.
  private val worker = Executors.newSingleThreadExecutor { r ->
    Thread(r, "gatt-$name").apply { isDaemon = true }
  }

  init {
    // The worker's thread would outlive the session, holding it and its events.
    sim.onClose { worker.shutdownNow() }
    sim.onEvent("gatt") { event ->
      if (event.string("address")?.uppercase() != this.address) return@onEvent
      if (event.string("device")?.let { it != on.id } == true) return@onEvent
      if (event.string("op") != "write") return@onEvent
      val hex = event.string("value") ?: return@onEvent
      val uuid = event.string("uuid")?.lowercase() ?: return@onEvent
      val value = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
      received += uuid to value
      val (handler, replyOn) = handlers[uuid] ?: return@onEvent
      worker.execute {
        val replies = runCatching {
          handler(value)
        }
          .onFailure { System.err.println("simulator-testing: $name write handler failed: $it") }
          .getOrNull()
        if (replyOn != null) replies?.forEach { notify(replyOn, it) }
      }
    }
  }

  /** Puts it on air: the app's scans whose filters match get it, now and when they start later. */
  public fun advertise() {
    sim.command(
      "bluetooth",
      "op" to "advertise",
      "address" to address,
      "name" to name,
      "rssi" to rssi,
      "serviceUuids" to advertised,
      "connectable" to true,
      "gatt" to
        mapOf(
          "services" to
            services.map { (uuid, chars) ->
              mapOf("uuid" to uuid, "characteristics" to chars.map { it.spec() })
            },
        ),
      on = on,
    )
  }

  /**
   * Calls [handler] with each value the app writes to [characteristic]; what it returns is notified
   * on [replyOn], in order.
   */
  public fun onWrite(
    characteristic: String,
    replyOn: String? = null,
    handler: (ByteArray) -> List<ByteArray>?,
  ) {
    handlers[characteristic.lowercase()] = handler to replyOn?.lowercase()
  }

  /**
   * Notifies [value] on [characteristic]. One sent before the app subscribed reaches nobody, as on
   * a device; it is retried for [retryForMillis] so a reply does not race the CCCD write.
   *
   * @return whether a client received it.
   */
  public fun notify(
    characteristic: String,
    value: ByteArray,
    retryForMillis: Long = 2000,
  ): Boolean {
    val deadline = System.currentTimeMillis() + retryForMillis
    while (true) {
      val result =
        sim.command(
          "bluetooth",
          "op" to "notify",
          "address" to address,
          "characteristic" to characteristic,
          "value" to value,
          on = on,
        )
      if ((result.int("delivered") ?: 0) > 0) return true
      if (System.currentTimeMillis() > deadline) return false
      Thread.sleep(100)
    }
  }

  /** It drops its connections (the app's `onConnectionStateChange`). */
  public fun disconnect() {
    sim.command("bluetooth", "op" to "disconnect", "address" to address, on = on)
  }

  /** It leaves: connections time out and scans no longer see it. */
  public fun outOfRange() {
    sim.command("bluetooth", "op" to "remove", "address" to address, on = on)
  }

  /** The values the app wrote to [characteristic], or to any. */
  public fun writes(characteristic: String? = null): List<ByteArray> =
    received
      .filter { characteristic == null || it.first == characteristic.lowercase() }
      .map { it.second }
}
