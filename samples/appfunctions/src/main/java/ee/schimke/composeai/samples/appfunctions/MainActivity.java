package ee.schimke.composeai.samples.appfunctions;

import android.app.Activity;
import android.app.appfunctions.AppFunctionException;
import android.app.appfunctions.AppFunctionManager;
import android.app.appfunctions.AppFunctionMetadata;
import android.app.appfunctions.AppFunctionSearchSpec;
import android.app.appfunctions.ExecuteAppFunctionRequest;
import android.app.appfunctions.ExecuteAppFunctionResponse;
import android.app.appsearch.GenericDocument;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.OutcomeReceiver;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;

/** An agent of the app's own: each button does one thing, and the text says what came of it. */
public final class MainActivity extends Activity {
  private static MainActivity current;
  private TextView result;
  private AppFunctionManager functions;

  static void show(String text) {
    current.runOnUiThread(() -> current.result.setText(text));
  }

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    current = this;
    functions = getSystemService(AppFunctionManager.class);
    LinearLayout all = new LinearLayout(this);
    all.setOrientation(LinearLayout.VERTICAL);
    all.setFitsSystemWindows(true);
    result = new TextView(this);
    all.addView(result);
    button(all, "Find", this::find);
    button(all, "Enabled", this::enabled);
    button(all, "Add", () -> call(getPackageName(), "Sum#add", null));
    button(all, "Multiply", () -> call(getPackageName(), "Times#multiply", null));
    button(all, "Unknown", () -> call(getPackageName(), "Sum#none", null));
    button(all, "Other app", () -> call("com.example.other", "Sum#add", null));
    button(all, "Cancel", this::cancel);
    setContentView(all);
    result.setText(functions == null ? "no App Functions" : "ready");
  }

  private void button(LinearLayout all, String name, Runnable action) {
    Button button = new Button(this);
    button.setText(name);
    button.setAllCaps(false);
    button.setOnClickListener(view -> action.run());
    all.addView(button);
  }

  private void find() {
    AppFunctionSearchSpec own =
        new AppFunctionSearchSpec.Builder().setPackageNames(Set.of(getPackageName())).build();
    functions.searchAppFunctions(
        own,
        getMainExecutor(),
        said(
            (List<AppFunctionMetadata> found) -> {
              Set<String> names = new TreeSet<>();
              for (AppFunctionMetadata one : found) names.add(one.getName().getFunctionIdentifier());
              show("found " + names);
            }));
  }

  private void enabled() {
    functions.isAppFunctionEnabled(
        "Sum#slow",
        getMainExecutor(),
        said(
            before ->
                functions.setAppFunctionEnabled(
                    "Sum#slow",
                    AppFunctionManager.APP_FUNCTION_STATE_ENABLED,
                    getMainExecutor(),
                    said(
                        done ->
                            functions.isAppFunctionEnabled(
                                "Sum#slow",
                                getMainExecutor(),
                                said(after -> show("enabled " + before + ", then " + after)))))));
  }

  private void call(String app, String function, CancellationSignal signal) {
    GenericDocument values =
        new GenericDocument.Builder<>("", "", "").setPropertyLong("a", 40).setPropertyLong("b", 2).build();
    functions.executeAppFunction(
        new ExecuteAppFunctionRequest.Builder(app, function).setParameters(values).build(),
        getMainExecutor(),
        signal == null ? new CancellationSignal() : signal,
        new OutcomeReceiver<>() {
          @Override
          public void onResult(ExecuteAppFunctionResponse response) {
            long value =
                response.getResultDocument().getPropertyLong(ExecuteAppFunctionResponse.PROPERTY_RETURN_VALUE);
            show("result " + value);
          }

          @Override
          public void onError(AppFunctionException error) {
            show("error " + error.getErrorCode());
          }
        });
  }

  private void cancel() {
    CancellationSignal signal = new CancellationSignal();
    call(getPackageName(), "Sum#slow", signal);
    result.postDelayed(signal::cancel, 500);
  }

  private static <T> OutcomeReceiver<T, Exception> said(Consumer<T> next) {
    return new OutcomeReceiver<>() {
      @Override
      public void onResult(T value) {
        next.accept(value);
      }

      @Override
      public void onError(Exception error) {
        show("failed " + error);
      }
    };
  }
}
