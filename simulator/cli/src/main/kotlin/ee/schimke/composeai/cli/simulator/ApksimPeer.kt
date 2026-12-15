package ee.schimke.composeai.cli.simulator

import java.io.File

/**
 * An apksim device on the launch's Wearable Data Layer hub (`--backend <device>=apksim
 * --experimental`): the app runs in the Android CLI's `android apksim`, and
 * `:simulator-apksim-peer` (the distribution's `lib-apksim/apksim-peer.jar`) puts the simulator's
 * own `DataLayer` in front of the app's Play services, paired through the same `DataLayerHub` as
 * the Robolectric devices.
 *
 * Experimental, and gated on [FLAG]: it relies on undocumented apksim internals (its launcher's
 * `--set` keys `classpath`, `main_class` and `sysprop`, `com.droidsim.Bootstrap.main`, the
 * framework's `ActivityManager` singleton and `DexPathList`) and may break on any `android update`.
 */
internal object ApksimPeer {
  const val FLAG = "--experimental"

  /** `:simulator-apksim-peer`'s entry point, droidsim's `main_class`. */
  const val MAIN = "ee.schimke.composeai.simulator.apksim.PeerBoot"

  const val JAR = "apksim-peer.jar"

  /** Names the peer jar instead of this distribution's `lib-apksim/` (a development checkout). */
  const val JAR_ENV = "ANDROID_SIMULATOR_APKSIM_PEER"

  /** `apksim-bridge`'s flags for the hub; `launch` passes them for an `--experimental` device. */
  const val HUB_FLAG = "--data-layer-hub"
  const val NODE_FLAG = "--data-layer-node"
  const val NAME_FLAG = "--data-layer-name"

  val WARNING: String =
    "compose-preview android-simulator: $FLAG: an apksim device joins the Wearable Data Layer " +
      "through undocumented apksim internals; it may break on any `android update`. Do not rely " +
      "on it."

  /**
   * Why [apksimDevices] may not run in a launch of [devices], [watches] among them, or null when
   * they may. A launch with a watch and another device is a Wear pairing: an apksim device in it
   * joins the Data Layer hub, which needs [FLAG]. Without a watch (a phone and a tablet) an apksim
   * device runs beside the others on no hub, as without the flag.
   */
  fun refusal(
    apksimDevices: Collection<String>,
    devices: Collection<String>,
    watches: Collection<String>,
    experimental: Boolean,
  ): String? {
    if (experimental || apksimDevices.isEmpty() || !pairs(devices, watches)) return null
    val device = apksimDevices.first()
    val others = devices.filter { it != device }
    return "--backend $device=apksim pairs $device with ${others.joinToString()} only with $FLAG " +
      "(it relies on undocumented apksim internals and may break on any `android update`)"
  }

  /** Whether a launch of [devices], [watches] among them, pairs a watch with another device. */
  fun pairs(devices: Collection<String>, watches: Collection<String>): Boolean =
    devices.size > 1 && watches.any { it in devices }

  /** `apksim-bridge`'s flags putting a device on the hub at [hub] as [nodeId] named [name]. */
  fun bridgeFlags(hub: String, nodeId: String, name: String): List<String> =
    listOf(HUB_FLAG, hub, NODE_FLAG, nodeId, NAME_FLAG, name)

  /**
   * The `android apksim` run flags for `apksim-bridge`'s [args]: none without [HUB_FLAG], else the
   * peer jar as droidsim's `main_class` and the hub, node and name as the system properties the
   * shared Data Layer reads.
   */
  fun runFlags(args: List<String>, jar: () -> File = ::peerJar): List<String> {
    val hub = args.valueOf(HUB_FLAG) ?: return emptyList()
    val node =
      args.valueOf(NODE_FLAG) ?: throw IllegalArgumentException("$HUB_FLAG needs $NODE_FLAG")
    val name = args.valueOf(NAME_FLAG) ?: node
    return runFlags(jar(), hub, node, name)
  }

  fun runFlags(jar: File, hub: String, node: String, name: String): List<String> = buildList {
    // The engine's own default classpath, after the peer: Bootstrap stays droidsim's.
    set("classpath = ${jar.absolutePath}:\${SYSROOT}/system/framework/droidsim-bootstrap.jar")
    set("main_class = $MAIN")
    set("sysprop = composeai.simulator.datalayer.hub=$hub")
    set("sysprop = composeai.simulator.datalayer.node=$node")
    set("sysprop = composeai.simulator.datalayer.name=$name")
  }

  private fun MutableList<String>.set(line: String) {
    add("--set")
    add(line)
  }

  /** The peer jar: [JAR_ENV], else this distribution's `lib-apksim/`. */
  fun peerJar(): File {
    System.getenv(JAR_ENV)
      ?.takeIf { it.isNotBlank() }
      ?.let { path ->
        return File(path).also { require(it.isFile) { "$JAR_ENV names $it, which is not a file" } }
      }
    return SimulatorRuntimeSupport.locateSidecarJars("lib-apksim").firstOrNull { it.name == JAR }
      ?: throw IllegalArgumentException(
        "this install has no lib-apksim/$JAR, which an $FLAG apksim device runs (looked in " +
          "${SimulatorRuntimeSupport.sidecarSearchDescription("lib-apksim")})",
      )
  }

  private fun List<String>.valueOf(flag: String): String? =
    indexOf(flag).takeIf { it >= 0 }?.let { getOrNull(it + 1) }
}
