package ee.schimke.composeai.simulator;

import android.app.Activity;
import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Parcel;
import ee.schimke.composeai.chromium.Chromium;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowApplication;
import org.robolectric.shadows.ShadowPackageManager;

/**
 * {@code --browser device}: the device has a working default browser. {@code com.android.browser}
 * is no longer a package with no code: a link the app opens in it ({@code VIEW} of an {@code
 * http(s)} URL only the browser handles, a Custom Tab among them) starts {@link BrowserActivity}, a
 * screen of its own over the app's task, whose page a host Chromium renders ({@link Chromium},
 * {@link ChromiumTab}). A navigation of the page to an app's scheme comes back to the device as a
 * {@code VIEW} intent, as Chrome starts one ({@link ScriptBrowser#linkIntent}).
 *
 * <p>The browser also serves Custom Tabs' connection ({@code
 * android.support.customtabs.action.CustomTabsService}), so {@code CustomTabsClient.getPackageName}
 * and AppAuth's {@code BrowserSelector} find a Custom Tabs browser; the service answers {@code
 * warmup}, {@code newSession} and the rest with {@code false} or nothing, which callers take as a
 * browser that keeps no sessions.
 *
 * <p>Each {@code browser} event carries {@code mode: device}, the page's {@code tab} (its number,
 * from 1, as in host mode) and an {@code op}: {@code open} (the intent and its URL), {@code
 * navigate} (each page the main frame commits, with its title), {@code return} (a URL handed back
 * to the device, with what it started, and {@code ok}) and {@code closed}.
 */
final class DeviceBrowser {

  static final String DEVICE = "device";

  static final ComponentName ACTIVITY =
      new ComponentName(SystemApps.BROWSER, "com.android.browser.BrowserActivity");

  static final String ACTION_CUSTOM_TABS_CONNECTION =
      "android.support.customtabs.action.CustomTabsService";

  static final ComponentName CUSTOM_TABS_SERVICE =
      new ComponentName(SystemApps.BROWSER, "com.android.browser.CustomTabsConnectionService");

  /** The installed browser; null without {@code --browser device}. */
  static DeviceBrowser current;

  final Application app;
  final Protocol protocol;
  final Navigator navigator;
  final List<BrowserActivity> open = new ArrayList<>();

  /** The next page's {@code tab}: pages are numbered from 1, as {@code --browser host}'s tabs. */
  int nextTab = 1;

  private DeviceBrowser(Application app, Protocol protocol, Navigator navigator) {
    this.app = app;
    this.protocol = protocol;
    this.navigator = navigator;
    navigator.addSystemUi(this::handle);
  }

  static boolean enabled() {
    return DEVICE.equals(ScriptBrowser.mode());
  }

  /** Installs the device browser when {@code --browser device} asked for it; else null. */
  static DeviceBrowser installIfEnabled(Application app, Protocol protocol, Navigator navigator) {
    if (!enabled()) return null;
    registerPackage(app);
    current = new DeviceBrowser(app, protocol, navigator);
    return current;
  }

  /**
   * The browser activity handles every configuration change itself, as a browser's does (the page
   * reflows), and the package serves Custom Tabs' connection.
   */
  static void registerPackage(Application app) {
    ShadowPackageManager packages = Shadow.extract(app.getPackageManager());
    ActivityInfo activity = packages.addActivityIfNotPresent(ACTIVITY);
    activity.configChanges = ~0;
    activity.exported = true;
    packages.addOrUpdateActivity(activity);
    ServiceInfo service = packages.addServiceIfNotPresent(CUSTOM_TABS_SERVICE);
    service.exported = true;
    service.applicationInfo = activity.applicationInfo;
    packages.addOrUpdateService(service);
    packages.addIntentFilterForService(
        CUSTOM_TABS_SERVICE, new IntentFilter(ACTION_CUSTOM_TABS_CONNECTION));
    ShadowApplication shadow = Shadow.extract(app);
    Binder binder = new CustomTabsConnection();
    Intent byPackage = new Intent(ACTION_CUSTOM_TABS_CONNECTION).setPackage(SystemApps.BROWSER);
    Intent byComponent =
        new Intent(ACTION_CUSTOM_TABS_CONNECTION).setComponent(CUSTOM_TABS_SERVICE);
    for (Intent intent : new Intent[] {byPackage, byComponent}) {
      shadow.setComponentNameAndServiceForBindServiceForIntent(intent, CUSTOM_TABS_SERVICE, binder);
      Navigator.registerForeignBind(intent);
    }
  }

  /** Starts the browser's engine, or says why it cannot; {@link Chromium#shared} by default. */
  interface Engine {
    Chromium start() throws Exception;
  }

  /** The engine every browser shares; a test puts one that fails here. */
  static Engine engine = Chromium::shared;

  /** Why the browser has no engine, once it failed to start one; null while it has or may. */
  String unavailable;

  boolean handle(Intent intent, int requestCode, Activity requester) {
    if (!ScriptBrowser.isBrowserLink(app, intent)) return false;
    // No Chromium: the link is handed off, as without a browser, rather than a browser screen
    // that can show nothing.
    if (!engineReady()) return false;
    Intent shown = new Intent(intent).setComponent(ACTIVITY);
    navigator.startForeign(new BrowserActivity(), intent, shown, requester, requestCode);
    return true;
  }

  /**
   * Whether the engine runs, starting it on the first link (a second or two, once). When it cannot
   * start, a {@code browser} event ({@code op: error}) and a line on stderr say so once, and every
   * link after is a {@code handoff}.
   */
  private boolean engineReady() {
    if (unavailable != null) return false;
    try {
      engine.start();
      return true;
    } catch (Exception | LinkageError e) {
      unavailable = String.valueOf(e.getMessage());
      String notice =
          "the device's browser has no engine, so links are handed off: "
              + unavailable
              + ". Install Chromium or Chrome (on PATH), or set COMPOSE_PREVIEW_CHROMIUM to one;"
              + " --browser none hands links off without trying.";
      System.err.println("browser: " + notice);
      JSONObject body = new JSONObject();
      put(body, "error", notice);
      event("error", body);
      return false;
    }
  }

  /**
   * The intent [url] starts on the device, as a browser starts a link it does not load: null when
   * nothing on the device takes it.
   */
  Intent resolvable(String url) {
    Intent link;
    try {
      link = ScriptBrowser.linkIntent(url);
    } catch (IllegalArgumentException e) {
      return null;
    }
    List<ResolveInfo> found = app.getPackageManager().queryIntentActivities(link, 0);
    return found.isEmpty() ? null : link;
  }

  void event(String op, JSONObject body) {
    put(body, "mode", DEVICE);
    put(body, "op", op);
    protocol.event("browser", body);
  }

  /**
   * The {@code browser} command, in device mode: the open pages. With {@code start}, the engine
   * starts now rather than on the first link, so the reply's {@code available} says whether there
   * is one.
   */
  JSONObject command(JSONObject c) throws JSONException {
    if (c.optBoolean("start", false)) engineReady();
    if (c.has("url")) {
      // As a person opens a link from anywhere: the browser comes up with it.
      String url = c.getString("url");
      if (!BrowserUrls.opens(url)) throw new IllegalArgumentException("not an http(s) URL: " + url);
      if (!engineReady()) throw new IllegalStateException("no browser engine: " + unavailable);
      Intent view =
          new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))
              .addCategory(Intent.CATEGORY_BROWSABLE)
              .setComponent(ACTIVITY);
      Navigator.Entry entry = navigator.startForeign(new BrowserActivity(), view, view, null, -1);
      return ((BrowserActivity) entry.activity()).describe();
    }
    JSONArray tabs = new JSONArray();
    for (BrowserActivity page : open) tabs.put(page.describe());
    // `tabs` and `tab` (the page opened last), as in host mode; `pages` is the older name.
    JSONObject state = new JSONObject().put("mode", DEVICE).put("tabs", tabs).put("pages", tabs);
    if (!open.isEmpty()) state.put("tab", open.get(open.size() - 1).describe().opt("tab"));
    // Without an engine, links are handed off: the reply says why.
    if (unavailable != null) state.put("available", false).put("error", unavailable);
    else if (c.optBoolean("start", false)) state.put("available", true);
    return state;
  }

  static JSONObject put(JSONObject json, String key, Object value) {
    try {
      return json.put(key, value);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * {@code ICustomTabsService}, by its wire format: every call answered with no exception and a
   * zero — {@code false}, a null {@code Bundle}, {@code RESULT_SUCCESS} — since the browser warms
   * up nothing and keeps no sessions. Its descriptor and interface come from the app's own {@code
   * androidx.browser}, so the simulator needs none of its classes.
   */
  static final class CustomTabsConnection extends Binder {
    static final String DESCRIPTOR = "android.support.customtabs.ICustomTabsService";

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
        throws android.os.RemoteException {
      if (code == INTERFACE_TRANSACTION) {
        if (reply != null) reply.writeString(DESCRIPTOR);
        return true;
      }
      if (code < FIRST_CALL_TRANSACTION || code > LAST_CALL_TRANSACTION) {
        return super.onTransact(code, data, reply, flags);
      }
      if (reply != null) {
        reply.writeNoException();
        reply.writeInt(0);
      }
      return true;
    }
  }
}
