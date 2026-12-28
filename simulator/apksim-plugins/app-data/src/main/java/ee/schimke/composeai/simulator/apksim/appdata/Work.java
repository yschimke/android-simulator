package ee.schimke.composeai.simulator.apksim.appdata;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Commands on threads of their own. apksim calls a plugin's command on the app's main thread, and there a query would
 * wait for good: a transaction of the app's may hold the database while it waits for the main thread. So a command that
 * is not done within a frame or two answers {@code {"later":ID}}, and {@code later ID} asks again.
 */
final class Work {
  private static final int QUICK_MS = 20;
  /** Answers that nobody came back for are dropped from here on, the oldest first. */
  private static final int KEPT = 32;

  private final Map<Integer, FutureTask<String>> unfinished = new LinkedHashMap<>();
  private int last;

  String start(String name, Callable<String> command) {
    FutureTask<String> task = new FutureTask<>(() -> {
      try {
        return command.call();
      } catch (Words.Usage e) {
        return e.getMessage();
      } catch (Throwable e) {  // an Error too, of a provider's say: the command's failure, not the app's
        return "error: " + name + ": " + Words.oneLine(e);
      }
    });
    Thread thread = new Thread(task, "app-data-" + name);
    thread.setDaemon(true);
    thread.start();
    return answer(++last, task);
  }

  String later(String id) {
    Integer number = id.matches("\\d{1,9}") ? Integer.valueOf(id) : null;
    FutureTask<String> task = number == null ? null : unfinished.remove(number);
    return task == null ? "error: no command " + id + " is unfinished" : answer(number, task);
  }

  private String answer(int id, FutureTask<String> task) {
    try {
      return task.get(QUICK_MS, TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      unfinished.put(id, task);
      Iterator<Integer> oldest = unfinished.keySet().iterator();
      if (unfinished.size() > KEPT) {
        oldest.next();
        oldest.remove();
      }
      return "{\"later\":" + id + "}";
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return "error: interrupted";
    } catch (ExecutionException e) {
      return "error: " + Words.oneLine(e);
    }
  }
}
