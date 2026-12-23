package ee.schimke.composeai.simulator.genai;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/**
 * The app's own kotlinx.coroutines, by reflection: how a proxy's suspend functions suspend, and a
 * {@code Flow} whose items come from an {@link AsyncQueue}. Never blocks the caller's thread, and
 * hears its cancellation, as ML Kit's client does.
 */
final class Coroutines {
  private final ClassLoader loader;
  private final Executor executor;
  private final Class<?> continuation;
  private final Class<?> flow;
  private final Method resumeWith;
  private final Method getContext;
  private final Method emit;
  private final Method await;
  private final Method contextGet;
  private final Method intercept;
  private final Method createFailure;
  private final Class<?> failure;
  private final Object interceptorKey;
  private final Object suspended;
  final Object unit;

  Coroutines(ClassLoader loader, Executor executor) throws ReflectiveOperationException {
    this.loader = loader;
    this.executor = executor;
    continuation = load("kotlin.coroutines.Continuation");
    flow = load("kotlinx.coroutines.flow.Flow");
    Class<?> collector = load("kotlinx.coroutines.flow.FlowCollector");
    Class<?> context = load("kotlin.coroutines.CoroutineContext");
    Class<?> interceptor = load("kotlin.coroutines.ContinuationInterceptor");
    resumeWith = continuation.getMethod("resumeWith", Object.class);
    getContext = continuation.getMethod("getContext");
    emit = collector.getMethod("emit", Object.class, continuation);
    await =
        load("kotlinx.coroutines.future.FutureKt")
            .getMethod("await", CompletionStage.class, continuation);
    await.setAccessible(true);
    contextGet = context.getMethod("get", load("kotlin.coroutines.CoroutineContext$Key"));
    intercept = interceptor.getMethod("interceptContinuation", continuation);
    interceptorKey = interceptor.getField("Key").get(null);
    createFailure = load("kotlin.ResultKt").getMethod("createFailure", Throwable.class);
    createFailure.setAccessible(true);
    failure = load("kotlin.Result$Failure");
    Method marker =
        load("kotlin.coroutines.intrinsics.IntrinsicsKt").getMethod("getCOROUTINE_SUSPENDED");
    marker.setAccessible(true); // declared by a file part, which is not public
    suspended = marker.invoke(null);
    unit = load("kotlin.Unit").getField("INSTANCE").get(null);
  }

  private Class<?> load(String name) throws ClassNotFoundException {
    return Class.forName(name, false, loader);
  }

  /** Suspends {@code caller} until {@code result} completes: what a suspend function returns. */
  Object suspend(CompletableFuture<?> result, Object caller) {
    AsyncQueue queue = new AsyncQueue();
    queue.onCancel(() -> result.cancel(false));
    result.whenComplete(
        (value, error) -> {
          if (error == null) queue.put(value);
          queue.close(error == null ? null : cause(error));
        });
    new Driver(queue, null, caller).start();
    return suspended;
  }

  /** A cold {@code Flow}: each collection takes a new queue from {@code source}. */
  Object flow(Supplier<AsyncQueue> source) {
    return Proxy.newProxyInstance(
        loader,
        new Class<?>[] {flow},
        (proxy, method, args) -> {
          if (!method.getName().equals("collect")) return objectMethod(proxy, method, args);
          new Driver(source.get(), args[0], args[1]).start();
          return suspended;
        });
  }

  /**
   * One suspended call: a coroutine written out by hand. It waits for the queue's next item, hands
   * it to the collector (or, without one, returns it to the caller), and again.
   *
   * <p>Everything ends through {@code caller}'s {@code resumeWith}, on the dispatcher it runs on
   * and never on the stack of the call: a proxy cannot throw ML Kit's checked exceptions, and Kotlin
   * does not allow a continuation to be resumed before its suspend call returns.
   */
  private final class Driver {
    private final AsyncQueue queue;
    private final Object collector;
    private final Object caller;
    private final Object self;
    private boolean emitting = true;

    Driver(AsyncQueue queue, Object collector, Object caller) {
      this.queue = queue;
      this.collector = collector;
      this.caller = caller;
      self =
          Proxy.newProxyInstance(
              loader,
              new Class<?>[] {continuation},
              (proxy, method, args) -> {
                switch (method.getName()) {
                  case "getContext":
                    return getContext.invoke(caller);
                  case "resumeWith":
                    run(args[0]);
                    return null;
                  default:
                    return objectMethod(proxy, method, args);
                }
              });
    }

    void start() {
      executor.execute(
          () -> {
            try {
              resumeWith.invoke(dispatched(), unit);
            } catch (ReflectiveOperationException e) {
              throw new IllegalStateException(e);
            }
          });
    }

    /** {@link #self}, resumed through the caller's dispatcher. */
    private Object dispatched() throws ReflectiveOperationException {
      Object interceptor = contextGet.invoke(getContext.invoke(caller), interceptorKey);
      return interceptor == null ? self : intercept.invoke(interceptor, self);
    }

    private void run(Object result) throws ReflectiveOperationException {
      while (true) {
        if (failure.isInstance(result)) {
          finish(result);
          return;
        }
        try {
          if (emitting) {
            emitting = false;
            result = await.invoke(null, queue.next(), dispatched());
          } else if (result == AsyncQueue.END) {
            finish(unit);
            return;
          } else if (collector == null) {
            finish(result);
            return;
          } else {
            emitting = true;
            result = emit.invoke(collector, result, dispatched());
          }
        } catch (InvocationTargetException e) {
          result = createFailure.invoke(null, cause(e.getCause()));
        }
        if (result == suspended) return;
      }
    }

    private void finish(Object result) throws ReflectiveOperationException {
      queue.cancel();
      resumeWith.invoke(caller, result);
    }
  }

  static Object objectMethod(Object proxy, Method method, Object[] args) {
    switch (method.getName()) {
      case "toString":
        return "Simulator" + proxy.getClass().getInterfaces()[0].getSimpleName();
      case "hashCode":
        return System.identityHashCode(proxy);
      case "equals":
        return proxy == args[0];
      default:
        throw new UnsupportedOperationException("Not simulated: " + method);
    }
  }

  static Throwable cause(Throwable error) {
    return error instanceof CompletionException && error.getCause() != null
        ? error.getCause()
        : error;
  }
}
