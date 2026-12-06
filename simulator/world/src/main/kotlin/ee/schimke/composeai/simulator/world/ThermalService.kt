package ee.schimke.composeai.simulator.world

import java.util.concurrent.CopyOnWriteArrayList

/**
 * `thermalservice` (`android.os.IThermalService`): the device's thermal status and headroom, one
 * for every app on it, as `ThermalManagerService` keeps them in `system_server`. [status] changes
 * reach each app's `PowerManager.OnThermalStatusChangedListener` through the
 * `IThermalStatusListener` the framework registered, called back oneway, as on a device; a listener
 * hears the current status as soon as it registers.
 *
 * Transaction codes are the interface's from API 29 to 36, which only appended methods; one this
 * world does not know answers `UnsupportedOperationException`.
 */
public class ThermalService : WorldService {
  override val name: String = "thermalservice"
  override val descriptor: String = DESCRIPTOR

  @Volatile private var world: World? = null
  private val listeners = CopyOnWriteArrayList<BinderRef>()

  /** `PowerManager.THERMAL_STATUS_*`: [STATUS_NONE] until set. */
  @Volatile
  public var status: Int = STATUS_NONE
    private set

  /**
   * `PowerManager.getThermalHeadroom`'s answer: how close the device is to severe throttling, 1.0
   * at it; NaN, as a device without the HAL reports, until set.
   */
  @Volatile public var headroom: Float = Float.NaN

  /** The listeners registered now, in order. */
  public val statusListeners: List<BinderRef>
    get() = listeners.toList()

  /** Sets the device's thermal status and tells every registered listener. */
  public fun setStatus(status: Int) {
    require(status in STATUS_NONE..STATUS_SHUTDOWN) { "thermal status $status" }
    this.status = status
    for (listener in listeners) notify(listener, status)
  }

  private fun notify(listener: BinderRef, status: Int) {
    val world = world ?: return
    world.transact(
      listener,
      ON_STATUS_CHANGE,
      ParcelWriter().writeInterfaceToken(LISTENER_DESCRIPTOR).writeInt(status).items,
      World.FLAG_ONEWAY,
    )
  }

  override fun onTransact(
    code: Int,
    data: ParcelReader,
    reply: ParcelWriter,
    call: WorldCall,
  ): Boolean {
    data.enforceInterface(DESCRIPTOR)
    when (code) {
      REGISTER_THERMAL_EVENT_LISTENER -> {
        data.readStrongBinder()
        // No temperature events yet: registered, and never called.
        reply.writeNoException().writeBoolean(true)
      }
      REGISTER_THERMAL_EVENT_LISTENER_WITH_TYPE -> {
        data.readStrongBinder()
        data.readInt()
        reply.writeNoException().writeBoolean(true)
      }
      UNREGISTER_THERMAL_EVENT_LISTENER -> {
        data.readStrongBinder()
        reply.writeNoException().writeBoolean(true)
      }
      GET_CURRENT_TEMPERATURES,
      GET_CURRENT_COOLING_DEVICES -> reply.writeNoException().writeEmptyTypedArray()
      GET_CURRENT_TEMPERATURES_WITH_TYPE,
      GET_CURRENT_COOLING_DEVICES_WITH_TYPE -> {
        data.readInt()
        reply.writeNoException().writeEmptyTypedArray()
      }
      REGISTER_THERMAL_STATUS_LISTENER -> {
        val listener =
          data.readStrongBinder() ?: throw IllegalArgumentException("listener must not be null")
        val added = listener !in listeners && listeners.add(listener)
        reply.writeNoException().writeBoolean(added)
        // As ThermalManagerService: a new listener hears the status at once.
        if (added) notify(listener, status)
      }
      UNREGISTER_THERMAL_STATUS_LISTENER -> {
        val listener = data.readStrongBinder()
        reply.writeNoException().writeBoolean(listeners.remove(listener))
      }
      GET_CURRENT_THERMAL_STATUS -> reply.writeNoException().writeInt(status)
      GET_THERMAL_HEADROOM -> {
        data.readInt() // forecastSeconds: the headroom does not change by itself here
        reply.writeNoException().writeFloat(headroom)
      }
      else ->
        reply.writeException(
          ParcelWriter.EX_UNSUPPORTED_OPERATION,
          "$DESCRIPTOR transaction $code is not simulated",
        )
    }
    return true
  }

  override fun onAttach(world: World) {
    this.world = world
  }

  override fun onGone(address: String) {
    listeners.removeAll { it.owner == address }
  }

  public companion object {
    public const val DESCRIPTOR: String = "android.os.IThermalService"
    public const val LISTENER_DESCRIPTOR: String = "android.os.IThermalStatusListener"

    public const val STATUS_NONE: Int = 0
    public const val STATUS_LIGHT: Int = 1
    public const val STATUS_MODERATE: Int = 2
    public const val STATUS_SEVERE: Int = 3
    public const val STATUS_CRITICAL: Int = 4
    public const val STATUS_EMERGENCY: Int = 5
    public const val STATUS_SHUTDOWN: Int = 6

    // IThermalService's transaction codes.
    internal const val REGISTER_THERMAL_EVENT_LISTENER = 1
    internal const val REGISTER_THERMAL_EVENT_LISTENER_WITH_TYPE = 2
    internal const val UNREGISTER_THERMAL_EVENT_LISTENER = 3
    internal const val GET_CURRENT_TEMPERATURES = 4
    internal const val GET_CURRENT_TEMPERATURES_WITH_TYPE = 5
    internal const val REGISTER_THERMAL_STATUS_LISTENER = 6
    internal const val UNREGISTER_THERMAL_STATUS_LISTENER = 7
    internal const val GET_CURRENT_THERMAL_STATUS = 8
    internal const val GET_CURRENT_COOLING_DEVICES = 9
    internal const val GET_CURRENT_COOLING_DEVICES_WITH_TYPE = 10
    internal const val GET_THERMAL_HEADROOM = 11

    // IThermalStatusListener's.
    internal const val ON_STATUS_CHANGE = 1
  }
}
