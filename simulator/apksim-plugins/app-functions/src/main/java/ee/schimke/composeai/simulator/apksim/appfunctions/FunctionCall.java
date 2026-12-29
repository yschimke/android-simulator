package ee.schimke.composeai.simulator.apksim.appfunctions;

import android.app.Application;
import android.app.appfunctions.AppFunctionException;
import android.app.appfunctions.ExecuteAppFunctionRequest;
import android.app.appfunctions.ExecuteAppFunctionResponse;
import android.app.appfunctions.IAppFunctionService;
import android.app.appfunctions.ICancellationCallback;
import android.app.appfunctions.IExecuteAppFunctionCallback;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.SigningInfo;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.IBinder;
import android.os.ICancellationSignal;
import android.os.Looper;
import android.os.OutcomeReceiver;
import android.os.RemoteException;
import ee.schimke.composeai.simulator.AppFunctions;
import java.util.concurrent.Executor;

/** One call of a function: the app's {@code AppFunctionService} is bound for it, as the system does. */
final class FunctionCall implements ServiceConnection {
  private static final long CANCELLATION_TIMEOUT_MS = 5_000;

  private final Application app;
  private final ExecuteAppFunctionRequest request;
  private final Executor executor;
  private final OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException> receiver;
  private boolean bound;
  private boolean over;
  private CancellationSignal cancelled;

  FunctionCall(
      Application app,
      ExecuteAppFunctionRequest request,
      Executor executor,
      OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException> receiver) {
    this.app = app;
    this.request = request;
    this.executor = executor;
    this.receiver = receiver;
  }

  void start(CancellationSignal signal) {
    cancelled = signal;
    try {
      ComponentName service = AppFunctions.service(app, app.getPackageName(), request.getFunctionIdentifier());
      synchronized (this) {
        bound = app.bindService(new Intent().setComponent(service), this, Context.BIND_AUTO_CREATE);
      }
      if (!bound) fail(AppFunctionException.ERROR_SYSTEM_ERROR, "could not bind " + service.flattenToShortString());
    } catch (RuntimeException e) {
      fail(AppFunctionException.ERROR_SYSTEM_ERROR, e.toString());
    }
  }

  @Override
  public void onServiceConnected(ComponentName name, IBinder binder) {
    try {
      IAppFunctionService service = IAppFunctionService.Stub.asInterface(binder);
      AsSystem.call(app, "android.permission.BIND_APP_FUNCTION_SERVICE", () -> {
        service.executeAppFunction(request, app.getPackageName(), new SigningInfo(), new Cancellation(), new Answer());
        return null;
      });
    } catch (Exception e) {
      fail(AppFunctionException.ERROR_SYSTEM_ERROR, e.toString());
    }
  }

  @Override
  public void onServiceDisconnected(ComponentName name) {
    fail(AppFunctionException.ERROR_SYSTEM_ERROR, "the service stopped");
  }

  @Override
  public void onNullBinding(ComponentName name) {
    fail(AppFunctionException.ERROR_SYSTEM_ERROR, name.flattenToShortString() + " has no binder");
  }

  void fail(int code, String message) {
    AppFunctionException error = new AppFunctionException(code, message);
    finish(() -> receiver.onError(error));
  }

  private void finish(Runnable answer) {
    boolean unbind;
    synchronized (this) {
      if (over) return;
      over = true;
      unbind = bound;
    }
    if (unbind) app.unbindService(this);
    executor.execute(answer);
  }

  private final class Answer extends IExecuteAppFunctionCallback.Stub {
    @Override
    public void onSuccess(ExecuteAppFunctionResponse response) {
      finish(() -> receiver.onResult(response));
    }

    @Override
    public void onError(AppFunctionException error) {
      finish(() -> receiver.onError(error));
    }
  }

  private final class Cancellation extends ICancellationCallback.Stub {
    @Override
    public void sendCancellationTransport(ICancellationSignal transport) {
      if (cancelled == null) return;
      cancelled.setOnCancelListener(() -> {
        try {
          transport.cancel();
        } catch (RemoteException e) {
          // The service is gone, and so is what it was doing.
        }
        // One that stops without a word is let go of, and its caller hears no more, as on a device.
        new Handler(Looper.getMainLooper()).postDelayed(() -> finish(() -> {}), CANCELLATION_TIMEOUT_MS);
      });
    }
  }
}
