package ee.schimke.composeai.simulator.service

import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Converts the APKs sessions will start from **before** anyone starts one, so a launch finds its
 * APK in the converted-APK cache and never pays for dex2jar (up to a minute for a large app).
 *
 * What it keeps warm is [wanted]: every registered app's current APKs and every live PR build's. A
 * pass runs:
 * * when an APK lands ([request]: an upload, a release sync selecting a new version, a new build);
 * * shortly after start-up, which also covers a deploy: a new simulator release whose converter
 *   changed invalidates every entry, and this reconverts them before the first visitor does;
 * * every [intervalMillis], which repairs anything the cache pruned.
 *
 * A pass converts one APK at a time on its own thread, so it never takes more than one core from
 * the boots it shares the host with, and an APK already converted costs a cache lookup. A failed
 * conversion is logged and left for the session that needs it to report.
 */
class SimulatorPrewarm(
  private val runtime: SimulatorRuntime,
  private val wanted: () -> Collection<File>,
  private val intervalMillis: Long = TimeUnit.MINUTES.toMillis(30),
  private val initialDelayMillis: Long = TimeUnit.SECONDS.toMillis(5),
  private val onLog: (String) -> Unit = System.err::println,
) : AutoCloseable {
  private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
    Thread(r, "simulator-prewarm").apply {
      isDaemon = true
      priority = Thread.MIN_PRIORITY
    }
  }
  /** A pass is queued and has not started yet: further requests join it. */
  private val pending = AtomicBoolean(false)

  fun start(): SimulatorPrewarm {
    executor.scheduleWithFixedDelay(
      ::request,
      initialDelayMillis,
      intervalMillis,
      TimeUnit.MILLISECONDS,
    )
    return this
  }

  /** Run a pass soon. Requests made before it starts are one pass. */
  fun request() {
    if (!pending.compareAndSet(false, true)) return
    runCatching {
      executor.execute {
        pending.set(false)
        runCatching { pass() }.onFailure { onLog("serve: simulator prewarm: $it") }
      }
    }
      .onFailure { pending.set(false) }
  }

  /** One pass over [wanted], in order; returns how many it converted. */
  internal fun pass(): Int {
    if (runtime.availability() !is SimulatorRuntime.Availability.Ready) return 0
    var converted = 0
    for (apk in wanted().map { it.absoluteFile }.distinct()) {
      if (executor.isShutdown) break
      if (!apk.isFile) continue
      val began = System.nanoTime()
      try {
        if (runtime.isPrepared(apk)) continue
        runtime.prepare(apk)
        converted++
        onLog(
          "serve: simulator prewarm: converted ${apk.name} in " +
            "${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)} ms",
        )
      } catch (e: Exception) {
        onLog("serve: simulator prewarm: ${apk.name}: ${e.message ?: e}")
      }
    }
    return converted
  }

  override fun close() {
    executor.shutdownNow()
  }
}
