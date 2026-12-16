package ee.schimke.composeai.simulator.gms.auth;

import android.app.PendingIntent;
import ee.schimke.composeai.simulator.PlayServices;
import android.content.Context;
import android.content.Intent;
import java.lang.reflect.InvocationHandler;
import java.util.ArrayList;
import java.util.List;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * Dynamic proxy factories for Play services Auth & Identity client interfaces ({@code SignInClient},
 * {@code AuthorizationClient}, {@code CredentialSavingClient}) plus helpers for {@code
 * GoogleSignIn}, {@code SmsRetriever}, and {@code Fido}.
 */
public final class GmsAuthClients {

  static final String SIGN_IN_CLIENT = "com.google.android.gms.auth.api.identity.SignInClient";
  static final String AUTHORIZATION_CLIENT =
      "com.google.android.gms.auth.api.identity.AuthorizationClient";
  static final String CREDENTIAL_SAVING_CLIENT =
      "com.google.android.gms.auth.api.identity.CredentialSavingClient";

  private GmsAuthClients() {}

  public static Object signInClient(Context context, ClassLoader loader) {
    GmsAuth engine = using(context);
    return newProxy(loader, SIGN_IN_CLIENT, new SignInHandler(engine, loader));
  }

  public static Object authorizationClient(Context context, ClassLoader loader) {
    GmsAuth engine = using(context);
    return newProxy(loader, AUTHORIZATION_CLIENT, new AuthorizationHandler(engine, loader));
  }

  public static Object credentialSavingClient(Context context, ClassLoader loader) {
    GmsAuth engine = using(context);
    return newProxy(loader, CREDENTIAL_SAVING_CLIENT, new CredentialSavingHandler(engine, loader));
  }

  /**
   * {@code GoogleSignIn.getLastSignedInAccount}: the account once this app has signed in with it
   * (the picker, {@code silentSignIn} or {@code auth} {@code appSignedIn}), null before that, after
   * {@code GoogleSignInClient.signOut}, and while the device has no account.
   */
  public static Object lastSignedInAccount(Context context, ClassLoader loader) {
    return using(context).buildAppSignInAccount(loader);
  }

  /**
   * {@code GoogleSignIn.getSignedInAccountFromIntent}: a task that is already complete, as Play
   * services' is, since callers such as an {@code ActivityResultContract} read it at once. The
   * picker's result intent carries its outcome: the account it signed the app in with, {@code
   * SIGN_IN_CANCELLED} when the person backed out, or the error. Without one ({@code null}, or an
   * intent the picker did not answer) it is the device's account, or {@code SIGN_IN_REQUIRED}.
   */
  public static Object signedInAccountFromIntent(
      Context context, Intent data, ClassLoader loader) {
    GmsAuth engine = using(context);
    Exception gmsErr = GmsAuthTasks.playServicesError(loader);
    if (gmsErr != null) return GmsAuthTasks.immediateFailure(loader, gmsErr);
    int status = -1;
    if (data != null && data.hasExtra(GmsAuth.EXTRA_SIGN_IN_STATUS)) {
      status = data.getIntExtra(GmsAuth.EXTRA_SIGN_IN_STATUS, GmsAuth.STATUS_INTERNAL_ERROR);
    } else if (engine.errorCode() != 0) {
      status = engine.errorCode();
    }
    if (status > 0) {
      return GmsAuthTasks.immediateFailure(
          loader, GmsAuthTasks.apiException(loader, status, statusMessage(status)));
    }
    // The picker signed the app in with the account picked: read that one, not whichever account
    // is current by the time the app reads its result.
    Object picked = engine.buildAppSignInAccount(loader);
    if (picked != null) return GmsAuthTasks.immediateResult(loader, picked);
    if (status == 0) {
      return GmsAuthTasks.immediateFailure(
          loader,
          GmsAuthTasks.apiException(loader, GmsAuth.STATUS_SIGN_IN_REQUIRED, "Sign-in required"));
    }
    Object account = engine.buildGoogleSignInAccount(loader);
    if (account == null) {
      return GmsAuthTasks.immediateFailure(
          loader,
          GmsAuthTasks.apiException(loader, GmsAuth.STATUS_SIGN_IN_REQUIRED, "Sign-in required"));
    }
    engine.appSignIn();
    return GmsAuthTasks.immediateResult(loader, account);
  }

  private static String statusMessage(int status) {
    switch (status) {
      case GmsAuth.STATUS_SIGN_IN_CANCELLED:
        return "Sign in cancelled";
      case GmsAuth.STATUS_SIGN_IN_REQUIRED:
        return "Sign-in required";
      default:
        return "Simulated auth failure: " + status;
    }
  }

  /**
   * {@code GoogleSignInClient.getSignInIntent}: the simulator's account picker ({@code auth}
   * {@code picker}), in place of Play services', which no activity on the device handles.
   */
  public static Intent googleSignInIntent(Context context) {
    using(context);
    return new Intent(GmsAuth.ACTION_GOOGLE_SIGN_IN);
  }

  /**
   * {@code GoogleSignInClient.signOut}: the app forgets its account, completing on the main thread;
   * the device keeps it.
   */
  public static Object googleSignOut(Context context, ClassLoader loader) {
    GmsAuth engine = using(context);
    Exception gmsErr = GmsAuthTasks.playServicesError(loader);
    if (gmsErr != null) return GmsAuthTasks.deferredFailure(loader, engine.mainExecutor(), gmsErr);
    engine.appSignOut();
    return GmsAuthTasks.deferredResult(loader, engine.mainExecutor(), null);
  }

  /**
   * {@code GoogleSignInClient.revokeAccess}: signs the app out and forgets its grant, so a later
   * {@code silentSignIn} needs the picker again.
   */
  public static Object googleRevokeAccess(Context context, ClassLoader loader) {
    GmsAuth engine = using(context);
    Exception gmsErr = GmsAuthTasks.playServicesError(loader);
    if (gmsErr != null) return GmsAuthTasks.deferredFailure(loader, engine.mainExecutor(), gmsErr);
    engine.revokeAccess();
    return GmsAuthTasks.deferredResult(loader, engine.mainExecutor(), null);
  }

  /**
   * {@code GoogleSignInClient.silentSignIn}: the account, without the picker, for an app that has
   * signed in with it before (it stays a returning user after {@code signOut}, not after {@code
   * revokeAccess}); else {@code SIGN_IN_REQUIRED}. An {@code errorCode} fails it.
   */
  public static Object googleSilentSignIn(Context context, ClassLoader loader) {
    GmsAuth engine = using(context);
    Exception err = authError(engine, loader);
    if (err != null) return GmsAuthTasks.deferredFailure(loader, engine.mainExecutor(), err);
    if (!engine.silentSignIn()) {
      return GmsAuthTasks.deferredFailure(
          loader,
          engine.mainExecutor(),
          // Play services' own wording: the status code again ("4: 4: " as the message).
          GmsAuthTasks.apiException(loader, GmsAuth.STATUS_SIGN_IN_REQUIRED, "4: "));
    }
    return GmsAuthTasks.deferredResult(
        loader, engine.mainExecutor(), engine.buildGoogleSignInAccount(loader));
  }

  /** Play services' error, or on a watch (no SMS Retriever) {@code API_NOT_CONNECTED}. */
  private static Exception smsRetrieverError(ClassLoader loader) {
    Exception gmsErr = GmsAuthTasks.playServicesError(loader);
    if (gmsErr != null || !PlayServices.onWatch()) return gmsErr;
    return GmsAuthTasks.apiException(
        loader, 17, PlayServices.apiUnavailableMessage("SmsRetriever.API"));
  }

  public static Object startSmsRetriever(Context context, ClassLoader loader) {
    GmsAuth engine = using(context);
    Exception gmsErr = smsRetrieverError(loader);
    if (gmsErr != null) {
      return GmsAuthTasks.deferredFailure(loader, engine.mainExecutor(), gmsErr);
    }
    engine.markSmsRetrieverActive(true);
    return GmsAuthTasks.deferredResult(loader, engine.mainExecutor(), null);
  }

  /** {@code startSmsUserConsent(senderPhoneNumber)}: the next message with a code from it. */
  public static Object startSmsUserConsent(Context context, ClassLoader loader, String sender) {
    GmsAuth engine = using(context);
    Exception gmsErr = smsRetrieverError(loader);
    if (gmsErr != null) {
      return GmsAuthTasks.deferredFailure(loader, engine.mainExecutor(), gmsErr);
    }
    engine.startSmsUserConsent(sender);
    return GmsAuthTasks.deferredResult(loader, engine.mainExecutor(), null);
  }

  public static Object fidoPlatformAuthenticatorAvailable(Context context, ClassLoader loader) {
    GmsAuth engine = using(context);
    Exception gmsErr = GmsAuthTasks.playServicesError(loader);
    if (gmsErr != null) {
      return GmsAuthTasks.deferredFailure(loader, engine.mainExecutor(), gmsErr);
    }
    return GmsAuthTasks.deferredResult(loader, engine.mainExecutor(), engine.isFidoAvailable());
  }

  /** The engine, marked in use: every entry here is the app calling into sign-in. */
  private static GmsAuth using(Context context) {
    GmsAuth engine = GmsAuth.getOrCreate(context);
    engine.markUsed();
    return engine;
  }

  private static Exception authError(GmsAuth engine, ClassLoader loader) {
    Exception gmsErr = GmsAuthTasks.playServicesError(loader);
    if (gmsErr != null) return gmsErr;
    if (engine.errorCode() != 0) {
      return GmsAuthTasks.apiException(
          loader, engine.errorCode(), "Simulated auth failure: " + engine.errorCode());
    }
    return null;
  }

  private static Object newProxy(
      ClassLoader loader, String interfaceName, AuthProxyHandler handler) {
    try {
      Class<?> iface = Class.forName(interfaceName, false, loader);
      if (!iface.isInterface()) {
        throw new IllegalStateException(interfaceName + " is not an interface");
      }
      return Proxy.newProxyInstance(loader, new Class<?>[] {iface}, handler);
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException("Play services Auth class not found: " + interfaceName, e);
    }
  }

  private abstract static class AuthProxyHandler implements InvocationHandler {
    final GmsAuth engine;
    final ClassLoader loader;
    private final String label;

    AuthProxyHandler(GmsAuth engine, ClassLoader loader, String label) {
      this.engine = engine;
      this.loader = loader;
      this.label = label;
    }

    @Override
    public final Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
      String name = method.getName();
      if ("toString".equals(name) && method.getParameterCount() == 0) return "Simulated" + label;
      if ("hashCode".equals(name) && method.getParameterCount() == 0) {
        return System.identityHashCode(proxy);
      }
      if ("equals".equals(name) && method.getParameterCount() == 1) return proxy == args[0];
      if ("getApiKey".equals(name) && method.getParameterCount() == 0) return null;

      Exception err = authError(engine, loader);
      if (err != null && returnsTask(method)) {
        return GmsAuthTasks.deferredFailure(loader, engine.mainExecutor(), err);
      }
      return handle(name, method, args == null ? new Object[0] : args);
    }

    abstract Object handle(String name, Method method, Object[] args) throws Exception;

    Object ok(Object value) {
      return GmsAuthTasks.deferredResult(loader, engine.mainExecutor(), value);
    }

    Object fail(Exception error) {
      return GmsAuthTasks.deferredFailure(loader, engine.mainExecutor(), error);
    }

    private static boolean returnsTask(Method method) {
      return "com.google.android.gms.tasks.Task".equals(method.getReturnType().getName());
    }
  }

  private static final class SignInHandler extends AuthProxyHandler {
    SignInHandler(GmsAuth engine, ClassLoader loader) {
      super(engine, loader, "SignInClient");
    }

    @Override
    Object handle(String name, Method method, Object[] args) throws Exception {
      switch (name) {
        case "beginSignIn":
          if (!engine.isSignedIn()) {
            return fail(
                GmsAuthTasks.apiException(
                    loader, GmsAuth.STATUS_SIGN_IN_REQUIRED, "No signed-in account"));
          }
          return ok(engine.buildBeginSignInResult(loader));
        case "getSignInIntent":
          PendingIntent pi =
              engine.context() != null
                  ? PendingIntent.getActivity(
                      engine.context(),
                      0,
                      new Intent(GmsAuth.ACTION_SIGN_IN_RESULT),
                      PendingIntent.FLAG_IMMUTABLE)
                  : null;
          return ok(pi);
        case "getSignInCredentialFromIntent":
          Exception err = authError(engine, loader);
          if (err != null) throw err;
          if (!engine.isSignedIn()) {
            throw GmsAuthTasks.apiException(
                loader, GmsAuth.STATUS_SIGN_IN_REQUIRED, "No signed-in account");
          }
          return engine.buildSignInCredential(loader);
        case "signOut":
          engine.signOut();
          return ok(null);
        case "getPhoneNumberHintIntent":
          return ok(
              engine.context() != null
                  ? PendingIntent.getActivity(
                      engine.context(),
                      0,
                      new Intent(GmsAuth.ACTION_PHONE_NUMBER_HINT),
                      PendingIntent.FLAG_IMMUTABLE)
                  : null);
        case "getPhoneNumberFromIntent":
          {
            Intent data = args.length > 0 ? (Intent) args[0] : null;
            if (data == null) {
              throw GmsAuthTasks.apiException(loader, GmsAuth.STATUS_INTERNAL_ERROR, null);
            }
            String number = data.getStringExtra(GmsAuth.EXTRA_PHONE_NUMBER);
            if (number == null) {
              throw GmsAuthTasks.apiException(
                  loader, GmsAuth.STATUS_CANCELED, "[16] Cancelled by user.");
            }
            return number;
          }
        default:
          return ok(null);
      }
    }
  }

  private static final class AuthorizationHandler extends AuthProxyHandler {
    AuthorizationHandler(GmsAuth engine, ClassLoader loader) {
      super(engine, loader, "AuthorizationClient");
    }

    @Override
    Object handle(String name, Method method, Object[] args) throws Exception {
      switch (name) {
        case "authorize":
          if (!engine.isSignedIn()) {
            return fail(
                GmsAuthTasks.apiException(
                    loader, GmsAuth.STATUS_SIGN_IN_REQUIRED, "No signed-in account"));
          }
          {
            List<String> requested = requestedScopes(args.length > 0 ? args[0] : null);
            if (engine.hasGrant(requested)) return ok(engine.buildAuthorizationResult(loader));
            // The first request for these scopes: Play services' "Choose an account" screen,
            // which the app starts from the result's PendingIntent.
            int grantRequest = engine.awaitGrant(requested);
            // Its own request code, so each resolution is a distinct PendingIntent with its id.
            PendingIntent resolution =
                engine.context() != null
                    ? PendingIntent.getActivity(
                        engine.context(),
                        grantRequest,
                        new Intent(GmsAuth.ACTION_GOOGLE_SIGN_IN)
                            .putExtra(GmsAuth.EXTRA_GRANT_REQUEST, grantRequest),
                        PendingIntent.FLAG_IMMUTABLE)
                    : null;
            return ok(engine.buildAuthorizationResolution(loader, resolution));
          }
        case "getAuthorizationResultFromIntent":
          {
            Exception err = authError(engine, loader);
            if (err != null) throw err;
            Intent data = args.length > 0 ? (Intent) args[0] : null;
            int status =
                data == null
                    ? GmsAuth.STATUS_CANCELED
                    : data.getIntExtra(GmsAuth.EXTRA_SIGN_IN_STATUS, 0);
            int grantRequest = data == null ? -1 : data.getIntExtra(GmsAuth.EXTRA_GRANT_REQUEST, -1);
            if (engine.takeVoidedGrant(grantRequest)) {
              // Its consent is gone (the account left the device, or its access was revoked): no
              // grant, and no token for it.
              throw GmsAuthTasks.apiException(
                  loader, GmsAuth.STATUS_SIGN_IN_REQUIRED, "Authorization no longer granted");
            }
            String consenting = engine.finishGrant(status, grantRequest);
            if (status == GmsAuth.STATUS_SIGN_IN_CANCELLED) status = GmsAuth.STATUS_CANCELED;
            if (status != 0) {
              throw GmsAuthTasks.apiException(
                  loader,
                  status,
                  status == GmsAuth.STATUS_CANCELED ? "[16] Cancelled by user." : null);
            }
            return engine.buildAuthorizationResult(loader, consenting);
          }
        default:
          return ok(null);
      }
    }
  }

  /** {@code AuthorizationRequest.getRequestedScopes()}'s scope URIs. */
  private static List<String> requestedScopes(Object request) {
    List<String> out = new ArrayList<>();
    if (request == null) return out;
    try {
      Object scopes = request.getClass().getMethod("getRequestedScopes").invoke(request);
      if (scopes instanceof List) {
        for (Object scope : (List<?>) scopes) {
          out.add((String) scope.getClass().getMethod("getScopeUri").invoke(scope));
        }
      }
    } catch (ReflectiveOperationException e) {
      // An older library: the request's scopes are not read, so any grant covers it.
    }
    return out;
  }

  private static final class CredentialSavingHandler extends AuthProxyHandler {
    CredentialSavingHandler(GmsAuth engine, ClassLoader loader) {
      super(engine, loader, "CredentialSavingClient");
    }

    @Override
    Object handle(String name, Method method, Object[] args) throws Exception {
      switch (name) {
        case "savePassword":
          return ok(engine.buildSavePasswordResult(loader));
        case "saveAccountLinkingToken":
          return ok(engine.buildSaveAccountLinkingTokenResult(loader));
        case "getStatusFromIntent":
          return GmsAuthTasks.status(
              loader, engine.errorCode(), engine.errorCode() == 0 ? "OK" : "ERROR");
        default:
          return ok(null);
      }
    }
  }
}
