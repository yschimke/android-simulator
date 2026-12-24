package ee.schimke.composeai.simulator.service

import java.lang.management.ManagementFactory
import kotlinx.serialization.Serializable

/** This service's own build: its version, from the jar's manifest, and how long it has run. */
internal object SimulatorServiceInfo {
  /** The release this service was built as, or `dev` when run from classes (tests, IDE). */
  val version: String = SimulatorServiceInfo::class.java.`package`?.implementationVersion ?: "dev"

  /** How long this JVM has run, from its start rather than from this object's first use. */
  val uptimeSeconds: Long
    get() = ManagementFactory.getRuntimeMXBean().uptime / 1000

  /** The release's page on GitHub; null for a snapshot or a local build. */
  val releaseUrl: String? =
    if (Regex("""\d+\.\d+\.\d+""").matches(version)) {
      "https://github.com/yschimke/android-simulator/releases/tag/v$version"
    } else null
}

@Serializable
data class SimulatorPoolStatusV1(
  val configured: Map<String, Int> = emptyMap(),
  val idle: Map<String, Int> = emptyMap(),
  val hits: Long = 0,
  val misses: Long = 0,
)

@Serializable
data class SimulatorRuntimeStatusV1(
  val javaVersion: Int? = null,
  val dexTranslator: String = "apksim",
  val aotCache: String? = null,
  val aotCacheBytes: Long? = null,
  val flatFramework: String? = null,
  val flatFrameworkBytes: Long? = null,
  val pool: SimulatorPoolStatusV1? = null,
)

@Serializable
data class SimulatorRecentLaunchV1(
  val mode: String,
  val outcome: String,
  val totalMs: Long,
  val pooled: Boolean? = null,
  val dexTranslator: String? = null,
  val singleShadowMap: Boolean? = null,
  val aotCache: Boolean? = null,
  val flatFramework: Boolean? = null,
  val queuedMs: Long? = null,
  val startingMs: Long? = null,
  val convertingMs: Long? = null,
  val bindWaitMs: Long? = null,
  val sandboxMs: Long? = null,
  val applicationMs: Long? = null,
  val firstActivityMs: Long? = null,
  val setupMs: Long? = null,
  val dexInitMs: Long? = null,
  val dexDiskHits: Int? = null,
  val dexTranslated: Int? = null,
  val dexTranslateMs: Long? = null,
  val error: String? = null,
)

/** `GET /status.json`: what a monitor needs to know about this service, and nothing about apps. */
@Serializable
internal data class SimulatorStatusV1(
  val schema: String = "android-simulator/status/v1",
  val version: String,
  /** `ok`, `degraded` (the simulator cannot start sessions now) or `disabled`. */
  val status: String,
  val uptimeSeconds: Long,
  val simulator: SimulatorServiceStatusV1,
  /** Sessions by stage ([SimulatorStage.id]), ended ones left out. */
  val sessions: Map<String, Int>,
  /** The Android API levels a device may run. */
  val sdks: List<Int>,
  /** What else can run an app here ([SimulatorRuntime.backends]), with why one cannot now. */
  val backends: List<SimulatorBackendV1> = emptyList(),
  val jvm: SimulatorJvmStatusV1,
  val runtime: SimulatorRuntimeStatusV1? = null,
  val recentLaunches: List<SimulatorRecentLaunchV1> = emptyList(),
)

@Serializable
internal data class SimulatorJvmStatusV1(
  val heapUsedBytes: Long,
  val heapCommittedBytes: Long,
  val heapMaxBytes: Long,
  val nonHeapUsedBytes: Long,
  val gcCount: Long,
  val gcTimeMillis: Long,
  val threads: Int,
  val processors: Int,
) {
  companion object {
    fun now(): SimulatorJvmStatusV1 {
      val memory = ManagementFactory.getMemoryMXBean()
      val gcs = ManagementFactory.getGarbageCollectorMXBeans()
      return SimulatorJvmStatusV1(
        heapUsedBytes = memory.heapMemoryUsage.used,
        heapCommittedBytes = memory.heapMemoryUsage.committed,
        heapMaxBytes = memory.heapMemoryUsage.max,
        nonHeapUsedBytes = memory.nonHeapMemoryUsage.used,
        gcCount = gcs.sumOf { it.collectionCount.coerceAtLeast(0) },
        gcTimeMillis = gcs.sumOf { it.collectionTime.coerceAtLeast(0) },
        threads = ManagementFactory.getThreadMXBean().threadCount,
        processors = Runtime.getRuntime().availableProcessors(),
      )
    }
  }
}

/** Every page's footer: the service's version, linked to its release, and its status page. */
internal fun simulatorFooter(): String {
  val version = SimulatorServiceInfo.version
  val shown = if (version == "dev") "dev build" else "v${html(version)}"
  val linked =
    SimulatorServiceInfo.releaseUrl?.let { """<a href="${html(it)}">$shown</a>""" } ?: shown
  return """<footer class="sim-footer muted">Android simulator $linked · <a href="/status">Status</a></footer>"""
}

/** `GET /status`: [status] for a person, with the JSON and health-check endpoints linked. */
internal fun simulatorStatusBody(status: SimulatorStatusV1): String {
  val sim = status.simulator
  val badge =
    when (status.status) {
      "ok" -> """<span class="badge ok">● ok</span>"""
      "disabled" -> """<span class="badge">○ disabled</span>"""
      else ->
        """<span class="badge warn" title="${html(sim.reason.orEmpty())}">⚠ ${html(status.status)}</span>"""
    }
  fun stat(key: String, value: String, meter: String = "") =
    """<div class="stat"><div class="key">${html(key)}</div><div class="val">$value</div>$meter</div>"""
  fun meter(used: Long, max: Long, label: String): String {
    if (max <= 0) return ""
    val pct = (used * 100.0 / max).coerceIn(0.0, 100.0)
    return """<div class="meter" role="img" aria-label="${html(label)}"><span style="width:${"%.1f".format(java.util.Locale.ROOT, pct)}%"></span></div>"""
  }
  val sessionsLine =
    if (status.sessions.isEmpty()) "none"
    else status.sessions.entries.joinToString(" · ") { (stage, n) -> "$n ${html(stage)}" }
  val jvm = status.jvm
  val rt = status.runtime
  val runtimeStats =
    if (rt == null) emptyList()
    else
      buildList {
        val parts = buildList {
          rt.javaVersion?.let { add("JDK $it") }
          add("DEX: ${rt.dexTranslator}")
          rt.aotCache?.let { name ->
            val size = rt.aotCacheBytes?.let { " (${mb(it)})" }.orEmpty()
            add("AOT: $name$size")
          } ?: add("AOT: none")
          rt.flatFramework?.let { name ->
            val size = rt.flatFrameworkBytes?.let { " (${mb(it)})" }.orEmpty()
            add("Flat: $name$size")
          }
        }
        add(stat("Runtime", html(parts.joinToString(" · "))))
        rt.pool?.let { pool ->
          val slots =
            if (pool.configured.isEmpty()) "disabled"
            else
              pool.configured.entries.joinToString(" · ") { (dev, cap) ->
                "$dev ${pool.idle[dev] ?: 0}/$cap"
              }
          val totals = "${pool.hits} hits · ${pool.misses} misses"
          add(stat("JVM pool", html("$slots ($totals)")))
        }
      }
  val stats =
    (listOf(
        stat(
          "Simulator",
          if (!sim.enabled) "disabled"
          else if (sim.available) "ready"
          else "unavailable" + (sim.reason?.let { ": ${html(it)}" } ?: ""),
        ),
        stat(
          "Running sessions",
          "${sim.activeSessions} / ${sim.maxSessions}",
          meter(
            sim.activeSessions.toLong(),
            sim.maxSessions.toLong(),
            "${sim.activeSessions} of ${sim.maxSessions}",
          ),
        ),
        stat("Sessions", sessionsLine),
        stat("Android API levels", html(status.sdks.joinToString(", ").ifEmpty { "none" })),
      ) +
        status.backends.map {
          stat(
            "Backend: ${it.id}",
            html(it.unavailable?.let { why -> "unavailable: $why" } ?: "ready"),
          )
        } +
        runtimeStats +
        listOf(
          stat(
            "Heap",
            "${mb(jvm.heapUsedBytes)} / ${mb(jvm.heapMaxBytes)}",
            meter(jvm.heapUsedBytes, jvm.heapMaxBytes, "heap in use"),
          ),
          stat("Threads", "${jvm.threads} · ${jvm.processors} CPUs"),
          stat("GC", "${jvm.gcCount} collections · ${jvm.gcTimeMillis / 1000}s"),
          stat("Uptime", uptime(status.uptimeSeconds)),
        ))
      .joinToString("")
  val recentSection =
    if (status.recentLaunches.isEmpty()) ""
    else {
      val rows =
        status.recentLaunches.joinToString("") { r ->
          val mode = buildList {
            add(if (r.pooled == true) "pooled" else "cold")
            r.dexTranslator?.let { add(it) }
            if (r.aotCache == true) add("AOT")
            if (r.flatFramework == true) add("flat")
          }
            .joinToString(" · ")
          val phases = buildList {
            r.queuedMs?.takeIf { it > 0 }?.let { add("queue ${ms(it)}") }
            r.startingMs?.takeIf { it > 0 }?.let { add("start ${ms(it)}") }
            r.convertingMs?.takeIf { it > 0 }?.let { add("convert ${ms(it)}") }
            r.bindWaitMs?.takeIf { it > 0 }?.let { add("wait ${ms(it)}") }
            r.sandboxMs?.let { add("sandbox ${ms(it)}") }
            r.applicationMs?.let { add("app ${ms(it)}") }
            r.firstActivityMs?.let { add("ui ${ms(it)}") }
            r.setupMs?.takeIf { it > 0 }?.let { add("setup ${ms(it)}") }
          }
            .joinToString(", ")
          val dex =
            if (r.dexDiskHits != null || r.dexTranslated != null) {
              val timing = buildList {
                r.dexInitMs?.let { add("init ${ms(it)}") }
                r.dexTranslateMs?.let { add("trans ${ms(it)}") }
              }
                .joinToString(", ")
              "${r.dexDiskHits ?: 0} hits / ${r.dexTranslated ?: 0} translated" +
                (if (timing.isEmpty()) "" else " ($timing)")
            } else "—"
          val outcomeText = r.error?.let { "${r.outcome} ($it)" } ?: r.outcome
          """<tr><td>${html(r.mode)}</td><td>${html(outcomeText)}</td><td>${html(mode)}</td><td>${ms(r.totalMs)}</td><td>${html(phases.ifEmpty { "—" })}</td><td>${html(dex)}</td></tr>"""
        }
      """<section class="recent-launches"><h2>Recent launches</h2><table><thead><tr><th>Mode</th><th>Outcome</th><th>Path</th><th>Total</th><th>Phases</th><th>DEX cache</th></tr></thead><tbody>$rows</tbody></table></section>"""
    }
  val version =
    SimulatorServiceInfo.releaseUrl?.let {
      """<a href="${html(it)}">v${html(status.version)}</a>"""
    } ?: html(status.version)
  return """
<main class="sim page status">
  <header class="bar"><a class="muted" href="/">All apps</a><strong>Server status</strong>$badge</header>
  <p class="muted">Android simulator $version · <a href="/status.json">/status.json</a> · <a href="/version">/version</a> · <a href="/healthz">/healthz</a></p>
  <div class="stats">$stats</div>
  $recentSection
</main>"""
}

private fun ms(millis: Long): String =
  if (millis >= 1_000) "%.2fs".format(java.util.Locale.ROOT, millis / 1000.0) else "${millis}ms"

private fun mb(bytes: Long): String =
  if (bytes < 0) "?" else "%.0f MB".format(java.util.Locale.ROOT, bytes / (1024.0 * 1024.0))

private fun uptime(seconds: Long): String {
  val d = seconds / 86_400
  val h = seconds % 86_400 / 3_600
  val m = seconds % 3_600 / 60
  return when {
    d > 0 -> "${d}d ${h}h"
    h > 0 -> "${h}h ${m}m"
    else -> "${m}m ${seconds % 60}s"
  }
}
