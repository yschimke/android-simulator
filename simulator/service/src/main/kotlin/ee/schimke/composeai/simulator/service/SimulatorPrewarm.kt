package ee.schimke.composeai.simulator.service

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Converts the APKs sessions will start from **before** anyone starts one, so a launch finds its
 * APK in the converted-APK cache and never pays for dex2jar (up to a minute for a large app).
 *
 * What it keeps warm is [wanted]: every registered app's current APKs and every live PR build's. A
 * pass runs:
 * * when an APK lands ([request]: an upload, a release sync selecting a new version);
 * * shortly after start-up, which also covers a deploy: a new simulator release whose converter
 *   changed invalidates every entry, and this reconverts them before the first visitor does;
 * * every [intervalMillis], which repairs anything the cache pruned.
 *
 * A new PR build does not wait for a pass: [requestFirst] puts its APKs at the head of the queue,
 * ahead of anything a pass queued, because its link is about to be posted on the PR and opened.
 * [isReady] tells the publish workflow when that link will boot without converting.
 *
 * At most [parallelism] conversions run at once, on low-priority threads, so they never take more
 * than that many cores from the boots they share the host with. An APK already converted costs a
 * cache lookup, an APK already queued is not queued twice, and a failed conversion is logged and
 * left for the session that needs it to report.
 */
class SimulatorPrewarm(
  private val runtime: SimulatorRuntime,
  private val wanted: () -> Collection<File>,
  private val intervalMillis: Long = TimeUnit.MINUTES.toMillis(30),
  private val initialDelayMillis: Long = TimeUnit.SECONDS.toMillis(5),
  parallelism: Int = DEFAULT_PARALLELISM,
  private val onLog: (String) -> Unit = System.err::println,
) : AutoCloseable {
  private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor {
    thread(it, "simulator-prewarm")
  }
  /** Conversions in order: a new build's APKs go in at the head ([requestFirst]). */
  private val queue = LinkedBlockingDeque<Runnable>()
  private val threadIds = AtomicInteger()
  private val converters =
    ThreadPoolExecutor(
        parallelism.coerceAtLeast(1),
        parallelism.coerceAtLeast(1),
        0L,
        TimeUnit.MILLISECONDS,
        queue,
      ) {
        thread(it, "simulator-prewarm-convert-${threadIds.incrementAndGet()}")
      }
      // Every worker exists up front, so a conversion put straight on [queue] is always taken.
      .apply { prestartAllCoreThreads() }

  /** An APK queued or converting: asking for it again shares the same conversion. */
  private val inFlight = ConcurrentHashMap<File, FutureTask<Boolean>>()
  /** APKs known converted, with the modification time they were converted at. */
  private val converted = ConcurrentHashMap<File, Long>()
  /** A pass is queued and has not started yet: further requests join it. */
  private val pending = AtomicBoolean(false)

  fun start(): SimulatorPrewarm {
    scheduler.scheduleWithFixedDelay(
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
      scheduler.execute {
        pending.set(false)
        runCatching { pass() }.onFailure { onLog("serve: simulator prewarm: $it") }
      }
    }
      .onFailure { pending.set(false) }
  }

  /**
   * Convert [apks] next, ahead of everything already queued, without waiting for them. An APK a
   * pass had queued moves to the head; one already converting keeps going.
   */
  fun requestFirst(apks: Collection<File>) {
    // No runtime call here: the caller can hold a lock (a build is created under the registry's),
    // and a remote runtime's availability is a round trip. The conversion checks it instead.
    // Reversed, so that after each goes in at the head they run in the order given.
    for (apk in apks.map { it.absoluteFile }.distinct().reversed()) {
      if (apk.isFile) enqueue(apk, first = true)
    }
  }

  /**
   * Whether every one of [apks] has been converted, so a session from them goes straight to
   * booting. Answers from what this prewarm saw, without asking the runtime (which, remotely,
   * hashes the APK); a cache that pruned one since is repaired by the next pass.
   */
  fun isReady(apks: Collection<File>): Boolean =
    apks.isNotEmpty() &&
      apks.all { apk ->
        val file = apk.absoluteFile
        !inFlight.containsKey(file) && converted[file]?.let { it == file.lastModified() } == true
      }

  /** One pass over [wanted], in order, waiting for it; returns how many it converted. */
  internal fun pass(): Int {
    if (runtime.availability() !is SimulatorRuntime.Availability.Ready) return 0
    val tasks =
      wanted()
        .map { it.absoluteFile }
        .distinct()
        .filter { it.isFile }
        .mapNotNull { enqueue(it, first = false) }
    return tasks.count { task -> runCatching { task.get() }.getOrDefault(false) }
  }

  /** Queues [apk] unless it is already; returns its conversion, or null once closed. */
  private fun enqueue(apk: File, first: Boolean): FutureTask<Boolean>? {
    if (converters.isShutdown) return null
    var created: FutureTask<Boolean>? = null
    val task = inFlight.computeIfAbsent(apk) { FutureTask { convert(apk) }.also { created = it } }
    val fresh = created
    if (fresh != null) {
      if (first) queue.offerFirst(fresh) else queue.offerLast(fresh)
    } else if (first && queue.remove(task)) {
      // Queued by a pass and not yet started: it goes to the head instead.
      queue.offerFirst(task)
    }
    return task
  }

  /** Converts [apk] unless it already is; true when this converted it. */
  private fun convert(apk: File): Boolean {
    val began = System.nanoTime()
    try {
      if (!apk.isFile) return false
      if (runtime.availability() !is SimulatorRuntime.Availability.Ready) return false
      val stamp = apk.lastModified()
      if (runtime.isPrepared(apk)) {
        converted[apk] = stamp
        return false
      }
      runtime.prepare(apk)
      converted[apk] = stamp
      onLog(
        "serve: simulator prewarm: converted ${apk.parentFile?.name}/${apk.name} in " +
          "${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)} ms",
      )
      return true
    } catch (e: Exception) {
      onLog("serve: simulator prewarm: ${apk.name}: ${e.message ?: e}")
      return false
    } finally {
      inFlight.remove(apk)
    }
  }

  override fun close() {
    scheduler.shutdownNow()
    converters.shutdownNow()
  }

  companion object {
    /**
     * Conversions at once by default: two, so a new build is not stuck behind another's large APK,
     * while boots keep the rest of the host.
     */
    const val DEFAULT_PARALLELISM = 2

    private fun thread(r: Runnable, name: String) =
      Thread(r, name).apply {
        isDaemon = true
        priority = Thread.MIN_PRIORITY
      }
  }
}
