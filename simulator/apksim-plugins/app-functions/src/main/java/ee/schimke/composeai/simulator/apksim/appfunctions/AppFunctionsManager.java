package ee.schimke.composeai.simulator.apksim.appfunctions;

import android.app.Application;
import android.app.appfunctions.AppFunctionException;
import android.app.appfunctions.AppFunctionManager;
import android.app.appfunctions.AppFunctionMetadata;
import android.app.appfunctions.AppFunctionName;
import android.app.appfunctions.AppFunctionObservation;
import android.app.appfunctions.AppFunctionObserver;
import android.app.appfunctions.AppFunctionSearchSpec;
import android.app.appfunctions.AppFunctionState;
import android.app.appfunctions.ExecuteAppFunctionRequest;
import android.app.appfunctions.ExecuteAppFunctionResponse;
import android.os.CancellationSignal;
import android.os.OutcomeReceiver;
import ee.schimke.composeai.simulator.AppFunctions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * The app's own functions, from the metadata in its APK, as the system's index would have them. Those of other apps are not
 * found: an agent that calls one is told what a device says.
 */
final class AppFunctionsManager extends AppFunctionManager {
  private static final String EXECUTE_APP_FUNCTIONS = "android.permission.EXECUTE_APP_FUNCTIONS";

  private static final int STATE_DEFAULT = 0;
  private static final int STATE_ENABLED = 1;

  private final Application app;

  /** What the app turned on or off, for as long as it runs. */
  private final Map<String, Integer> states = new ConcurrentHashMap<>();

  AppFunctionsManager(Application app) {
    super(null, app);
    this.app = app;
  }

  @Override
  public void executeAppFunction(
      ExecuteAppFunctionRequest request,
      Executor executor,
      CancellationSignal signal,
      OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException> callback) {
    FunctionCall call = new FunctionCall(app, request, executor, callback);
    String target = request.getTargetPackageName();
    if (target.equals(app.getPackageName())) {
      call.start(signal);
    } else if (!AppFunctions.declares(app, EXECUTE_APP_FUNCTIONS)) {
      call.fail(AppFunctionException.ERROR_DENIED, app.getPackageName() + " does not hold " + EXECUTE_APP_FUNCTIONS);
    } else {
      call.fail(AppFunctionException.ERROR_FUNCTION_NOT_FOUND, "App Functions of other apps are not simulated: " + target);
    }
  }

  @Override
  @SuppressWarnings({"unchecked", "rawtypes"})
  public void searchAppFunctions(
      AppFunctionSearchSpec spec, Executor executor, OutcomeReceiver<List<AppFunctionMetadata>, Exception> callback) {
    answer(executor, callback, () -> (List) AppFunctions.Api37.search(AppFunctions.metadata(app), app.getPackageName(), spec));
  }

  @Override
  @SuppressWarnings({"unchecked", "rawtypes"})
  public void getAppFunctionStates(
      List<AppFunctionName> names, Executor executor, OutcomeReceiver<List<AppFunctionState>, Exception> callback) {
    answer(executor, callback, () -> (List) AppFunctions.Api37.states(AppFunctions.metadata(app), app.getPackageName(), names));
  }

  @Override
  public void isAppFunctionEnabled(
      String function, String target, Executor executor, OutcomeReceiver<Boolean, Exception> callback) {
    answer(executor, callback, () -> {
      if (!target.equals(app.getPackageName())) throw new IllegalArgumentException("No function " + function + " of " + target);
      ee.schimke.composeai.simulator.AppFunctionMetadata.Function declared = declared(function);
      int state = states.getOrDefault(function, STATE_DEFAULT);
      return state == STATE_DEFAULT ? !Boolean.FALSE.equals(declared.enabledByDefault) : state == STATE_ENABLED;
    });
  }

  @Override
  public void isAppFunctionEnabled(String function, Executor executor, OutcomeReceiver<Boolean, Exception> callback) {
    isAppFunctionEnabled(function, app.getPackageName(), executor, callback);
  }

  @Override
  public void setAppFunctionEnabled(
      String function, int state, Executor executor, OutcomeReceiver<Void, Exception> callback) {
    answer(executor, callback, () -> {
      declared(function);
      states.put(function, state);
      return null;
    });
  }

  private ee.schimke.composeai.simulator.AppFunctionMetadata.Function declared(String function) {
    ee.schimke.composeai.simulator.AppFunctionMetadata.Function declared = AppFunctions.metadata(app).function(function);
    if (declared == null) throw new IllegalArgumentException("No function " + function);
    return declared;
  }

  /** The functions are the APK's, so nothing is ever reported. */
  @Override
  public AppFunctionObservation observeAppFunctions(Executor executor, AppFunctionObserver observer) {
    try {
      return (AppFunctionObservation) AppFunctions.Api37.observation();
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private static <T> void answer(Executor executor, OutcomeReceiver<T, Exception> receiver, Callable<T> answer) {
    executor.execute(() -> {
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
}
