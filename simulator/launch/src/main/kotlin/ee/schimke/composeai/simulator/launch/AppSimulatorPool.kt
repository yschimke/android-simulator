package ee.schimke.composeai.simulator.launch

import ee.schimke.composeai.simulator.launch.sandbox.SandboxPolicy
import java.io.Closeable
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Simulator JVMs started before their app is known, kept for the launches that can use one: each
 * has built Robolectric's sandbox for its [Key]'s API level and device and loaded the framework's
 * classes, about half of a launch, and is given its app when [AppSimulatorLauncher.start] takes it.
 *
 * Only what a JVM reads before it has its app is fixed by its [Key]; the rest of a launch (its
 * display, network, location, the data it restores) is set when it is bound. A launch the pool
 * cannot serve starts its JVM as before: more than one app or device, an app of several processes,
 * a watch face, plugins, or a key the pool does not keep.
 *
 * Sandboxed, each pooled JVM runs in a jail of its own, made from [host]'s sandbox before its app
 * is known: a launch whose sandbox differs (another workDir, other reads) is not served. The app's
 * files are linked into the jail's slot ([AppSimulatorSandbox.pooledSimulator]) at the bind, and
 * its network, the launch's own sandbox's, is set up then.
 *
 * An idle JVM holds about 250 MB. One is started at a time, and a key whose JVMs keep ending before
 * they are used stops being refilled.
 */
public class AppSimulatorPool(
  private val host: AppSimulatorHost,
  /** How many idle JVMs to keep for each key. */
  public val sizes: Map<Key, Int>,
  private val onLog: (String) -> Unit = {},
  /** How long after a JVM is taken its replacement starts: after the launch it serves is ready. */
  private val refillDelayMillis: Long = DEFAULT_REFILL_DELAY_MILLIS,
) : Closeable {

  /** What a pooled JVM is fixed to: what it reads as its sandbox is built. */
  public data class Key(
    val device: AppSimulatorDevice,
    val sdk: Int = AppSimulatorLaunch.DEFAULT_SDK,
    /** [AppSimulatorLaunch.webview]. */
    val webview: String? = null,
    /** [AppSimulatorLaunch.maxHeap]; null is [SimulatorJvm.defaultMaxHeap]. */
    val maxHeap: String? = null,
  )

  /** A pooled JVM, its stderr read since it started, and its jail. */
  internal class Jvm(
    val key: Key,
    val process: Process,
    val jail: AppSimulatorSandbox.Jail?,
    val stderr: StderrTail,
  )

  /** Snapshot of pool sizing, ready idle JVMs, and take hit/miss counts. */
  public data class Stats(
    val configured: Map<Key, Int>,
    val idle: Map<Key, Int>,
    val hits: Long,
    val misses: Long,
  )

  private val idle = sizes.keys.associateWith { ArrayDeque<Jvm>() }
  private val failures = sizes.keys.associateWith { java.util.concurrent.atomic.AtomicInteger() }
  private val hits = java.util.concurrent.atomic.AtomicLong()
  private val misses = java.util.concurrent.atomic.AtomicLong()
  @Volatile private var closed = false
  private val filler = Executors.newSingleThreadScheduledExecutor {
    Thread(it, "app-simulator-pool").apply { isDaemon = true }
  }

  /** Starts filling the pool, in the background. */
  public fun start(): AppSimulatorPool = apply { sizes.keys.forEach { refill(it) } }

  /** How many JVMs each key has waiting. */
  public fun idle(): Map<Key, Int> = idle.mapValues { (_, jvms) ->
    synchronized(jvms) { jvms.count { it.process.isAlive } }
  }

  /** Current configured sizes, ready idle JVMs, and cumulative take hits/misses. */
  public fun stats(): Stats = Stats(sizes, idle(), hits.get(), misses.get())

  /**
   * A JVM for [key] whose jail is [sandbox]'s (null for none), or null when the pool has none.
   * Taking one starts its replacement, once the launch it serves has had time to be ready.
   */
  internal fun take(key: Key, sandbox: AppSimulatorSandbox?): Jvm? {
    if (closed || !compatible(sandbox)) {
      misses.incrementAndGet()
      return null
    }
    val jvms =
      idle[key]
        ?: run {
          misses.incrementAndGet()
          return null
        }
    val jvm =
      synchronized(jvms) {
        while (jvms.isNotEmpty()) {
          val next = jvms.removeFirst()
          if (next.process.isAlive) return@synchronized next
          discard(next)
        }
        null
      }
    if (jvm != null) hits.incrementAndGet() else misses.incrementAndGet()
    // Later, not now: the launch it serves is the one waited on, and a JVM preparing beside it
    // would take the cores it needs.
    refill(key, after = refillDelayMillis)
    return jvm
  }

  /** Whether a launch on [sandbox] may use this pool's JVMs, jailed by [host]'s sandbox. */
  private fun compatible(sandbox: AppSimulatorSandbox?): Boolean {
    val own = host.sandbox
    if (own == null || sandbox == null) return own == null && sandbox == null
    return sandbox.sandbox == own.sandbox &&
      sandbox.workDir.absoluteFile == own.workDir.absoluteFile &&
      sandbox.read == own.read &&
      sandbox.environment == own.environment
  }

  private fun refill(key: Key, after: Long = 0) {
    if (closed) return
    runCatching { filler.schedule({ fill(key) }, after, TimeUnit.MILLISECONDS) }
  }

  private fun fill(key: Key) {
    val jvms = idle.getValue(key)
    while (!closed) {
      val alive = synchronized(jvms) { jvms.count { it.process.isAlive } }
      if (alive >= sizes.getValue(key)) return
      if (failures.getValue(key).get() >= MAX_FAILURES) {
        return
      }
      val jvm =
        try {
          spawn(key)
        } catch (e: Exception) {
          failures.getValue(key).incrementAndGet()
          onLog("app-simulator pool: cannot start a $key JVM: ${e.message}")
          continue
        }
      synchronized(jvms) { if (closed) discard(jvm) else jvms.addLast(jvm) }
      // One that ends before it is used is a failure: after a few, the key is no longer refilled.
      jvm.process.onExit().thenRun {
        val dropped = synchronized(jvms) { jvms.remove(jvm) }
        if (dropped) {
          discard(jvm)
          if (failures.getValue(key).incrementAndGet() >= MAX_FAILURES) {
            onLog(
              "app-simulator pool: $key JVMs keep ending before they are used; not refilled: " +
                jvm.stderr.lines().takeLast(5).joinToString(" | "),
            )
          } else refill(key)
        }
      }
      // Paced: one JVM preparing at a time, so a refill does not compete with the launch it is
      // replacing for more than one core's worth.
      jvm.process.waitFor(PREPARE_PACE_SECONDS, TimeUnit.SECONDS)
    }
  }

  private fun spawn(key: Key): Jvm {
    val (environment, reason) = AppSimulatorLauncher.resolveEnvironment(host = host)
    checkNotNull(environment) { reason ?: "the simulator is unavailable" }
    val jail = host.sandbox?.pooledSimulator()
    try {
      val robolectric = AppSimulatorLauncher.robolectricProperties(environment, host, key.sdk)
      val mavenDir =
        if (jail != null && robolectric.isEmpty()) AppSimulatorLauncher.robolectricMavenDir()
        else null
      val properties =
        jail?.properties.orEmpty() +
          (mavenDir?.let {
            mapOf(
              AppSimulatorLauncher.MAVEN_REPO_PROPERTY to
                AppSimulatorLauncher.mavenRepository(it).path,
            )
          } ?: emptyMap())
      val command = AppSimulatorLauncher.pooledCommand(environment, key, robolectric, properties)
      val jailed =
        jail?.wrap(
          command,
          reads =
            setOfNotNull(
              SandboxPolicy.jdkOf(environment.java),
              environment.androidJar,
              mavenDir,
              robolectric["robolectric.dependency.dir"]?.let(::File),
            ) +
              environment.simulatorJars +
              environment.robolectricJars +
              environment.bionicRuntimeJars +
              // Host builds of native libraries, for any app: they are only known at the bind.
              AppSimulatorLauncher.nativeRoots(host) +
              AppSimulatorLauncher.fontReads(host) +
              // Project Leyden AOT / Dynamic AppCDS archive, if active on this JVM command.
              SimulatorJvm.archiveReadFiles(command),
        ) ?: command
      val process = host.processBuilder(jailed).redirectError(ProcessBuilder.Redirect.PIPE).start()
      val stderr = StderrTail(AppSimulatorLauncher.STDERR_LINES)
      Thread(
          {
            runCatching {
              process.errorStream.use {
                BoundedLines.read(it, AppSimulatorLauncher.STDERR_LINE_BYTES, truncate = true) {
                  line ->
                  stderr.add(line)
                }
              }
            }
          },
          "app-simulator-pool-err",
        )
        .apply { isDaemon = true }
        .start()
      return Jvm(key, process, jail, stderr)
    } catch (e: Throwable) {
      jail?.let { runCatching { it.close() } }
      throw e
    }
  }

  private fun discard(jvm: Jvm) {
    // Its stdin closing ends a pooled JVM; one that does not is killed.
    runCatching { jvm.process.outputStream.close() }
    if (!runCatching { jvm.process.waitFor(5, TimeUnit.SECONDS) }.getOrDefault(false)) {
      jvm.process.descendants().forEach { it.destroyForcibly() }
      jvm.process.destroyForcibly()
      runCatching { jvm.process.waitFor(5, TimeUnit.SECONDS) }
    }
    jvm.jail?.let { runCatching { it.close() } }
  }

  override fun close() {
    closed = true
    filler.shutdownNow()
    for (jvms in idle.values) {
      val all = synchronized(jvms) { jvms.toList().also { jvms.clear() } }
      all.forEach(::discard)
    }
  }

  internal companion object {
    /** JVMs of a key that end before they are used, after which it is not refilled. */
    const val MAX_FAILURES = 3

    /** A launch on a pooled JVM is ready in 2 to 3 s: its replacement starts after that. */
    const val DEFAULT_REFILL_DELAY_MILLIS = 10_000L

    /** How long a refill waits for one JVM before it starts the next. */
    const val PREPARE_PACE_SECONDS = 5L
  }
}
