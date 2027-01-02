package ee.schimke.composeai.simulator.apksim.inspect;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Commands on threads of their own, as apksim calls a plugin's on the app's main thread: one that is not done within a
 * frame or two answers {@code {"later":ID}}, and {@code later ID} asks again. As the app-data plugin's.
 */
final class Later {
  private static final int QUICK_MS = 20;
  /** Answers that nobody came back for are dropped from here on, the oldest first. */
  private static final int KEPT = 32;

  private final Map<String, FutureTask<String>> unfinished =
      new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, FutureTask<String>> oldest) {
          return size() > KEPT;
        }
      };
  private int last;

  String start(String name, Callable<String> command) {
    FutureTask<String> task = new FutureTask<>(command);
    Thread thread = new Thread(task, "inspect-" + name);
    thread.setDaemon(true);
    thread.start();
    return wait(String.valueOf(++last), task);
  }

  String answer(String id) {
    FutureTask<String> task = unfinished.remove(id);
    return task == null ? "error: no command " + id + " is unfinished" : wait(id, task);
  }

  private String wait(String id, FutureTask<String> task) {
    try {
      return task.get(QUICK_MS, TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      unfinished.put(id, task);
      return "{\"later\":" + id + "}";
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return "error: interrupted";
    } catch (ExecutionException e) {
      return "error: " + String.valueOf(e.getCause()).replace('\n', ' ');
    }
  }
}
