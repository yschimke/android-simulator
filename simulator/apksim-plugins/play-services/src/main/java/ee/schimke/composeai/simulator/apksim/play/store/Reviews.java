package ee.schimke.composeai.simulator.apksim.play.store;

import android.app.Activity;
import android.app.Application;
import android.app.PendingIntent;
import android.content.Intent;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import dev.apksim.plugin.ActivityResultHandler;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsPackages;
import ee.schimke.composeai.simulator.apksim.play.gms.PlayServices;
import ee.schimke.composeai.simulator.apksim.play.gms.Sheet;
import java.util.List;
import java.util.Set;

/**
 * In-app reviews: the review card, and how often the app asked for it. As on a device, the app does not hear whether it
 * was shown or anything was sent.
 */
final class Reviews {
  private static final String SERVICE = "com.google.android.play.core.inappreview.protocol.IInAppReviewService";
  private static final String CALLBACK = SERVICE + "Callback";
  private static final String REVIEW = "ee.schimke.composeai.simulator.play.REVIEW";
  private static final String USAGE = "usage: review | review flow ask|done|quota";

  private final Application app;
  /** The card: shown, over at once, or not there because the user saw it lately. */
  private String flow = PlayServices.context().testRun() ? "done" : "ask";
  private int requested;
  private int launched;
  private int sent;

  Reviews(Application app) {
    this.app = app;
  }

  /** The service the client binds: its call is one way, and answered through a callback. */
  static final class Service extends GmsBinder {
    Service() {
      super(SERVICE, List.of());
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      if (code != 2) return false;
      data.readString();  // the app's package
      BillingService.bundle(data);  // the client's versions
      IBinder callback = data.readStrongBinder();
      Bundle out = PlayStore.reviews().request();
      send(callback, CALLBACK, 2, p -> {
        p.writeInt(1);
        out.writeToParcel(p, 0);
      });
      return true;
    }
  }

  private synchronized Bundle request() {
    requested++;
    Bundle out = new Bundle();
    out.putParcelable("confirmation_intent", PendingIntent.getActivity(app, 0,
        new Intent(REVIEW).setPackage(GmsPackages.PLAY_STORE), PendingIntent.FLAG_IMMUTABLE));
    out.putBoolean("is_review_no_op", flow.equals("quota"));  // the client then starts nothing
    return out;
  }

  boolean start(Activity over, Intent intent, ActivityResultHandler.ResultCallback answer) {
    if (!REVIEW.equals(intent.getAction()) || !GmsPackages.PLAY_STORE.equals(intent.getPackage())) return false;
    launched++;
    if (!flow.equals("ask")) {
      answer.deliver(Activity.RESULT_OK, new Intent());
      return true;
    }
    Sheet.<Boolean>show(over, (sheet, done) -> sheet.setTitle("Rate this app (made up)").setMessage("Nothing is sent.")
        .setPositiveButton("Submit", (d, w) -> done.accept(true))
        .setNegativeButton("Not now", (d, w) -> done.accept(null)),
        tapped -> {
          if (tapped != null) sent++;
          answer.deliver(Activity.RESULT_OK, new Intent());
        });
    return true;
  }

  synchronized String command(String[] a) {
    if (a.length == 1) return "flow=" + flow + " requested=" + requested + " launched=" + launched + " submitted=" + sent;
    if (a.length != 3 || !a[1].equals("flow") || !Set.of("ask", "done", "quota").contains(a[2])) return USAGE;
    flow = a[2];
    return "ok";
  }
}
