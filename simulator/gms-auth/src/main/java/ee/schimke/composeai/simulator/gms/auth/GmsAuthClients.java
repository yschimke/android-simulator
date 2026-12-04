package ee.schimke.composeai.simulator.gms.auth;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import java.lang.reflect.InvocationHandler;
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

  public static Object lastSignedInAccount(Context context, ClassLoader loader) {
    return using(context).buildGoogleSignInAccount(loader);
  }

  /**
   * {@code GoogleSignIn.getSignedInAccountFromIntent}: a task that is already complete, as Play
   * services' is, since callers such as an {@code ActivityResultContract} read it at once. Success
   * signs the account in to this app, making it a returning user.
   */
  public static Object signedInAccountFromIntent(Context context, ClassLoader loader) {
    GmsAuth engine = using(context);
    Exception err = authError(engine, loader);
    if (err != null) return GmsAuthTasks.immediateFailure(loader, err);
    Object account = engine.buildGoogleSignInAccount(loader);
    if (account == null) {
      return GmsAuthTasks.immediateFailure(
          loader,
          GmsAuthTasks.apiException(loader, GmsAuth.STATUS_SIGN_IN_REQUIRED, "Sign-in required"));
    }
    engine.markAuthorized();
    return GmsAuthTasks.immediateResult(loader, account);
  }

  /**
   * {@code GoogleSignInClient.getSignInIntent}: the simulator's sign-in UI, which answers {@code
   * RESULT_OK} (or {@code RESULT_CANCELED} under {@code errorCode} 16), in place of Play services'
   * account picker, which no activity on the device handles.
   */
  public static Intent googleSignInIntent(Context context) {
    using(context);
    return new Intent(GmsAuth.ACTION_SIGN_IN_RESULT);
  }

  /** {@code GoogleSignInClient.signOut}: signs the account out, completing on the main thread. */
  public static Object googleSignOut(Context context, ClassLoader loader) {
    GmsAuth engine = using(context);
    Exception gmsErr = GmsAuthTasks.playServicesError(loader);
    if (gmsErr != null) return GmsAuthTasks.deferredFailure(loader, engine.mainExecutor(), gmsErr);
    engine.signOut();
    return GmsAuthTasks.deferredResult(loader, engine.mainExecutor(), null);
  }

  /**
   * {@code GoogleSignInClient.revokeAccess}: signs out and forgets that the account signed in to
   * this app, so it is no longer a returning user.
   */
  public static Object googleRevokeAccess(Context context, ClassLoader loader) {
    GmsAuth engine = using(context);
    Exception gmsErr = GmsAuthTasks.playServicesError(loader);
    if (gmsErr != null) return GmsAuthTasks.deferredFailure(loader, engine.mainExecutor(), gmsErr);
    engine.revokeAccess();
    return GmsAuthTasks.deferredResult(loader, engine.mainExecutor(), null);
  }

  /**
   * {@code GoogleSignInClient.silentSignIn}: the account when one is signed in, else {@code
   * SIGN_IN_REQUIRED}; an {@code errorCode} fails it.
   */
  public static Object googleSilentSignIn(Context context, ClassLoader loader) {
    GmsAuth engine = using(context);
    Exception err = authError(engine, loader);
    if (err != null) return GmsAuthTasks.deferredFailure(loader, engine.mainExecutor(), err);
    Object account = engine.buildGoogleSignInAccount(loader);
    if (account == null) {
      return GmsAuthTasks.deferredFailure(
          loader,
          engine.mainExecutor(),
          GmsAuthTasks.apiException(loader, GmsAuth.STATUS_SIGN_IN_REQUIRED, "Sign-in required"));
    }
    return GmsAuthTasks.deferredResult(loader, engine.mainExecutor(), account);
  }

  public static Object startSmsRetriever(Context context, ClassLoader loader) {
    GmsAuth engine = using(context);
    Exception gmsErr = GmsAuthTasks.playServicesError(loader);
    if (gmsErr != null) {
      return GmsAuthTasks.deferredFailure(loader, engine.mainExecutor(), gmsErr);
    }
    engine.markSmsRetrieverActive(true);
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
          return ok(engine.buildAuthorizationResult(loader));
        case "getAuthorizationResultFromIntent":
          Exception err = authError(engine, loader);
          if (err != null) throw err;
          return engine.buildAuthorizationResult(loader);
        default:
          return ok(null);
      }
    }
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
