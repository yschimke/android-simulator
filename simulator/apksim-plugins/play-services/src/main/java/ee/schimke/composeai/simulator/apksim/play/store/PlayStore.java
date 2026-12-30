package ee.schimke.composeai.simulator.apksim.play.store;

import android.app.Application;
import android.content.ComponentName;
import dev.apksim.plugin.PluginContext;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsPackages;
import ee.schimke.composeai.simulator.apksim.play.gms.PlayServices;
import java.util.function.Supplier;

/**
 * The Play Store: Play Billing, in-app updates, in-app reviews and Play Integrity. Products, purchases, prices, updates
 * and verdicts are made up here.
 */
public final class PlayStore {
  private static volatile Billing billing;
  private static volatile AppUpdates updates;
  private static volatile Reviews reviews;
  private static volatile Integrity integrity;

  private PlayStore() {}

  public static void install(PluginContext context) {
    Application app = context.application();
    billing = new Billing(app);
    updates = new AppUpdates(app);
    reviews = new Reviews(app);
    integrity = new Integrity(app);
    service(app, "billing", "com.google.android.finsky.billing.iab.InAppBillingService",
        "com.android.vending.billing.InAppBillingService.BIND", BillingService::new);
    service(app, "update", "com.google.android.finsky.installservice.DevTriggeredUpdateService",
        "com.google.android.play.core.install.BIND_UPDATE_SERVICE", AppUpdates.Service::new);
    service(app, "review", "com.google.android.finsky.inappreviewservice.InAppReviewService",
        "com.google.android.finsky.BIND_IN_APP_REVIEW_SERVICE", Reviews.Service::new);
    service(app, "integrity", "com.google.android.finsky.integrityservice.IntegrityService",
        "com.google.android.play.core.integrityservice.BIND_INTEGRITY_SERVICE", Integrity.Classic::new);
    service(app, "integrity", "com.google.android.finsky.expressintegrityservice.ExpressIntegrityService",
        "com.google.android.play.core.expressintegrityservice.BIND_EXPRESS_INTEGRITY_SERVICE", Integrity.Standard::new);
    context.addActivityResultHandler((from, intent, answer) -> billing.start(from, intent, answer)
        || updates.start(from, intent, answer) || reviews.start(from, intent, answer)
        || integrity.start(from, intent, answer));
    PlayServices.command("billing", args -> billing.command(args));
    PlayServices.command("update", args -> updates.command(args));
    PlayServices.command("review", args -> reviews.command(args));
    PlayServices.command("integrity", args -> integrity.command(args));
  }

  private static void service(Application app, String part, String name, String action, Supplier<GmsBinder> answers) {
    ComponentName service = new ComponentName(GmsPackages.PLAY_STORE, name);
    GmsPackages.install(app, service, action);
    PlayServices.serve(part, service, i -> i != null && action.equals(i.getAction()), i -> answers.get());
  }

  // Of the app as it is: a client keeps its binder from one test to the next.

  static Billing billing() {
    return billing;
  }

  static AppUpdates updates() {
    return updates;
  }

  static Reviews reviews() {
    return reviews;
  }

  static Integrity integrity() {
    return integrity;
  }
}
