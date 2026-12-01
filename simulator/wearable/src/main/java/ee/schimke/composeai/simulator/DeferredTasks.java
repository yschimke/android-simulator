package ee.schimke.composeai.simulator;

import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.TaskCompletionSource;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * How the simulator's Wearable clients complete the {@code Task}s they hand the app: as Play
 * services does, whose answer comes back over a binder on a background thread. A task is never
 * synchronously complete when the app gets it — code that awaits a task and expects to suspend
 * first (Horologist's {@code DataLayerViewModel} init, {@code addOnSuccessListener} registered
 * after the call) misbehaves when it is already complete — and completing off the main looper lets
 * blocking callers on the main thread (such as {@code runBlocking { dataClient.putDataItem(...).await() }}
 * inside {@code TileService.onTileAddEvent}) wake up without deadlocking. Play services' own {@code
 * TaskExecutors.MAIN_THREAD} still dispatches default listeners onto the main looper.
 *
 * <p>The simulator uses {@link #background()}; tests can pass an explicit queue executor.
 */
final class DeferredTasks {

  /** Delay before completing an immediate result so callers observe an incomplete task on return. */
  private static final long DEFER_DELAY_MS = 1L;

  private final Executor executor;

  DeferredTasks(Executor executor) {
    this.executor = executor;
  }

  /**
   * Completes tasks in order on a single daemon thread off the main looper, mirroring Play
   * services' binder callbacks.
   */
  static DeferredTasks background() {
    ScheduledExecutorService scheduler =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "datalayer-tasks");
              t.setDaemon(true);
              return t;
            });
    return new DeferredTasks(action -> scheduler.schedule(action, DEFER_DELAY_MS, TimeUnit.MILLISECONDS));
  }

  /** A task that succeeds with [value] asynchronously on {@link #executor}. */
  <T> Task<T> result(T value) {
    TaskCompletionSource<T> source = new TaskCompletionSource<>();
    succeed(source, value);
    return source.getTask();
  }

  /** A task that fails with [error] asynchronously on {@link #executor}. */
  <T> Task<T> failure(Exception error) {
    TaskCompletionSource<T> source = new TaskCompletionSource<>();
    fail(source, error);
    return source.getTask();
  }

  /** Completes [source] with [value] on {@link #executor}. */
  <T> void succeed(TaskCompletionSource<T> source, T value) {
    executor.execute(() -> source.trySetResult(value));
  }

  /** Fails [source] with [error] on {@link #executor}. */
  <T> void fail(TaskCompletionSource<T> source, Exception error) {
    executor.execute(() -> source.trySetException(error));
  }
}
