package ee.schimke.composeai.simulator.shadows;

import ee.schimke.composeai.simulator.AppFunctions;
import ee.schimke.composeai.simulator.DeviceBus;
import ee.schimke.composeai.simulator.DevicePeers;
import ee.schimke.composeai.simulator.Navigator;
import ee.schimke.composeai.simulator.Protocol;
import android.app.Application;
import android.app.appfunctions.AppFunctionException;
import android.app.appfunctions.AppFunctionManager;
import android.app.appfunctions.ExecuteAppFunctionRequest;
import android.app.appfunctions.ExecuteAppFunctionResponse;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.OutcomeReceiver;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowAppFunctionManager;

/**
 * {@code AppFunctionManager.executeAppFunction}, which Robolectric does not run: an agent app's
 * call into another app's functions. A call to the app's own package runs its {@code
 * AppFunctionService} in place; a call to another app installed on the device ({@code --install})
 * goes over the {@link DeviceBus} to that app's simulator, which runs the function there with the
 * caller's package ({@link AppFunctions#serveOnBus}), and the result document comes back. The
 * system's checks are made as on a device: a caller without {@code EXECUTE_APP_FUNCTIONS} is
 * {@code ERROR_DENIED}, an app that is not installed {@code ERROR_FUNCTION_NOT_FOUND}. Added to the
 * shadow map by {@link SimulatorSandbox}.
 */
@Implements(value = AppFunctionManager.class, minSdk = 36)
public class SimulatorShadowAppFunctionManager extends ShadowAppFunctionManager {

  static final String EXECUTE_APP_FUNCTIONS = "android.permission.EXECUTE_APP_FUNCTIONS";

  @Implementation
  protected void executeAppFunction(
      ExecuteAppFunctionRequest request,
      Executor executor,
      CancellationSignal signal,
      OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException> callback) {
    Application app = RuntimeEnvironment.getApplication();
    String target = request.getTargetPackageName();
    AtomicBoolean cancelled = new AtomicBoolean();
    if (signal != null) signal.setOnCancelListener(() -> cancelled.set(true));
    AppFunctions.Api36.Result deliver =
        result -> {
          if (cancelled.get()) return;
          executor.execute(() -> answer(result, callback));
        };
    JSONObject params = AppFunctions.Api36.json(request.getParameters());
    String function = request.getFunctionIdentifier();
    try {
      if (target.equals(app.getPackageName())) {
        // An app calling its own functions needs no permission. The call may come from any thread
        // (an agent's loop), and the service is made and called on the main one.
        onMain(
            () -> {
              try {
                AppFunctions.Api36.execute(
                    Navigator.serviceFor(AppFunctions.service(app, target, function)),
                    target,
                    function,
                    params,
                    AppFunctions.metadata(app).function(function),
                    app.getPackageName(),
                    deliver);
              } catch (Exception e) {
                deliver.accept(
                    AppFunctions.failure(AppFunctionException.ERROR_SYSTEM_ERROR, e.toString()));
              }
            });
        return;
      }
      if (!AppFunctions.declares(app, EXECUTE_APP_FUNCTIONS)) {
        deliver.accept(
            AppFunctions.failure(
                AppFunctionException.ERROR_DENIED,
                app.getPackageName() + " does not hold " + EXECUTE_APP_FUNCTIONS));
        return;
      }
      if (!DeviceBus.enabled() || !DevicePeers.isPeer(target)) {
        deliver.accept(
            AppFunctions.failure(
                AppFunctionException.ERROR_FUNCTION_NOT_FOUND, target + " is not installed"));
        return;
      }
      DeviceBus.request(
              target,
              AppFunctions.BUS_OP,
              new Protocol.Json().put("function", function).put("params", params).object())
          .whenComplete(
              (reply, error) -> {
                if (error != null) {
                  deliver.accept(
                      AppFunctions.failure(
                          AppFunctionException.ERROR_SYSTEM_ERROR,
                          ee.schimke.composeai.simulator.BusError.of(error).getMessage()));
                } else {
                  deliver.accept(reply);
                }
              });
    } catch (Exception e) {
      deliver.accept(AppFunctions.failure(AppFunctionException.ERROR_SYSTEM_ERROR, e.toString()));
    }
  }

  private static void onMain(Runnable run) {
    if (Looper.myLooper() == Looper.getMainLooper()) {
      run.run();
    } else {
      new Handler(Looper.getMainLooper()).post(run);
    }
  }

  /**
   * What an agent finds, from API 37: the app's own functions, from its metadata assets, as the
   * system's index would hold them. Those of other installed apps are not listed.
   */
  @Implementation(minSdk = 37)
  protected void searchAppFunctions(
      @ClassName("android.app.appfunctions.AppFunctionSearchSpec") Object spec,
      Executor executor,
      OutcomeReceiver<List<Object>, Exception> callback) {
    Application app = RuntimeEnvironment.getApplication();
    answer(
        executor,
        callback,
        () ->
            AppFunctions.Api37.search(
                AppFunctions.metadata(app),
                app.getPackageName(),
                spec));
  }

  @Implementation(minSdk = 37)
  protected void getAppFunctionStates(
      List<?> names,
      Executor executor,
      OutcomeReceiver<List<Object>, Exception> callback) {
    Application app = RuntimeEnvironment.getApplication();
    answer(
        executor,
        callback,
        () ->
            AppFunctions.Api37.states(
                AppFunctions.metadata(app),
                app.getPackageName(),
                names));
  }

  /** The functions are the APK's, so nothing is ever reported: only {@code cancel} is there. */
  @Implementation(minSdk = 37)
  protected @ClassName("android.app.appfunctions.AppFunctionObservation") Object
      observeAppFunctions(
          Executor executor,
          @ClassName("android.app.appfunctions.AppFunctionObserver") Object observer)
          throws ReflectiveOperationException {
    return AppFunctions.Api37.observation();
  }

  private static <T> void answer(
      Executor executor, OutcomeReceiver<T, Exception> receiver, Callable<T> answer) {
    executor.execute(
        () -> {
          T result;
          try {
            result = answer.call();
          } catch (Exception e) {
            receiver.onError(e);
            return;
          }
          receiver.onResult(result);
        });
  }

  private static void answer(
      JSONObject result, OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException> callback) {
    JSONObject error = result.optJSONObject("error");
    if (error != null) {
      callback.onError(
          new AppFunctionException(
              error.optInt("code", AppFunctionException.ERROR_SYSTEM_ERROR),
              error.optString("message")));
      return;
    }
    try {
      JSONObject document = result.optJSONObject("result");
      callback.onResult(
          new ExecuteAppFunctionResponse(
              AppFunctions.Api36.document(document == null ? new JSONObject() : document)));
    } catch (Exception e) {
      callback.onError(
          new AppFunctionException(AppFunctionException.ERROR_SYSTEM_ERROR, e.toString()));
    }
  }
}
