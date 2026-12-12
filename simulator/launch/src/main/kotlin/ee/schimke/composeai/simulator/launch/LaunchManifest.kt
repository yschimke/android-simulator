package ee.schimke.composeai.simulator.launch

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * `sim-launch/1` (docs/schema/sim-launch.schema.json): how one node of a device is wired, as one
 * document. The launchers build it for each simulator JVM and pass it on as the `-D` properties the
 * JVM reads ([properties]); a host that is not a simulator JVM (a peer in another language, a world
 * of another implementation) reads the document itself ([toJson], [parse]).
 *
 * [address] is the node's address on its device bus: its package, or its process's name
 * (`<package>:<name>`) for one of the app's other processes.
 */
public data class LaunchManifest(
  /** The node's app. */
  public val packageName: String,
  /** Its device: `phone`, `watch`, …. */
  public val device: String,
  /** The device bus it joins, with the device's other apps; null for an app alone on its device. */
  public val bus: Bus? = null,
  /** The app's processes, when it has several; null when it has one. */
  public val processes: Processes? = null,
  /** The pair's Data Layer it joins; null for a device with no paired device. */
  public val dataLayer: DataLayer? = null,
) {

  /** Its address on the device bus. */
  public val address: String
    get() = processes?.own ?: packageName

  /** What joins it to its device's other apps. */
  public data class Bus(
    /** The hub: its loopback port, or its Unix socket's absolute path. */
    public val hub: String,
    /** The device's other apps' APKs: each app reads the others' manifests. */
    public val peers: List<File> = emptyList(),
    /** The `/sdcard` the device's apps share. */
    public val sdcard: File? = null,
    /** It starts in the background, with no activity: every app but the device's first. */
    public val background: Boolean = false,
    /** Every app's components run in its one JVM (`--one-process`). */
    public val oneProcess: Boolean = false,
    /** The device has a world (`--world`), at the bus's `android`. */
    public val world: Boolean = false,
  ) {
    public fun properties(): Map<String, String> = buildMap {
      put(SimulatorJvm.PROPERTY_DEVICE_BUS, hub)
      if (oneProcess) put(SimulatorJvm.PROPERTY_DEVICE_ONE_PROCESS, "true")
      put(SimulatorJvm.PROPERTY_DEVICE_PEERS, peers.joinToString(File.pathSeparator) { it.path })
      sdcard?.let { put(SimulatorJvm.PROPERTY_DEVICE_SDCARD, it.path) }
      if (background) {
        put(SimulatorJvm.PROPERTY_NO_LAUNCH, "true")
        put(SimulatorJvm.PROPERTY_DEVICE_BACKGROUND, "true")
      }
      if (world) put(PROPERTY_WORLD, "true")
    }
  }

  /** What makes a node one of an app's processes. */
  public data class Processes(
    /** All of them, its default one first. */
    public val all: List<String>,
    /**
     * This node's (`<package>:<name>`, as the manifest resolves it), or null for the default one.
     */
    public val own: String?,
    /** The data directory they share. */
    public val data: File,
  ) {
    public fun properties(): Map<String, String> = buildMap {
      put(SimulatorJvm.PROPERTY_PROCESSES, all.joinToString(","))
      put(SimulatorJvm.PROPERTY_PROCESS_DATA, data.path)
      if (own != null) {
        put(SimulatorJvm.PROPERTY_PROCESS, own)
        put(SimulatorJvm.PROPERTY_NO_LAUNCH, "true")
        put(SimulatorJvm.PROPERTY_DEVICE_BACKGROUND, "true")
      }
    }
  }

  /** What pairs it through a [DataLayerHub]. */
  public data class DataLayer(
    /** The hub: its loopback port, or its Unix socket's absolute path. */
    public val hub: String,
    /** Its node id: `<device>-sim`. */
    public val node: String,
    /** Its display name. */
    public val name: String,
  ) {
    public fun properties(): Map<String, String> =
      mapOf(
        SimulatorJvm.PROPERTY_DATALAYER_HUB to hub,
        SimulatorJvm.PROPERTY_DATALAYER_NODE to node,
        SimulatorJvm.PROPERTY_DATALAYER_NAME to name,
      )

    public companion object {
      /** The pairing of [device] at the hub at [hub], named as the simulators name it. */
      public fun of(hub: String, device: String): DataLayer =
        DataLayer(hub, "$device-sim", "Simulated ${device.replaceFirstChar { it.uppercase() }}")
    }
  }

  /** The `-D` properties a simulator JVM reads it from. */
  public fun properties(): Map<String, String> =
    bus?.properties().orEmpty() +
      processes?.properties().orEmpty() +
      dataLayer?.properties().orEmpty()

  /** As `sim-launch/1`'s document. */
  public fun toJson(): JsonObject = buildJsonObject {
    put("protocol", PROTOCOL)
    put("address", address)
    put("package", packageName)
    put("device", device)
    bus?.let { bus ->
      put(
        "bus",
        buildJsonObject {
          put("hub", bus.hub)
          put("peers", JsonArray(bus.peers.map { JsonPrimitive(it.path) }))
          bus.sdcard?.let { put("sdcard", it.path) }
          put("background", bus.background)
          put("oneProcess", bus.oneProcess)
          put("world", bus.world)
        },
      )
    }
    processes?.let { processes ->
      put(
        "processes",
        buildJsonObject {
          put("all", JsonArray(processes.all.map(::JsonPrimitive)))
          processes.own?.let { put("own", it) }
          put("data", processes.data.path)
        },
      )
    }
    dataLayer?.let { dataLayer ->
      put(
        "dataLayer",
        buildJsonObject {
          put("hub", dataLayer.hub)
          put("node", dataLayer.node)
          put("name", dataLayer.name)
        },
      )
    }
  }

  /** [toJson], written to [file] for a host to read. */
  public fun writeTo(file: File): File = file.apply { writeText(toJson().toString()) }

  public companion object {
    public const val PROTOCOL: String = "sim-launch/1"

    /** The world's property: the device has one, at its bus's `android`. */
    public const val PROPERTY_WORLD: String = "composeai.simulator.world"

    /** The manifest [json] describes; throws IllegalArgumentException for another protocol. */
    public fun parse(json: String): LaunchManifest {
      val o = Json.parseToJsonElement(json).jsonObject
      val protocol = o["protocol"]?.jsonPrimitive?.content
      require(protocol == PROTOCOL) { "not a $PROTOCOL manifest: $protocol" }
      fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
      fun JsonObject.flag(key: String) = this[key]?.jsonPrimitive?.boolean ?: false
      return LaunchManifest(
        packageName = o.string("package"),
        device = o.string("device"),
        bus =
          o["bus"]?.jsonObject?.let { b ->
            Bus(
              hub = b.string("hub"),
              peers = b["peers"]?.jsonArray?.map { File(it.jsonPrimitive.content) }.orEmpty(),
              sdcard = b["sdcard"]?.jsonPrimitive?.content?.let(::File),
              background = b.flag("background"),
              oneProcess = b.flag("oneProcess"),
              world = b.flag("world"),
            )
          },
        processes =
          o["processes"]?.jsonObject?.let { p ->
            Processes(
              all = p.getValue("all").jsonArray.map { it.jsonPrimitive.content },
              own = p["own"]?.jsonPrimitive?.content,
              data = File(p.string("data")),
            )
          },
        dataLayer =
          o["dataLayer"]?.jsonObject?.let { d ->
            DataLayer(d.string("hub"), d.string("node"), d.string("name"))
          },
      )
    }
  }
}
