package ee.schimke.composeai.simulator;

import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.TaskCompletionSource;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * How the simulator's Wearable clients complete the {@code Task}s they hand the app: posted to the
 * main looper, so a task is never complete when the app gets it and can never overtake the current
 * main-thread turn (such as Horologist's {@code DataLayerViewModel} init) even if the OS
 * deschedules the main thread before {@code await()}.
 *
 * <p>When {@link #onMainWithUnblock(Executor, Thread)} is used, a background daemon thread watches
 * pending tasks and drains them off the main looper only if the main thread parks ({@link
 * Thread.State#WAITING} / {@link Thread.State#TIMED_WAITING}) without pumping its looper — for
 * example {@code runBlocking { dataClient.putDataItem(...).await() }} inside {@code
 * TileService.onTileAddEvent}. Play services' own {@code TaskExecutors.MAIN_THREAD} still
 * dispatches default listeners onto the main looper, while {@code DirectExecutor} listeners (used
 * by {@code Task.await()}) wake the parked main thread immediately.
 */
final class DeferredTasks {

  private static final long UNBLOCK_POLL_MS = 5L;

  private final Executor main;
  private final Thread mainThread;
  private final ScheduledExecutorService watchdog;
  private final Queue<Pending> pending = new ConcurrentLinkedQueue<>();
  private final AtomicBoolean pollScheduled = new AtomicBoolean();

  DeferredTasks(Executor main) {
    this(main, null, null);
  }

  private DeferredTasks(Executor main, Thread mainThread, ScheduledExecutorService watchdog) {
    this.main = main;
    this.mainThread = mainThread;
    this.watchdog = watchdog;
  }

  /**
   * Completes tasks on [main] on the next looper turn, with a daemon watchdog that completes
   * pending tasks off the main looper if [mainThread] parks ({@code WAITING} / {@code
   * TIMED_WAITING}) so blocking waits such as {@code runBlocking { task.await() }} do not deadlock.
   */
  static DeferredTasks onMainWithUnblock(Executor main, Thread mainThread) {
    ScheduledExecutorService watchdog =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "datalayer-tasks");
              t.setDaemon(true);
              return t;
            });
    return new DeferredTasks(main, mainThread, watchdog);
  }

  /** A task that succeeds with [value] on the main looper's next turn. */
  <T> Task<T> result(T value) {
    TaskCompletionSource<T> source = new TaskCompletionSource<>();
    succeed(source, value);
    return source.getTask();
  }

  /** A task that fails with [error] on the main looper's next turn. */
  <T> Task<T> failure(Exception error) {
    TaskCompletionSource<T> source = new TaskCompletionSource<>();
    fail(source, error);
    return source.getTask();
  }

  /** Completes [source] with [value]. */
  <T> void succeed(TaskCompletionSource<T> source, T value) {
    enqueue(() -> source.trySetResult(value));
  }

  /** Fails [source] with [error]. */
  <T> void fail(TaskCompletionSource<T> source, Exception error) {
    enqueue(() -> source.trySetException(error));
  }

  private void enqueue(Runnable action) {
    if (watchdog == null || mainThread == null) {
      main.execute(action);
      return;
    }
    Pending item = new Pending(action);
    pending.add(item);
    main.execute(
        () -> {
          pending.remove(item);
          item.runOnce();
        });
    schedulePoll();
  }

  private void schedulePoll() {
    if (watchdog != null && pollScheduled.compareAndSet(false, true)) {
      watchdog.schedule(this::pollBlockedMain, UNBLOCK_POLL_MS, TimeUnit.MILLISECONDS);
    }
  }

  private void pollBlockedMain() {
    pollScheduled.set(false);
    if (pending.isEmpty()) return;
    Thread.State state = mainThread.getState();
    if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) {
      Pending item;
      while ((item = pending.poll()) != null) {
        item.runOnce();
      }
      if (!pending.isEmpty()) schedulePoll();
      return;
    }
    if (state == Thread.State.TERMINATED) {
      pending.clear();
      return;
    }
    if (!pending.isEmpty()) schedulePoll();
  }

  private static final class Pending {
    private final AtomicBoolean done = new AtomicBoolean();
    private final Runnable action;

    Pending(Runnable action) {
      this.action = action;
    }

    void runOnce() {
      if (done.compareAndSet(false, true)) action.run();
    }
  }
}
