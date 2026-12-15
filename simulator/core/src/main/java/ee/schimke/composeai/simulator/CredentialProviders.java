package ee.schimke.composeai.simulator;

import android.app.PendingIntent;
import android.app.slice.Slice;
import android.app.slice.SliceItem;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.content.pm.SigningInfo;
import android.credentials.CreateCredentialRequest;
import android.credentials.CredentialOption;
import android.credentials.GetCredentialRequest;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.RemoteException;
import android.provider.Settings;
import android.service.credentials.Action;
import android.service.credentials.BeginCreateCredentialRequest;
import android.service.credentials.BeginCreateCredentialResponse;
import android.service.credentials.BeginGetCredentialOption;
import android.service.credentials.BeginGetCredentialRequest;
import android.service.credentials.BeginGetCredentialResponse;
import android.service.credentials.CallingAppInfo;
import android.service.credentials.CreateEntry;
import android.service.credentials.CredentialEntry;
import android.service.credentials.CredentialProviderService;
import android.text.TextUtils;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Credential Manager's third-party providers: other apps of the device whose {@code
 * CredentialProviderService} the user enabled ({@code Settings.Secure} {@code credential_service},
 * as {@code adb shell settings put secure credential_service <component>:…} sets it on a device).
 * The system binds each (as only it may: {@code BIND_CREDENTIAL_PROVIDER_SERVICE}), asks it for
 * entries with {@code onBeginCreateCredential} / {@code onBeginGetCredential}, shows them on its
 * sheets beside Google Password Manager's, and starts the chosen entry's PendingIntent in the
 * provider's app for a result, with the full request in its extras ({@code
 * EXTRA_CREATE_CREDENTIAL_REQUEST} / {@code EXTRA_GET_CREDENTIAL_REQUEST}); the provider's activity
 * answers with {@code EXTRA_*_RESPONSE} or {@code EXTRA_*_EXCEPTION}.
 *
 * <p>The provider service's binder interface is hidden API, so the calls are written as the
 * AIDL-generated proxy writes them: the interface token, the request as a typed parcelable, the
 * callback binder, one way.
 */
final class CredentialProviders {

  static final String SERVICE_INTERFACE = CredentialProviderService.SERVICE_INTERFACE;
  static final String SETTING = "credential_service";

  private static final String SERVICE_DESCRIPTOR =
      "android.service.credentials.ICredentialProviderService";
  private static final String GET_CALLBACK =
      "android.service.credentials.IBeginGetCredentialCallback";
  private static final String CREATE_CALLBACK =
      "android.service.credentials.IBeginCreateCredentialCallback";
  private static final int ON_BEGIN_GET = IBinder.FIRST_CALL_TRANSACTION;
  private static final int ON_BEGIN_CREATE = IBinder.FIRST_CALL_TRANSACTION + 1;
  private static final int ON_CLEAR = IBinder.FIRST_CALL_TRANSACTION + 2;
  private static final String CLEAR_CALLBACK =
      "android.service.credentials.IClearCredentialStateCallback";
  private static final int ON_SUCCESS = IBinder.FIRST_CALL_TRANSACTION;
  private static final int ON_FAILURE = IBinder.FIRST_CALL_TRANSACTION + 1;

  /** How long the system waits for every provider's begin answer before it shows what it has. */
  static volatile long beginTimeoutMs = 5_000;

  /** The system's Credential Manager UI, a system app on every device since Android 14. */
  static final String SYSTEM_UI_PACKAGE = "com.android.credentialmanager";

  private CredentialProviders() {}

  /**
   * Before {@code Application.onCreate()}: the system's Credential Manager UI package is on the
   * device, as a system app, so a provider that looks it up (KeePassDX checks who started its
   * activity) finds it.
   */
  public static void install(Context context) {
    org.robolectric.shadows.ShadowPackageManager packages =
        org.robolectric.shadow.api.Shadow.extract(context.getPackageManager());
    android.content.pm.ApplicationInfo application = new android.content.pm.ApplicationInfo();
    application.packageName = SYSTEM_UI_PACKAGE;
    application.flags =
        android.content.pm.ApplicationInfo.FLAG_SYSTEM | android.content.pm.ApplicationInfo.FLAG_INSTALLED;
    application.enabled = true;
    android.content.pm.PackageInfo info = new android.content.pm.PackageInfo();
    info.packageName = SYSTEM_UI_PACKAGE;
    info.applicationInfo = application;
    packages.installPackage(info);
  }

  /** One entry a provider offered: a place to save, a credential, or an unlock. */
  static final class Entry {
    final ComponentName provider;
    final String providerLabel;
    /** {@code create}, {@code credential} or {@code unlock}. */
    final String kind;
    final String title;
    final String subtitle;
    final String type;
    /** For a credential entry, the begin option it answers ({@code BeginGetCredentialOption}). */
    final String optionId;
    final PendingIntent pendingIntent;

    Entry(
        ComponentName provider,
        String providerLabel,
        String kind,
        String title,
        String subtitle,
        String type,
        String optionId,
        PendingIntent pendingIntent) {
      this.provider = provider;
      this.providerLabel = providerLabel;
      this.kind = kind;
      this.title = title;
      this.subtitle = subtitle;
      this.type = type;
      this.optionId = optionId;
      this.pendingIntent = pendingIntent;
    }
  }

  /**
   * The enabled third-party providers: {@code credential_service}'s components that are another
   * app's of this device (Google Password Manager, Play services', is the simulator's own).
   */
  static List<ComponentName> enabled(Context app) {
    String setting = Settings.Secure.getString(app.getContentResolver(), SETTING);
    if (setting == null || setting.isEmpty() || !DeviceBus.enabled()) return Collections.emptyList();
    List<ComponentName> out = new ArrayList<>();
    for (String flat : setting.split(":")) {
      ComponentName component = ComponentName.unflattenFromString(flat.trim());
      if (component == null || component.getPackageName().equals("com.google.android.gms")) continue;
      Intent service = new Intent(SERVICE_INTERFACE).setComponent(component);
      if (DeviceServices.ownerOf(service) != null) out.add(component);
    }
    return out;
  }

  /** A provider's label, as the system's sheets name it: its service's, else its app's. */
  static String label(Context app, ComponentName component) {
    PackageManager pm = app.getPackageManager();
    try {
      ServiceInfo info = pm.getServiceInfo(component, PackageManager.GET_META_DATA);
      CharSequence label = info.loadLabel(pm);
      if (label != null && label.length() > 0) return label.toString();
    } catch (PackageManager.NameNotFoundException | RuntimeException e) {
      // Fall back to the package.
    }
    return component.getPackageName();
  }

  /** The calling app as the system describes it to a provider: package and signing info. */
  static CallingAppInfo callingAppInfo(Context app) {
    SigningInfo signing = null;
    try {
      signing =
          app.getPackageManager()
              .getPackageInfo(app.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES)
              .signingInfo;
    } catch (PackageManager.NameNotFoundException | RuntimeException e) {
      // None to give.
    }
    return new CallingAppInfo(app.getPackageName(), signing == null ? new SigningInfo() : signing);
  }

  /** Asks every enabled provider where it can save [request]: its create entries, on [done]. */
  static void beginCreate(Context app, CreateCredentialRequest request, Consumer<List<Entry>> done) {
    if (request.isSystemProviderRequired()) {
      // Only the system's provider may answer it: no third-party provider is asked.
      new Handler(Looper.getMainLooper()).post(() -> done.accept(new ArrayList<>()));
      return;
    }
    BeginCreateCredentialRequest begin =
        new BeginCreateCredentialRequest(
            request.getType(), request.getCandidateQueryData(), callingAppInfo(app));
    ask(app, ON_BEGIN_CREATE, CREATE_CALLBACK, component -> begin,
        BeginCreateCredentialResponse.CREATOR, done,
        (component, label, response) -> {
          List<Entry> out = new ArrayList<>();
          for (CreateEntry entry : response.getCreateEntries()) {
            Texts texts = texts(entry.getSlice());
            out.add(
                new Entry(component, label, "create", texts.title, texts.subtitle,
                    request.getType(), null, texts.action));
          }
          return out;
        });
  }

  /**
   * Asks every enabled provider for credentials for [request]: its credential entries and its
   * unlock actions (a locked vault's "Select to unlock"), on [done].
   */
  static void beginGet(Context app, GetCredentialRequest request, Consumer<List<Entry>> done) {
    ask(app, ON_BEGIN_GET, GET_CALLBACK, component -> beginGetFor(app, request, component),
        BeginGetCredentialResponse.CREATOR, done, CredentialProviders::entries);
  }

  /**
   * [request]'s begin request for [component]: the options it may answer, as the framework filters
   * them (none that needs a system provider, none whose allowed providers leave it out), each with
   * its index in the request as its id. Null when it may answer none.
   */
  static BeginGetCredentialRequest beginGetFor(
      Context app, GetCredentialRequest request, ComponentName component) {
    BeginGetCredentialRequest.Builder begin =
        new BeginGetCredentialRequest.Builder().setCallingAppInfo(callingAppInfo(app));
    List<CredentialOption> options = request.getCredentialOptions();
    boolean any = false;
    for (int i = 0; i < options.size(); i++) {
      CredentialOption option = options.get(i);
      if (!eligible(option, component)) continue;
      begin.addBeginGetCredentialOption(
          new BeginGetCredentialOption(
              Integer.toString(i), option.getType(), option.getCandidateQueryData()));
      any = true;
    }
    return any ? begin.build() : null;
  }

  /** Whether a third-party provider [component] may answer [option]. */
  static boolean eligible(CredentialOption option, ComponentName component) {
    if (option.isSystemProviderRequired()) return false;
    java.util.Set<ComponentName> allowed = option.getAllowedProviders();
    return allowed == null || allowed.isEmpty() || allowed.contains(component);
  }

  /** A provider's begin-get answer (or an unlock's) as entries: its credentials, then its unlocks. */
  static List<Entry> entries(ComponentName component, String label, BeginGetCredentialResponse response) {
    List<Entry> out = new ArrayList<>();
    for (CredentialEntry entry : response.getCredentialEntries()) {
      Texts texts = texts(entry.getSlice());
      out.add(
          new Entry(component, label, "credential", texts.title, texts.subtitle,
              entry.getType(), entry.getBeginGetCredentialOptionId(), texts.action));
    }
    for (Action action : response.getAuthenticationActions()) {
      Texts texts = texts(action.getSlice());
      out.add(
          new Entry(component, label, "unlock", texts.title, texts.subtitle, null, null,
              texts.action));
    }
    return out;
  }

  /**
   * Tells every enabled provider the app cleared its credential state ({@code
   * onClearCredentialState}), as the system does on {@code clearCredentialState}: a provider that
   * keeps a session for the app (a remembered account) forgets it. [done] runs on the main thread
   * once each answered, or after {@link #beginTimeoutMs}.
   */
  static void clear(Context app, android.credentials.ClearCredentialStateRequest request, Runnable done) {
    android.service.credentials.ClearCredentialStateRequest forProviders =
        new android.service.credentials.ClearCredentialStateRequest(
            callingAppInfo(app), request.getData());
    ask(app, ON_CLEAR, CLEAR_CALLBACK, component -> forProviders, null, entries -> done.run(),
        (component, label, response) -> Collections.emptyList());
  }

  /** The fill-in for a create entry's PendingIntent: the whole request. */
  static Intent createFillIn(Context app, CreateCredentialRequest request) {
    return new Intent()
        .putExtra(
            CredentialProviderService.EXTRA_CREATE_CREDENTIAL_REQUEST,
            new android.service.credentials.CreateCredentialRequest(
                callingAppInfo(app), request.getType(), request.getCredentialData()));
  }

  /** The fill-in for a credential entry's PendingIntent: the request, with the option it answers. */
  static Intent getFillIn(Context app, GetCredentialRequest request, String optionId) {
    List<CredentialOption> options = new ArrayList<>();
    List<CredentialOption> all = request.getCredentialOptions();
    try {
      options.add(all.get(Integer.parseInt(optionId)));
    } catch (RuntimeException e) {
      options.addAll(all);
    }
    return new Intent()
        .putExtra(
            CredentialProviderService.EXTRA_GET_CREDENTIAL_REQUEST,
            new android.service.credentials.GetCredentialRequest(callingAppInfo(app), options));
  }

  /** The fill-in for an unlock action: the begin request, so it can answer with entries. */
  static Intent unlockFillIn(Context app, GetCredentialRequest request, ComponentName provider) {
    return new Intent()
        .putExtra(
            CredentialProviderService.EXTRA_BEGIN_GET_CREDENTIAL_REQUEST,
            beginGetFor(app, request, provider));
  }

  /** A provider's begin answer, as entries. */
  private interface Reader<R> {
    List<Entry> read(ComponentName component, String label, R response);
  }

  /**
   * Binds each enabled provider as the system, sends it [request] with transaction [code], and
   * gathers what [reader] makes of the answers; [done] gets them all on the main thread, once every
   * provider answered or after {@link #beginTimeoutMs}.
   */
  private static <R extends Parcelable> void ask(
      Context app,
      int code,
      String callbackDescriptor,
      java.util.function.Function<ComponentName, Parcelable> requests,
      Parcelable.Creator<R> creator,
      Consumer<List<Entry>> done,
      Reader<R> reader) {
    List<ComponentName> providers = enabled(app);
    Handler main = new Handler(Looper.getMainLooper());
    if (providers.isEmpty()) {
      main.post(() -> done.accept(new ArrayList<>()));
      return;
    }
    List<Entry> gathered = Collections.synchronizedList(new ArrayList<>());
    AtomicInteger left = new AtomicInteger(providers.size());
    AtomicBoolean finished = new AtomicBoolean();
    Runnable finish =
        () -> {
          if (finished.compareAndSet(false, true)) {
            List<Entry> copy;
            synchronized (gathered) {
              copy = new ArrayList<>(gathered);
            }
            main.post(() -> done.accept(copy));
          }
        };
    // Each provider's release: on the timeout, any that has not answered is unbound too.
    List<Runnable> releases = Collections.synchronizedList(new ArrayList<>());
    main.postDelayed(
        () -> {
          List<Runnable> all;
          synchronized (releases) {
            all = new ArrayList<>(releases);
          }
          for (Runnable release : all) release.run();
          finish.run();
        },
        beginTimeoutMs);
    for (ComponentName component : providers) {
      String label = label(app, component);
      Parcelable request = requests.apply(component);
      AtomicBoolean answered = new AtomicBoolean();
      ServiceConnection[] holder = new ServiceConnection[1];
      Runnable oneDone =
          () -> {
            if (!answered.compareAndSet(false, true)) return;
            ServiceConnection connection = holder[0];
            if (connection != null) {
              main.post(
                  () -> {
                    try {
                      DeviceServices.unbind(connection);
                    } catch (RuntimeException e) {
                      // Already gone.
                    }
                  });
            }
            if (left.decrementAndGet() == 0) finish.run();
          };
      releases.add(oneDone);
      if (request == null) {
        // Nothing in the request this provider may answer: it is not asked.
        oneDone.run();
        continue;
      }
      Binder callback =
          new Binder() {
            @Override
            protected boolean onTransact(int which, Parcel data, Parcel reply, int flags)
                throws RemoteException {
              if (which == INTERFACE_TRANSACTION) {
                if (reply != null) reply.writeString(callbackDescriptor);
                return true;
              }
              data.enforceInterface(callbackDescriptor);
              if (which == ON_SUCCESS && creator == null) {
                oneDone.run();
              } else if (which == ON_SUCCESS) {
                R response = data.readInt() != 0 ? creator.createFromParcel(data) : null;
                if (response != null) {
                  try {
                    gathered.addAll(reader.read(component, label, response));
                  } catch (RuntimeException e) {
                    System.err.println("credentials: " + component.flattenToShortString()
                        + "'s answer could not be read: " + e);
                  }
                }
                oneDone.run();
              } else if (which == ON_FAILURE) {
                String type = data.readString();
                CharSequence message =
                    data.readInt() != 0 ? TextUtils.CHAR_SEQUENCE_CREATOR.createFromParcel(data) : null;
                System.err.println("credentials: " + component.flattenToShortString()
                    + " failed: " + type + " " + message);
                oneDone.run();
              }
              // onCancellable: nothing to cancel later.
              return true;
            }
          };
      ServiceConnection connection =
          new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
              Parcel data = Parcel.obtain();
              try {
                data.writeInterfaceToken(SERVICE_DESCRIPTOR);
                data.writeInt(1);
                request.writeToParcel(data, 0);
                data.writeStrongBinder(callback);
                service.transact(code, data, null, IBinder.FLAG_ONEWAY);
              } catch (RemoteException | RuntimeException e) {
                System.err.println("credentials: could not ask " + component.flattenToShortString()
                    + ": " + e);
                oneDone.run();
              } finally {
                data.recycle();
              }
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
              oneDone.run();
            }
          };
      holder[0] = connection;
      boolean bound;
      try {
        bound =
            DeviceServices.bindAsSystem(
                new Intent(SERVICE_INTERFACE).setComponent(component), connection, Runnable::run);
      } catch (RuntimeException e) {
        System.err.println("credentials: could not bind " + component.flattenToShortString() + ": " + e);
        bound = false;
      }
      if (!bound) {
        holder[0] = null;
        oneDone.run();
      }
    }
  }

  /** What an entry's slice shows, and the PendingIntent it carries. */
  private static final class Texts {
    String title;
    String subtitle;
    PendingIntent action;
  }

  /**
   * An entry's slice read as the system's sheets read it: its texts by hint (a user name or title
   * first, a display name or subtitle next) and its PendingIntent.
   */
  private static Texts texts(Slice slice) {
    Texts out = new Texts();
    if (slice == null) return out;
    List<String> rest = new ArrayList<>();
    for (SliceItem item : slice.getItems()) {
      String format = item.getFormat();
      if (SliceItem.FORMAT_ACTION.equals(format) && out.action == null) {
        out.action = item.getAction();
      } else if (SliceItem.FORMAT_TEXT.equals(format) && item.getText() != null) {
        String text = item.getText().toString();
        String hints = String.join(" ", item.getHints()).toUpperCase(Locale.ROOT);
        if (out.title == null && (hints.contains("USER_NAME") || hints.contains("TITLE")
            || hints.contains("ACCOUNT_NAME"))) {
          out.title = text;
        } else if (out.subtitle == null && (hints.contains("DISPLAY_NAME")
            || hints.contains("SUBTITLE"))) {
          out.subtitle = text;
        } else if (!hints.contains("TYPE_DISPLAY_NAME")) {
          rest.add(text);
        }
      }
    }
    if (out.title == null && !rest.isEmpty()) out.title = rest.remove(0);
    if (out.subtitle == null && !rest.isEmpty()) out.subtitle = rest.remove(0);
    return out;
  }

  /** A provider's PendingIntent started for a result, for the caller of [done]. */
  static void start(PendingIntent pending, Intent fillIn, java.util.function.BiConsumer<Integer, Intent> done) {
    Credentials.ProviderUi ui = Credentials.providerUi;
    if (ui == null || pending == null) {
      new Handler(Looper.getMainLooper()).post(() -> done.accept(android.app.Activity.RESULT_CANCELED, null));
      return;
    }
    ui.startForResult(pending, fillIn, done);
  }

  /** Reads a provider activity's result [data]'s extra [key] as [type]. */
  static <T> T extra(Intent data, String key, Class<T> type) {
    if (data == null) return null;
    Bundle extras = data.getExtras();
    if (extras == null) return null;
    extras.setClassLoader(CredentialProviders.class.getClassLoader());
    Object value = extras.get(key);
    return type.isInstance(value) ? type.cast(value) : null;
  }
}
