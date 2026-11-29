package ee.schimke.simulator.device

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import org.json.JSONArray
import org.json.JSONObject
import org.junit.AssumptionViolatedException
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * The devices around the app, played from inside an `androidTest` suite that runs in the
 * android-simulator (`--instrument`, `--android-test`): plug in a USB device, connect Bluetooth
 * headphones, or run any of the simulator's control-channel commands, mid-test.
 *
 * ```
 * @get:Rule val device = SimulatorDevice()
 * @get:Rule val compose = createAndroidComposeRule<MainActivity>()
 *
 * @Test fun showsTheDrive() {
 *   device.usb.attach(vendorId = 0x0781, productId = 0x5581, product = "Ultra Fit")
 *   compose.waitUntil { compose.onAllNodesWithText("Ultra Fit").fetchSemanticsNodes().isNotEmpty() }
 * }
 * ```
 *
 * The instrumentation runs in the simulator's own process, so a command is a call into it: it runs
 * on the main thread, as a line of `--control` does, and returns its result. Nothing waits for the
 * UI to settle after it; the test waits for what it expects (Compose's `waitUntil`, Espresso's
 * idling), while the main thread keeps looping.
 *
 * As a rule, it skips the test (an assumption failure) off the simulator, on a device or an
 * emulator, and after the test it unplugs what the test plugged in through [usb] and [bluetooth],
 * since every test of a run shares one simulator.
 *
 * [browser] is the browser mode the test needs (`device`, `script`, `host` or `none`). The mode is
 * chosen when the simulator starts and an `--instrument` or `--android-test` run starts with `none`
 * (a link is handed off), so a test that signs in through a Custom Tab declares `device` here and
 * the run passes `--browser device`: a run with another mode fails the test, naming the flag.
 */
public class SimulatorDevice
@JvmOverloads
constructor(
  private val browser: String? = null,
) : TestRule {

  private val cleanups = ArrayDeque<() -> Unit>()

  /** USB devices plugged into the phone: `UsbManager.getDeviceList()` and its broadcasts. */
  public val usb: Usb = Usb(this)

  /** The Bluetooth adapter and the devices in range of it. */
  public val bluetooth: Bluetooth = Bluetooth(this)

  /**
   * The simulator's browser mode for links: `device`, `script` or `host`, or `none` when a link is
   * handed off (a `handoff` event). Null off the simulator.
   */
  public val browserMode: String?
    get() =
      if (!isAvailable) null
      else System.getProperty(BROWSER_PROPERTY)?.takeIf { it.isNotEmpty() } ?: BROWSER_NONE

  /**
   * Runs control-channel command [cmd] with [args] (the command's other fields, as in a line of
   * `--control`) and returns its result. A command that fails throws [SimulatorCommandException];
   * off the simulator this throws [IllegalStateException].
   */
  @JvmOverloads
  public fun command(cmd: String, args: JSONObject = JSONObject()): JSONObject {
    val line = JSONObject(args.toString()).put("cmd", cmd)
    val reply = JSONObject(channel()(line.toString()))
    if (!reply.optBoolean("ok", false)) {
      throw SimulatorCommandException(cmd, reply.optString("error", reply.toString()))
    }
    return reply.optJSONObject("result") ?: JSONObject()
  }

  /** Runs an adb shell line through the simulator's translation (`svc wifi disable`, `am …`). */
  public fun shell(line: String): JSONObject = command("shell", JSONObject().put("command", line))

  /** Runs [cleanup] after the test, before the cleanups registered ahead of it. */
  public fun afterTest(cleanup: () -> Unit) {
    cleanups.addFirst(cleanup)
  }

  override fun apply(base: Statement, description: Description): Statement =
    object : Statement() {
      override fun evaluate() {
        if (!isAvailable) {
          throw AssumptionViolatedException(
            "SimulatorDevice needs the android-simulator: this is not a simulator run",
          )
        }
        if (browser != null && browser != browserMode) {
          throw AssertionError(
            "${description.displayName} needs the simulator's browser mode '$browser', and this " +
              "run has '$browserMode': the mode is chosen when the simulator starts, so run with " +
              "--browser $browser",
          )
        }
        try {
          base.evaluate()
        } finally {
          runCleanups()
        }
      }
    }

  private fun runCleanups() {
    var failure: Throwable? = null
    while (cleanups.isNotEmpty()) {
      val cleanup = cleanups.removeFirst()
      try {
        cleanup()
      } catch (t: Throwable) {
        if (failure == null) failure = t
      }
    }
    // A cleanup that fails (the test unplugged the device itself) is not the test's failure.
    failure?.let { System.err.println("SimulatorDevice: a cleanup failed: $it") }
  }

  /** USB devices: the `usb` command. */
  public class Usb internal constructor(private val device: SimulatorDevice) {

    /**
     * Plugs in a USB device: `UsbManager.getDeviceList()` lists it and `USB_DEVICE_ATTACHED`
     * reaches the app's receivers; an activity whose `usb-device` filter matches is offered it.
     * [storage] makes it a mass-storage device the phone mounts, a removable volume of that label
     * (backed by [storageDir] on the host, or a directory of the simulator's). [permission] says
     * the app may already use it. Returns its device name (`/dev/bus/usb/001/002`), which [detach]
     * takes. It is unplugged after the test unless the test did that.
     */
    @JvmOverloads
    public fun attach(
      vendorId: Int,
      productId: Int,
      product: String? = null,
      manufacturer: String? = null,
      serial: String? = null,
      deviceClass: Int? = null,
      storage: String? = null,
      storageDir: String? = null,
      permission: Boolean = false,
    ): String {
      val args =
        JSONObject()
          .put("op", "attach")
          .put("vendorId", vendorId)
          .put("productId", productId)
          .put("permission", permission)
      product?.let { args.put("product", it) }
      manufacturer?.let { args.put("manufacturer", it) }
      serial?.let { args.put("serial", it) }
      deviceClass?.let { args.put("deviceClass", it) }
      if (storage != null) {
        val volume = JSONObject().put("label", storage)
        storageDir?.let { volume.put("dir", it) }
        args.put("storage", volume as Any)
      }
      val devices = device.command("usb", args).getJSONArray("devices")
      val name = devices.getJSONObject(devices.length() - 1).getString("device")
      device.afterTest {
        if (name in attached())
          device.command("usb", JSONObject().put("op", "detach").put("device", name))
      }
      return name
    }

    /** Unplugs [deviceName] (as [attach] returned it), or the device attached last. */
    @JvmOverloads
    public fun detach(deviceName: String? = null): JSONObject {
      val args = JSONObject().put("op", "detach")
      deviceName?.let { args.put("device", it) }
      return device.command("usb", args)
    }

    /** How the system's USB dialogs are answered: `accept` (the default), `reject` or `ask`. */
    public fun policy(policy: String): JSONObject =
      device.command("usb", JSONObject().put("op", "request").put("policy", policy))

    /** Answers the oldest USB dialog waiting under the `ask` policy. */
    public fun answer(accept: Boolean): JSONObject =
      device.command(
        "usb",
        JSONObject().put("op", "request").put("answer", if (accept) "accept" else "reject"),
      )

    /** The attached devices, mounted volumes and waiting requests. */
    public fun status(): JSONObject = device.command("usb", JSONObject().put("op", "status"))

    private fun attached(): Set<String> {
      val devices = status().optJSONArray("devices") ?: JSONArray()
      return (0 until devices.length())
        .map { devices.getJSONObject(it).getString("device") }
        .toSet()
    }
  }

  /** The Bluetooth adapter and the devices in range: the `bluetooth` command. */
  public class Bluetooth internal constructor(private val device: SimulatorDevice) {

    /** Turns the adapter on, with `ACTION_STATE_CHANGED`. */
    public fun enable(): JSONObject = op("enable")

    /** Turns the adapter off, disconnecting what was connected. */
    public fun disable(): JSONObject = op("disable")

    /**
     * Connects a classic device (headphones by default): bonded, then its [profiles] (`a2dp` and
     * `hfp` unless given; empty for a serial-port device) connect, with the system's broadcasts and
     * an audio output device. [uuids] are services it offers over RFCOMM. It is unbonded and
     * removed after the test.
     */
    @JvmOverloads
    public fun connect(
      address: String,
      name: String,
      profiles: List<String>? = null,
      battery: Int? = null,
      uuids: List<String>? = null,
    ): JSONObject {
      val args = JSONObject().put("op", "connect").put("address", address).put("name", name)
      profiles?.let { args.put("profiles", array(it)) }
      battery?.let { args.put("battery", it) }
      uuids?.let { args.put("uuids", array(it)) }
      val result = device.command("bluetooth", args)
      removeAfterTest(address, unbond = true)
      return result
    }

    /**
     * Puts a BLE peripheral on air at [address]: [spec] holds its `name`, `serviceUuids`,
     * `manufacturerData`, a `gatt` server and the rest of `bluetooth advertise`'s fields. It is
     * removed after the test.
     */
    @JvmOverloads
    public fun advertise(address: String, spec: JSONObject = JSONObject()): JSONObject {
      val args = JSONObject(spec.toString()).put("op", "advertise").put("address", address)
      val result = device.command("bluetooth", args)
      removeAfterTest(address)
      return result
    }

    /** Disconnects [address] from the device's side, as it would going out of range of a link. */
    public fun disconnect(address: String): JSONObject = op("disconnect", address)

    /** Takes [address] out of range: it disconnects and no scan finds it. */
    public fun remove(address: String): JSONObject = op("remove", address)

    /** A connected device's battery level, with `BATTERY_LEVEL_CHANGED`. */
    public fun battery(address: String, level: Int): JSONObject =
      device.command(
        "bluetooth",
        JSONObject().put("op", "battery").put("address", address).put("level", level),
      )

    /** Writes [hex] bytes to the app over [address]'s newest RFCOMM socket. */
    public fun rfcomm(address: String, hex: String): JSONObject =
      device.command(
        "bluetooth",
        JSONObject().put("op", "rfcomm").put("address", address).put("value", hex),
      )

    /** The adapter's state and the devices in range. */
    public fun status(): JSONObject = op("status")

    private fun op(op: String, address: String? = null): JSONObject {
      val args = JSONObject().put("op", op)
      address?.let { args.put("address", it) }
      return device.command("bluetooth", args)
    }

    /**
     * Takes [address] out of range after the test; with [unbond], unpairs it first, since `remove`
     * leaves a bonded device in `getBondedDevices()` and the next test would see it paired.
     */
    private fun removeAfterTest(address: String, unbond: Boolean = false) {
      device.afterTest {
        try {
          if (unbond) op("unbond", address)
        } finally {
          op("remove", address)
        }
      }
    }

    private fun array(values: List<String>): Any {
      val array = JSONArray()
      for (value in values) array.put(value as Any)
      return array
    }
  }

  public companion object {
    private const val HOOKS = "ee.schimke.composeai.simulator.SimulatorHooks"
    private const val BROWSER_PROPERTY = "composeai.simulator.browser"
    private const val BROWSER_NONE = "none"

    private val hook: Method? by lazy {
      try {
        Class.forName(HOOKS, false, SimulatorDevice::class.java.classLoader)
          .getMethod("command", String::class.java)
      } catch (e: ReflectiveOperationException) {
        null
      } catch (e: LinkageError) {
        null
      }
    }

    /** Whether this is a simulator run: the instrumentation runs in the simulator's process. */
    @JvmStatic
    public val isAvailable: Boolean
      get() = hook != null

    private fun channel(): (String) -> String {
      val method =
        hook ?: throw IllegalStateException("not running in the android-simulator: no $HOOKS")
      return { json ->
        try {
          method.invoke(null, json) as String
        } catch (e: InvocationTargetException) {
          throw e.targetException
        }
      }
    }
  }
}

/** A simulator command that failed: its [command] name and the simulator's [error]. */
public class SimulatorCommandException(public val command: String, public val error: String) :
  RuntimeException("$command: $error")
