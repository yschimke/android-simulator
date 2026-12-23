package ee.schimke.composeai.simulator.genai;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;

/** Items from a producer thread to one consumer that waits without holding a thread. */
final class AsyncQueue {
  /** What {@link #next()} gives after the last item. */
  static final Object END = new Object();

  private final Queue<Object> items = new ArrayDeque<>();
  private CompletableFuture<Object> waiting;
  private Throwable failure;
  private boolean closed;
  private Runnable onCancel;

  void put(Object item) {
    CompletableFuture<Object> consumer;
    synchronized (this) {
      if (closed) return;
      consumer = waiting;
      waiting = null;
      if (consumer == null) items.add(item);
    }
    if (consumer != null) consumer.complete(item);
  }

  /** Ends the items: with {@link #END}, or with {@code error} when it is not null. */
  void close(Throwable error) {
    CompletableFuture<Object> consumer;
    synchronized (this) {
      if (closed) return;
      closed = true;
      failure = error;
      consumer = waiting;
      waiting = null;
    }
    if (consumer == null) return;
    if (error != null) consumer.completeExceptionally(error);
    else consumer.complete(END);
  }

  synchronized CompletableFuture<Object> next() {
    Object item = items.poll();
    if (item != null) return CompletableFuture.completedFuture(item);
    CompletableFuture<Object> future = new CompletableFuture<>();
    if (!closed) {
      waiting = future;
    } else if (failure != null) {
      future.completeExceptionally(failure);
    } else {
      future.complete(END);
    }
    return future;
  }

  synchronized void onCancel(Runnable action) {
    onCancel = action;
  }

  synchronized boolean isClosed() {
    return closed;
  }

  /** The consumer has gone: drops what is left and tells the producer. */
  void cancel() {
    Runnable action;
    synchronized (this) {
      if (closed) return;
      closed = true;
      items.clear();
      waiting = null;
      action = onCancel;
    }
    if (action != null) action.run();
  }
}
