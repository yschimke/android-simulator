package ee.schimke.composeai.simulator.apksim.play.signin;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.*;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Intent;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import dev.apksim.plugin.ActivityResultHandler;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import ee.schimke.composeai.simulator.apksim.play.signin.GoogleAccounts.Account;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * The services behind {@code GoogleSignIn} and {@code Identity}. Call numbers are the client's.
 * A client keeps its binder from one test to the next, so these ask for the app as it is ({@link SignIn#app}).
 */
final class SignInServices {
  private static final int SIGN_IN_REQUIRED = 4;
  private static final int CANCELED = 16;  // also what One Tap says when there is nothing to offer
  private static final String IDENTITY = "com.google.android.gms.auth.api.identity.internal.";

  private SignInServices() {}

  /** An answer of a status and one object, null when it failed. */
  private static void answer(IBinder callback, String descriptor, int code, String message, Consumer<Parcel> result) {
    GmsBinder.send(callback, descriptor, 1, p -> {
      p.writeInt(1);
      GmsBinder.writeStatus(p, code, message, null);
      p.writeInt(result == null ? 0 : 1);
      if (result != null) result.accept(p);
    });
  }

  private static Consumer<Parcel> holding(PendingIntent screen) {
    return p -> {
      int o = beginSafeParcel(p);
      writeParcelableField(p, 1, out -> screen.writeToParcel(out, 0));
      finishSafeParcel(p, o);
    };
  }

  private static byte[] status(int code, String message) {
    return SafeParcels.bytes(p -> GmsBinder.writeStatus(p, code, message, null));
  }

  /** ISignInService of GoogleSignInClient: silentSignIn, signOut and revokeAccess (signing in is an activity). */
  static final class Legacy extends GmsBinder {
    private static final String CALLBACKS = "com.google.android.gms.auth.api.signin.internal.ISignInCallbacks";

    Legacy() {
      super("com.google.android.gms.auth.api.signin.internal.ISignInService", List.of());
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) throws RemoteException {
      IBinder callback = data.readStrongBinder();
      Fields options = readArgument(data);
      switch (code) {
        case 101 -> {
          Account current = GoogleAccounts.current(SignIn.app());
          send(callback, CALLBACKS, code, p -> {
            p.writeInt(current == null ? 0 : 1);
            if (current != null) SignIn.writeAccount(p, current, options);
            p.writeInt(1);
            writeStatus(p, current == null ? SIGN_IN_REQUIRED : STATUS_SUCCESS, null, null);
          });
        }
        case 102, 103 -> {
          // After either, silentSignIn has nobody.
          if (code == 102) GoogleAccounts.signOut(SignIn.app());
          else GoogleAccounts.revoke(SignIn.app());
          send(callback, CALLBACKS, code, p -> {
            p.writeInt(1);
            writeStatus(p, STATUS_SUCCESS, null, null);
          });
        }
        default -> {
          return false;
        }
      }
      reply.writeNoException();
      return true;
    }
  }

  /** SignInClient: One Tap, and the "Sign in with Google" button. */
  static final class OneTap extends GmsBinder {
    OneTap() {
      super(IDENTITY + "ISignInService", List.of("auth_api_credentials_begin_sign_in 9",
          "auth_api_credentials_sign_out", "auth_api_credentials_get_sign_in_intent 6"));
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) throws RemoteException {
      IBinder callback = data.readStrongBinder();
      switch (code) {
        case 1 -> {
          Fields request = readArgument(data);
          Fields google = request.object(2);
          Fields passwords = request.object(1);
          List<Account> offered = new ArrayList<>();
          String client = google == null ? null : google.string(2);
          String nonce = google == null ? null : google.string(3);
          if (google != null && google.integer(1, 0) != 0) {
            offered.addAll(google.integer(4, 0) != 0 ? GoogleAccounts.authorized(SignIn.app()) : GoogleAccounts.onDevice());
          }
          if (passwords != null && passwords.integer(1, 0) != 0) offered.addAll(GoogleAccounts.passwords(SignIn.app()));
          boolean none = offered.isEmpty();
          answer(callback, IDENTITY + "IBeginSignInCallback", none ? CANCELED : STATUS_SUCCESS,
              none ? "Cannot find a matching credential." : null,
              none ? null : holding(SignIn.screen((over, answer) -> signIn(over, offered, client, nonce, answer))));
        }
        case 2 -> {
          GoogleAccounts.signOut(SignIn.app());
          sendStatus(callback, STATUS_SUCCESS, null);
        }
        case 3 -> {
          Fields request = readArgument(data);
          String client = request.string(1);
          String nonce = request.string(4);
          PendingIntent screen = SignIn.screen(
              (over, answer) -> signIn(over, GoogleAccounts.onDevice(), client, nonce, answer));
          answer(callback, IDENTITY + "IGetSignInIntentCallback", STATUS_SUCCESS, null, p -> screen.writeToParcel(p, 0));
        }
        default -> {
          return false;
        }
      }
      reply.writeNoException();
      return true;
    }

    private void signIn(Activity over, List<Account> offered, String client, String nonce, ActivityResultHandler.ResultCallback answer) {
      AccountChooser.choose(over, SignIn.app(), offered, account -> {
        if (account == null) {
          answer.deliver(Activity.RESULT_CANCELED, new Intent().putExtra("status", status(CANCELED, "Canceled by the user.")));
          return;
        }
        if (account.google()) GoogleAccounts.authorize(SignIn.app(), account);
        answer.deliver(Activity.RESULT_OK, new Intent().putExtra("status", status(STATUS_SUCCESS, null))
            .putExtra("sign_in_credential", SafeParcels.bytes(p -> {
              int o = beginSafeParcel(p);
              writeStringField(p, 1, account.email());
              if (account.google()) {
                writeStringField(p, 2, account.name());
                writeStringField(p, 3, account.givenName());
                writeStringField(p, 4, account.familyName());
                writeStringField(p, 7, GoogleAccounts.idToken(account, client, nonce));
              }
              writeStringField(p, 6, account.password());
              finishSafeParcel(p, o);
            })));
      });
    }
  }

  /** AuthorizationClient. The user is not asked: every scope is granted, for the account asked for or the last one. */
  static final class Authorization extends GmsBinder {
    Authorization() {
      super(IDENTITY + "IAuthorizationService", List.of("auth_api_credentials_authorize", "auth_api_credentials_revoke_access",
          "auth_api_credentials_clear_token"));
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) throws RemoteException {
      IBinder callback = data.readStrongBinder();
      Fields request = readArgument(data);
      switch (code) {
        case 1 -> {
          List<Account> known = GoogleAccounts.authorized(SignIn.app());
          android.accounts.Account asked = request.parcelable(5, android.accounts.Account.CREATOR);
          List<Account> accounts = asked != null
              ? GoogleAccounts.onDevice().stream().filter(a -> a.email().equalsIgnoreCase(asked.name)).toList()
              : known.isEmpty() ? GoogleAccounts.onDevice() : known;
          boolean none = accounts.isEmpty();
          answer(callback, IDENTITY + "IAuthorizationCallback", none ? CANCELED : STATUS_SUCCESS,
              none ? "No such account on the device." : null, none ? null : p -> writeResult(p, accounts.get(0), request));
        }
        case 3, 4 -> {
          if (code == 3) GoogleAccounts.revoke(SignIn.app());
          sendStatus(callback, STATUS_SUCCESS, null);
        }
        default -> {
          return false;
        }
      }
      reply.writeNoException();
      return true;
    }

    private static void writeResult(Parcel p, Account account, Fields request) {
      String client = request.string(2);
      List<String> scopes = new ArrayList<>();
      for (Fields scope : request.objects(1)) scopes.add(scope.string(2));
      String code = request.integer(3, 0) != 0 ? GoogleAccounts.authorizationCode() : null;
      String idToken = request.integer(4, 0) != 0 ? GoogleAccounts.idToken(account, client, null) : null;
      int o = beginSafeParcel(p);
      writeStringField(p, 1, code);
      writeStringField(p, 2, GoogleAccounts.accessToken());
      writeStringField(p, 3, idToken);
      writeParcelableField(p, 4, out -> out.writeStringList(scopes));
      writeParcelableField(p, 5, out -> GoogleAccounts.writeSignInAccount(out, account, scopes, idToken, code));
      finishSafeParcel(p, o);
    }
  }

  /** CredentialSavingClient: a password is saved as soon as the app starts the screen that would ask for it. */
  static final class Saving extends GmsBinder {
    Saving() {
      super(IDENTITY + "ICredentialSavingService", List.of("auth_api_credentials_save_password 4"));
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) throws RemoteException {
      if (code != 2) return false;
      IBinder callback = data.readStrongBinder();
      Fields password = readArgument(data).object(1);
      String user = password.string(1);
      String secret = password.string(2);
      answer(callback, IDENTITY + "ISavePasswordCallback", STATUS_SUCCESS, null,
          holding(SignIn.screen((over, answer) -> {
            GoogleAccounts.savePassword(SignIn.app(), user, secret);
            answer.deliver(Activity.RESULT_OK, null);
          })));
      reply.writeNoException();
      return true;
    }
  }
}
