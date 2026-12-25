package ee.schimke.composeai.simulator.apksim.play.gms;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * A screen of Google's as a plain dialog over the app, as DocumentChooser's, which answers once. It goes with its
 * activity: up again over the new one after a rotation, else closed, which is the answer null.
 */
public final class Sheet<T> implements Application.ActivityLifecycleCallbacks {
  private final BiConsumer<AlertDialog.Builder, Consumer<T>> contents;
  private final Consumer<T> answer;
  private final Class<?> kind;
  private Activity over;  // null while it is made again
  private AlertDialog dialog;
  private boolean answered;

  private Sheet(Class<?> kind, BiConsumer<AlertDialog.Builder, Consumer<T>> contents, Consumer<T> answer) {
    this.kind = kind;
    this.contents = contents;
    this.answer = answer;
  }

  /** Shows what {@code contents} puts into the dialog, whose buttons give their answer to the Consumer it gets. */
  public static <T> void show(Activity over, BiConsumer<AlertDialog.Builder, Consumer<T>> contents, Consumer<T> answer) {
    if (over == null || over.isFinishing() || over.isDestroyed()) {
      answer.accept(null);
      return;
    }
    Sheet<T> sheet = new Sheet<>(over.getClass(), contents, answer);
    over.getApplication().registerActivityLifecycleCallbacks(sheet);
    sheet.show(over);
  }

  private void show(Activity on) {
    over = on;
    AlertDialog.Builder builder = new AlertDialog.Builder(on, android.R.style.Theme_Material_Light_Dialog_Alert);
    Application app = on.getApplication();
    Consumer<T> done = result -> {
      if (answered) return;
      answered = true;
      if (dialog != null) dialog.dismiss();  // the answer may come from elsewhere
      app.unregisterActivityLifecycleCallbacks(this);
      answer.accept(result);
    };
    contents.accept(builder, done);
    dialog = builder.setOnCancelListener(d -> done.accept(null)).show();
  }

  @Override
  public void onActivityDestroyed(Activity a) {
    if (a != over) return;
    if (dialog != null) dialog.dismiss();
    dialog = null;
    over = null;
    if (a.isChangingConfigurations()) return;
    a.getApplication().unregisterActivityLifecycleCallbacks(this);
    answer.accept(null);
  }

  @Override
  public void onActivityResumed(Activity a) {
    if (over != null || a.getClass() != kind) return;
    over = a;
    new Handler(Looper.getMainLooper()).post(() -> {  // its window is not up yet
      if (over == a && !answered) show(a);
    });
  }

  @Override
  public void onActivityCreated(Activity a, Bundle state) {}

  @Override
  public void onActivityStarted(Activity a) {}

  @Override
  public void onActivityPaused(Activity a) {}

  @Override
  public void onActivityStopped(Activity a) {}

  @Override
  public void onActivitySaveInstanceState(Activity a, Bundle state) {}
}
