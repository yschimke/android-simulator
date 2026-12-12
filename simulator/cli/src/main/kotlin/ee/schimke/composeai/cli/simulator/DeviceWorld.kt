package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.simulator.launch.DataLayerHub
import ee.schimke.composeai.simulator.world.DeviceStateService
import ee.schimke.composeai.simulator.world.NotificationBridge
import ee.schimke.composeai.simulator.world.NotificationService
import ee.schimke.composeai.simulator.world.PendingIntentService
import ee.schimke.composeai.simulator.world.ThermalService
import ee.schimke.composeai.simulator.world.World

/**
 * One device's world on its [bus]: the `system_server` services every app of the device shares
 * (thermal, notifications, pending intents, battery, network and clock), and, for a device of a
 * pair, the [bridge] that carries the phone's notifications to the watch over the pair's Data Layer
 * hub. Every launch has one per device unless it says `--no-world`.
 */
internal class DeviceWorld
private constructor(
  val bus: DataLayerHub,
  private val world: World,
  private val bridge: NotificationBridge?,
  /** The device's battery, networks and clock, as its apps set them. */
  val deviceState: DeviceStateService,
  /** The device's notifications, every app's. */
  val notifications: NotificationService,
) : AutoCloseable {

  override fun close() {
    bridge?.close()
    world.close()
  }

  companion object {
    /**
     * [device]'s world, on [bus] before any app joins it: an app asks it for its services as it
     * starts. With a pair's [dataLayer] hub, its bridge joins that hub too.
     */
    fun start(device: String, bus: DataLayerHub, dataLayer: DataLayerHub?): DeviceWorld {
      val log = { line: String ->
        System.err.println("compose-preview android-simulator: [$device world] $line")
      }
      val pendingIntents = PendingIntentService()
      val notifications = NotificationService(pendingIntents)
      val bridge = dataLayer?.let {
        NotificationBridge(
          notifications,
          AndroidSimulatorCommand.DataLayerNode(it.port, device).nodeId,
          sends = !LaunchTopology.isWatch(device),
          log,
        )
      }
      val deviceState = DeviceStateService()
      val world =
        World(
            listOf(ThermalService()),
            log = log,
            parts = listOfNotNull(pendingIntents, notifications, deviceState, bridge),
          )
          .connect(bus.port.toString())
      bridge?.connect(dataLayer!!.port)
      return DeviceWorld(bus, world, bridge, deviceState, notifications)
    }
  }
}
