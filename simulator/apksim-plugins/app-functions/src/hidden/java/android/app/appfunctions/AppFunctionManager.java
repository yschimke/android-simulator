package android.app.appfunctions;

import android.content.Context;
import android.os.CancellationSignal;
import android.os.OutcomeReceiver;
import java.util.List;
import java.util.concurrent.Executor;

/** With the constructor that the SDK leaves out, and API 37's methods. */
public class AppFunctionManager {
  public AppFunctionManager(IAppFunctionManager service, Context context) {}

  public void executeAppFunction(
      ExecuteAppFunctionRequest request,
      Executor executor,
      CancellationSignal signal,
      OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException> callback) {}

  public void searchAppFunctions(
      AppFunctionSearchSpec spec, Executor executor, OutcomeReceiver<List<AppFunctionMetadata>, Exception> callback) {}

  public void getAppFunctionStates(
      List<AppFunctionName> names, Executor executor, OutcomeReceiver<List<AppFunctionState>, Exception> callback) {}

  public AppFunctionObservation observeAppFunctions(Executor executor, AppFunctionObserver observer) {
    return null;
  }

  public void isAppFunctionEnabled(
      String function, String app, Executor executor, OutcomeReceiver<Boolean, Exception> callback) {}

  public void isAppFunctionEnabled(String function, Executor executor, OutcomeReceiver<Boolean, Exception> callback) {}

  public void setAppFunctionEnabled(
      String function, int state, Executor executor, OutcomeReceiver<Void, Exception> callback) {}
}
