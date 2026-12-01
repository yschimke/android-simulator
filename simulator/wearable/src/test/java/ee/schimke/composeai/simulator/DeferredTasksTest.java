package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.TaskCompletionSource;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

/**
 * The Wearable clients' tasks, over Play services' real {@code Task} classes: incomplete when the
 * app gets them, complete once the main looper (here a queue) has run.
 */
public class DeferredTasksTest {

  /** A main looper: what was posted, run when the test idles it. */
  private final ArrayDeque<Runnable> looper = new ArrayDeque<>();

  private final DeferredTasks tasks = new DeferredTasks(looper::add);

  private void idle() {
    while (!looper.isEmpty()) looper.poll().run();
  }

  @Test
  public void resultIsIncompleteOnReturnAndCompleteAfterTheLooperIdles() {
    Task<String> task = tasks.result("node");
    assertFalse(task.isComplete());
    idle();
    assertTrue(task.isComplete());
    assertTrue(task.isSuccessful());
    assertEquals("node", task.getResult());
  }

  @Test
  public void nullResultIsDeferredToo() {
    Task<Void> task = tasks.result(null);
    assertFalse(task.isComplete());
    idle();
    assertTrue(task.isSuccessful());
    assertNull(task.getResult());
  }

  @Test
  public void failureIsIncompleteOnReturnAndFailsAfterTheLooperIdles() {
    IllegalStateException error = new IllegalStateException("TARGET_NODE_NOT_CONNECTED");
    Task<Integer> task = tasks.failure(error);
    assertFalse(task.isComplete());
    idle();
    assertTrue(task.isComplete());
    assertFalse(task.isSuccessful());
    assertSame(error, task.getException());
  }

  @Test
  public void listenersAddedAfterTheCallRunOnTheLooperTurnNotInsideTheCall() {
    Task<String> task = tasks.result("x");
    List<String> seen = new ArrayList<>();
    task.addOnSuccessListener(Runnable::run, value -> seen.add("success " + value));
    assertTrue("nothing runs before the looper does", seen.isEmpty());
    idle();
    assertEquals(List.of("success x"), seen);
  }

  /** {@code sendRequest}'s answer arrives on the hub's reader thread; the task waits for main. */
  @Test
  public void anAnswerFromAnotherThreadCompletesOnTheLooper() throws InterruptedException {
    TaskCompletionSource<byte[]> response = new TaskCompletionSource<>();
    CountDownLatch answered = new CountDownLatch(1);
    Thread reader =
        new Thread(
            () -> {
              tasks.succeed(response, new byte[] {6});
              answered.countDown();
            });
    reader.start();
    assertTrue(answered.await(5, TimeUnit.SECONDS));
    reader.join();
    assertFalse(response.getTask().isComplete());
    idle();
    assertTrue(response.getTask().isComplete());
    assertEquals(6, response.getTask().getResult()[0]);
  }

  /**
   * Regression for Codex review on #223: while the main thread is still {@code RUNNABLE} (for
   * example inside {@code DataLayerViewModel} init, even if OS-descheduled longer than the poll
   * interval), the watchdog must not complete the task ahead of the main looper's next turn.
   */
  @Test
  public void onMainWithUnblockDoesNotOvertakeRunnableMainThread() {
    ArrayDeque<Runnable> mainQueue = new ArrayDeque<>();
    DeferredTasks guarded =
        DeferredTasks.onMainWithUnblock(mainQueue::add, Thread.currentThread());
    Task<String> task = guarded.result("node");

    // Busy-spin past several watchdog intervals while keeping this thread RUNNABLE.
    long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(25);
    while (System.nanoTime() < until) {
      Thread.onSpinWait();
    }

    assertFalse(
        "task must stay incomplete while the main thread is still RUNNABLE", task.isComplete());
    while (!mainQueue.isEmpty()) mainQueue.poll().run();
    assertTrue(task.isComplete());
    assertEquals("node", task.getResult());
  }

  /**
   * Regression for #215: a caller blocking the main thread (e.g. {@code runBlocking {
   * dataClient.putDataItem(...).await() }} inside {@code TileService.onTileAddEvent}) parks without
   * pumping the main looper and must be woken by the watchdog off the main thread.
   */
  @Test
  public void onMainWithUnblockCompletesWhileMainThreadIsBlocked() throws InterruptedException {
    ArrayDeque<Runnable> unpumpedMain = new ArrayDeque<>();
    DeferredTasks guarded =
        DeferredTasks.onMainWithUnblock(unpumpedMain::add, Thread.currentThread());
    Task<String> task = guarded.result("saved");
    assertFalse("task is incomplete on return", task.isComplete());

    CountDownLatch done = new CountDownLatch(1);
    java.util.concurrent.atomic.AtomicReference<String> value =
        new java.util.concurrent.atomic.AtomicReference<>();
    java.util.concurrent.atomic.AtomicReference<Thread> completionThread =
        new java.util.concurrent.atomic.AtomicReference<>();

    task.addOnSuccessListener(
        Runnable::run,
        result -> {
          value.set(result);
          completionThread.set(Thread.currentThread());
          done.countDown();
        });

    assertTrue("blocking wait must not deadlock", done.await(5, TimeUnit.SECONDS));
    assertEquals("saved", value.get());
    assertFalse(
        "completion must run off the blocked main thread",
        Thread.currentThread().equals(completionThread.get()));
    assertEquals("datalayer-tasks", completionThread.get().getName());
  }

  @Test
  public void onMainWithUnblockPreservesOrderWhenMainThreadBlocks() throws InterruptedException {
    ArrayDeque<Runnable> unpumpedMain = new ArrayDeque<>();
    DeferredTasks guarded =
        DeferredTasks.onMainWithUnblock(unpumpedMain::add, Thread.currentThread());
    List<Integer> order = java.util.Collections.synchronizedList(new ArrayList<>());
    CountDownLatch done = new CountDownLatch(3);

    for (int i = 0; i < 3; i++) {
      guarded
          .result(i)
          .addOnSuccessListener(
              Runnable::run,
              v -> {
                order.add(v);
                done.countDown();
              });
    }

    assertTrue(done.await(5, TimeUnit.SECONDS));
    assertEquals(List.of(0, 1, 2), order);
  }
}
