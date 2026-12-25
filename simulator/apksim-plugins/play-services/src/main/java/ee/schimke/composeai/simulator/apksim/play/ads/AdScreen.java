package ee.schimke.composeai.simulator.apksim.play.ads;

import android.app.Activity;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.Sheet;
import java.util.function.Consumer;

/**
 * A full-screen ad: a plain dialog over the app, or its course without one, as the {@code ads show} command says. It is
 * shown once, as on a device.
 */
final class AdScreen {
  /** The numbers of a callback's calls, each interface its own. {@code reward} is 0 for one without. */
  record Calls(String descriptor, int failed, int shown, int dismissed, int impression, int clicked, int reward) {}

  static final Calls FULL_SCREEN = new Calls(AdsCreator.CLIENT + "IFullScreenContentCallback", 1, 2, 3, 4, 5, 0);
  static final Calls APP_OPEN =
      new Calls("com.google.android.gms.ads.internal.appopen.client.IAppOpenFullScreenContentCallback", 3, 1, 2, 4, 5, 0);
  static final Calls REWARDED = new Calls("com.google.android.gms.ads.internal.rewarded.client.IRewardedAdCallback", 5, 1, 2, 6, 7, 3);

  private final String unit;
  private final Calls calls;
  private boolean loaded;
  private boolean used;

  AdScreen(String unit, Calls calls) {
    this.unit = unit;
    this.calls = calls;
  }

  void loaded() {
    loaded = true;
  }

  /** {@code callback} is the app's, or null. */
  void show(Activity over, IBinder callback, IBinder reward) {
    new Handler(Looper.getMainLooper()).post(() -> {
      if (!loaded) {
        failed(callback, 2, "The ad is not ready.");
      } else if (used) {
        failed(callback, 1, "The ad has already been shown.");
      } else if (over == null || over.isFinishing() || over.isDestroyed()) {
        failed(callback, 3, "The ad can not be shown when app is not in foreground.");
      } else if (Ads.show().equals("fail")) {
        failed(callback, 0, "Internal error.");
      } else {
        used = true;
        tell(callback, calls.shown);
        tell(callback, calls.impression);
        String course = Ads.show();
        if (course.equals("ask")) ask(over, end -> end(callback, reward, end));
        else end(callback, reward, course);
      }
    });
  }

  private void ask(Activity over, Consumer<String> end) {
    Sheet.<String>show(over, (dialog, done) -> {
      dialog.setTitle("Test ad").setMessage(unit)
          .setNeutralButton("Click", (d, w) -> done.accept("click"))
          .setNegativeButton(calls.reward == 0 ? "Close" : "Skip", (d, w) -> done.accept("skip"));
      if (calls.reward != 0) dialog.setPositiveButton("Watch", (d, w) -> done.accept("watch"));
    }, end);
  }

  private void end(IBinder callback, IBinder reward, String course) {
    if ("click".equals(course)) tell(callback, calls.clicked);
    if ("watch".equals(course) && calls.reward != 0 && callback != null) {
      GmsBinder.send(callback, calls.descriptor, calls.reward, p -> p.writeStrongBinder(reward));
    }
    tell(callback, calls.dismissed);
  }

  private void failed(IBinder callback, int code, String message) {
    if (callback != null) GmsBinder.send(callback, calls.descriptor, calls.failed, p -> Ads.writeError(p, code, message));
  }

  private void tell(IBinder callback, int call) {
    if (callback != null) GmsBinder.send(callback, calls.descriptor, call, p -> {});
  }
}
