package ee.schimke.composeai.simulator.apksim.play.signin;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.*;

import android.app.Activity;
import android.app.Application;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Binder;
import android.os.Parcel;
import android.os.Parcelable;
import dev.apksim.plugin.ActivityResultHandler;
import dev.apksim.plugin.PluginContext;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsPackages;
import ee.schimke.composeai.simulator.apksim.play.gms.PlayServices;
import ee.schimke.composeai.simulator.apksim.play.gms.Screens;
import ee.schimke.composeai.simulator.apksim.play.signin.GoogleAccounts.Account;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Signing in with Google: {@code GoogleSignIn}, {@code Identity} (One Tap, authorization, saved passwords), Credential
 * Manager and Restore Credentials. The accounts and every token are made up ({@link GoogleAccounts}).
 */
public final class SignIn {
  private static final String SIGN_IN = "com.google.android.gms.auth.GOOGLE_SIGN_IN";
  private static final String RESTORE_ACTION = "com.google.android.gms.auth.blockstore.restorecredential.service.START_RESTORE_CRED";
  private static final ComponentName RESTORE =
      new ComponentName(GmsPackages.GMS, "com.google.android.gms.auth.blockstore.restorecredential.service.RestoreCredentialService");
  private static final int ERROR_CANCELED = 13;

  private static volatile Application app;

  private SignIn() {}

  public static void install(PluginContext context) {
    Application app = context.application();
    SignIn.app = app;
    service(app, "signin.service.", "SignInService", SignInServices.Legacy::new);
    service(app, "identity.service.signin.", "IdentitySignInService", SignInServices.OneTap::new);
    service(app, "identity.service.authorization.", "AuthorizationService", SignInServices.Authorization::new);
    service(app, "identity.service.credentialsaving.", "CredentialSavingService", SignInServices.Saving::new);
    RestoreKeys.install(app);
    GmsPackages.install(app, RESTORE, RESTORE_ACTION);
    PlayServices.serve("google restore-key", RESTORE, i -> i != null && RESTORE_ACTION.equals(i.getAction()), i -> new RestoreKeys());
    CredentialService.install(context);
    PlayServices.command("google", args -> AccountChooser.command(app, args));
    context.addActivityResultHandler((from, intent, answer) -> start(app, from, intent, answer));
  }

  static Application app() {
    return app;
  }

  public static void reset() {
    Screens.reset();
    GoogleAccounts.reset();
    AccountChooser.reset();
  }

  private static void service(Application app, String service, String name, Supplier<Binder> binder) {
    String action = "com.google.android.gms.auth.api." + service + "START";
    ComponentName component = new ComponentName(GmsPackages.GMS, "com.google.android.gms.auth.api." + name);
    GmsPackages.install(app, component, action);
    PlayServices.serve("google", component, i -> i != null && action.equals(i.getAction()), i -> binder.get());
  }

  /** A PendingIntent that shows {@code screen} when the app starts it. */
  static PendingIntent screen(Screens.Screen screen) {
    return Screens.pending(app, screen);
  }

  private static boolean start(Application app, Activity from, Intent intent, ActivityResultHandler.ResultCallback answer) {
    if (!GmsPackages.GMS.equals(intent.getPackage())) return false;
    if (Screens.start(from, intent, answer)) return true;
    if (!SIGN_IN.equals(intent.getAction())) return false;
    Fields options = optionsOf(intent);
    AccountChooser.choose(from, app, GoogleAccounts.onDevice(), account -> {
      if (account == null) {
        answer.deliver(Activity.RESULT_CANCELED, new Intent().putExtra("errorCode", ERROR_CANCELED));
        return;
      }
      GoogleAccounts.authorize(app, account);
      answer.deliver(Activity.RESULT_OK, new Intent().putExtra("signInAccount",
          clientObject(app, "com.google.android.gms.auth.api.signin.SignInAccount", p -> {
            int o = beginSafeParcel(p);
            writeStringField(p, 4, account.email());  // these two are required, and nothing reads them
            writeParcelableField(p, 7, out -> writeAccount(out, account, options));
            writeStringField(p, 8, account.id());
            finishSafeParcel(p, o);
          })));
    });
    return true;
  }

  /** The GoogleSignInOptions in the SignInConfiguration the client starts Play services with, null for none. */
  private static Fields optionsOf(Intent intent) {
    Parcelable config = intent.getParcelableExtra("config", Parcelable.class);
    if (config == null) return null;
    Parcel p = Parcel.obtain();  // (not recycled: the fields are read from it later)
    config.writeToParcel(p, 0);
    p.setDataPosition(0);
    Fields read = read(p);
    return read == null ? null : read.object(5);
  }

  /** A GoogleSignInAccount for GoogleSignInOptions: tokens only when they ask for them. */
  static void writeAccount(Parcel p, Account account, Fields options) {
    List<String> scopes = new ArrayList<>();
    if (options != null) for (Fields scope : options.objects(2)) scopes.add(scope.string(2));
    String client = options == null ? null : options.string(7);
    boolean idToken = options != null && options.integer(4, 0) != 0;
    boolean code = options != null && options.integer(5, 0) != 0;
    GoogleAccounts.writeSignInAccount(p, account, scopes,
        idToken ? GoogleAccounts.idToken(account, client, null) : null, code ? GoogleAccounts.authorizationCode() : null);
  }
}
