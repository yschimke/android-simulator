package ee.schimke.composeai.simulator;

import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * {@code --browser script}: the device's browser is a script. A link the app opens in the browser
 * ({@code VIEW} of an {@code http(s)} URL that only the browser handles, a Custom Tab among them)
 * is not handed off and forgotten, as {@link Handoffs} does without the option: it stays open, as a
 * browser would, reported as a {@code browser} event ({@code op: open}, {@code waiting: true}), until
 * the {@code browser} command answers it.
 *
 * <p>The answer is the page's outcome, not the page: {@code url} is where the browser went last,
 * started as the browser starts a link it does not handle itself ({@code VIEW}, category {@code
 * BROWSABLE}, a new task), so an OAuth redirect to the app's own scheme ({@code
 * rcha://auth-callback?code=…}) reaches the activity whose intent filter takes it, as it does on a
 * device. An {@code intent:} URL is parsed as Chrome parses one. {@code cancel} closes the browser
 * with nothing handed back, as the person backing out of it does.
 *
 * <p>While a page is open the browser covers the app: its top activity is paused and stopped, and
 * comes back when the page is cancelled, or under the activity a returned URL starts. Either way
 * the browser is gone after: a caller that started it for a result gets {@code RESULT_CANCELED},
 * which is what a browser returns.
 */
final class ScriptBrowser {

  /** The system property {@code --browser} sets; this class takes {@value #SCRIPT}. */
  static final String PROPERTY = "composeai.simulator.browser";

  static final String SCRIPT = "script";

  /**
   * {@code --browser host}: the CLI's host browser shows the page. The page is held and covers the
   * app here as in script mode; it is reported as a {@code handoff} with its {@code page} id, which
   * the CLI opens, and which the CLI answers with this command when the tab hands back or closes.
   */
  static final String HOST = "host";

  /** Custom Tabs' session extra: a {@code CustomTabsIntent} carries it, with or without a session. */
  static final String EXTRA_CUSTOM_TABS_SESSION = "android.support.customtabs.extra.SESSION";

  private static final class Request {
    final int id;
    final Intent intent;
    final int requestCode;
    final Activity requester;

    Request(int id, Intent intent, int requestCode, Activity requester) {
      this.id = id;
      this.intent = intent;
      this.requestCode = requestCode;
      this.requester = requester;
    }
  }

  private final Application app;
  private final Protocol protocol;
  private final Navigator navigator;
  /** {@link #SCRIPT} or {@link #HOST}. */
  private final String mode;
  /** Resumes an activity the browser uncovers, as the screen and keyguard allow. */
  private final java.util.function.Consumer<Navigator.Entry> uncover;
  private final List<Request> pending = new ArrayList<>();
  /**
   * The app's activity the browser covered (stopped) when its first page opened, or null when none
   * was resumed. It stays covered while any page is open.
   */
  private Navigator.Entry covered;
  private int nextId = 1;

  private ScriptBrowser(
      Application app,
      Protocol protocol,
      Navigator navigator,
      String mode,
      java.util.function.Consumer<Navigator.Entry> uncover) {
    this.mode = mode;
    this.app = app;
    this.protocol = protocol;
    this.navigator = navigator;
    this.uncover = uncover;
    navigator.addSystemUi(this::handle);
  }

  /** The browser mode {@code --browser} chose, or null for the default (a {@code handoff}). */
  static String mode() {
    String mode = System.getProperty(PROPERTY);
    // `none`, as the CLI's `--browser none`: no browser, a link is handed off.
    return mode == null || mode.isEmpty() || mode.equals("none") ? null : mode;
  }

  /** Installs the script browser when {@code --browser script} asked for it; else null. */
  static ScriptBrowser installIfEnabled(
      Application app,
      Protocol protocol,
      Navigator navigator,
      java.util.function.Consumer<Navigator.Entry> uncover) {
    String mode = mode();
    return SCRIPT.equals(mode) || HOST.equals(mode)
        ? new ScriptBrowser(app, protocol, navigator, mode, uncover)
        : null;
  }

  private boolean handle(Intent intent, int requestCode, Activity requester) {
    if (!isBrowserLink(app, intent)) return false;
    Request request = new Request(nextId++, intent, requestCode, requester);
    pending.add(request);
    // The browser is on screen now: the app's activity under it is paused and stopped, as a
    // Custom Tab or the browser's task covers it. AppAuth relies on that: the onResume after it
    // is how its AuthorizationManagementActivity learns the browser closed.
    if (pending.size() == 1) covered = navigator.coveredByAnotherApp();
    if (HOST.equals(mode)) {
      // For the CLI's host browser to open: a handoff, as without --browser, naming the page.
      protocol.event(
          "handoff",
          new Protocol.Json()
              .put("action", request.intent.getAction())
              .put("handler", SystemApps.BROWSER)
              .put("intent", Intents.toJson(request.intent))
              .put("page", request.id)
              .object());
    } else {
      event(put(put(describe(request), "op", "open"), "waiting", true));
    }
    return true;
  }

  /** Whether [intent] opens an http(s) page in the device's browser, not in one of the app's. */
  static boolean isBrowserLink(Application app, Intent intent) {
    if (!Intent.ACTION_VIEW.equals(intent.getAction())) return false;
    Uri data = intent.getData();
    String scheme = data == null ? null : data.getScheme();
    if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return false;
    if (intent.getComponent() != null) {
      return SystemApps.BROWSER.equals(intent.getComponent().getPackageName());
    }
    if (intent.getPackage() != null) return SystemApps.BROWSER.equals(intent.getPackage());
    boolean browser = false;
    for (ResolveInfo info : app.getPackageManager().queryIntentActivities(intent, 0)) {
      if (info.activityInfo == null) continue;
      // An App Link of the app's own: the app's to open, as on a device.
      if (info.activityInfo.packageName.equals(app.getPackageName())) return false;
      if (SystemApps.BROWSER.equals(info.activityInfo.packageName)) browser = true;
    }
    return browser;
  }

  /** The {@code browser} command, in script mode. */
  JSONObject command(JSONObject c) throws JSONException {
    if (c.has("url") || c.optBoolean("cancel", false)) return answer(c);
    JSONArray open = new JSONArray();
    for (Request request : pending) open.put(describe(request));
    return new JSONObject().put("mode", mode).put("pending", open);
  }

  private JSONObject answer(JSONObject c) throws JSONException {
    Object which = c.opt("answer");
    Request request = find(which instanceof Number ? ((Number) which).intValue() : -1);
    JSONObject reply = describe(request);
    if (c.optBoolean("cancel", false)) {
      close(request);
      // Backing out of the browser's last page: the app's activity it covered comes back.
      if (pending.isEmpty()) uncover();
      event(put(describe(request), "op", "closed"));
      return reply.put("answer", "closed");
    }
    String url = c.getString("url");
    Intent link = linkIntent(url);
    // Checked before the page closes, so an answer that cannot launch leaves it open to answer
    // again: a link only the browser takes stays in the browser, and nothing here starts another
    // app's activity.
    if (!appHandles(link)) {
      throw new IllegalArgumentException(
          "no activity of " + app.getPackageName() + " handles " + url + "; the page stays open");
    }
    // Closed first: the app's activity the link starts comes up over the app, not over a browser.
    close(request);
    // The link's activity goes on top; the covered one stays under it, as it is on a device.
    if (pending.isEmpty()) covered = null;
    event(put(describe(request), "op", "return").put("to", url));
    JSONObject started = navigator.startActivity(link, -1);
    return reply.put("answer", "return").put("to", url).put("started", started);
  }

  /** Whether one of the app's own activities takes [link], as a browser's start would find it. */
  private boolean appHandles(Intent link) {
    if (link.getPackage() != null && !link.getPackage().equals(app.getPackageName())) return false;
    for (ResolveInfo info : app.getPackageManager().queryIntentActivities(link, 0)) {
      if (info.activityInfo != null && info.activityInfo.packageName.equals(app.getPackageName())) {
        return true;
      }
    }
    return false;
  }

  /** The app's activity the browser covered comes back, once the screen and keyguard let it. */
  private void uncover() {
    Navigator.Entry entry = covered;
    covered = null;
    uncover.accept(entry);
  }

  /** The intent a browser starts for a link it does not open itself. */
  static Intent linkIntent(String url) {
    Intent link;
    if (url.startsWith("intent:") || url.startsWith("intent://")) {
      try {
        link = Intent.parseUri(url, Intent.URI_INTENT_SCHEME);
      } catch (URISyntaxException e) {
        throw new IllegalArgumentException("not an intent: URL: " + url, e);
      }
      // As Chrome does: an intent: URL may not name a component or reach a non-exported one.
      link.setComponent(null);
      link.setSelector(null);
    } else {
      link = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
    }
    link.addCategory(Intent.CATEGORY_BROWSABLE);
    link.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    return link;
  }

  private void close(Request request) {
    pending.remove(request);
    if (request.requester != null
        && request.requestCode >= 0
        && navigator.isRunning(request.requester)) {
      navigator.deliverResult(request.requester, request.requestCode, Activity.RESULT_CANCELED, null);
    }
  }

  /** The open request [id], or the oldest when [id] is -1. */
  private Request find(int id) {
    for (Request request : pending) {
      if (id < 0 || request.id == id) return request;
    }
    throw new IllegalArgumentException(
        id < 0 ? "no browser page is open" : "no browser page " + id + " is open");
  }

  private JSONObject describe(Request request) {
    Protocol.Json json =
        new Protocol.Json()
            .put("id", request.id)
            // The name the device and host modes give a page; `id` is what `answer` names.
            .put("tab", request.id)
            .put("mode", mode)
            .put("url", String.valueOf(request.intent.getData()))
            .put("customTab", request.intent.hasExtra(EXTRA_CUSTOM_TABS_SESSION))
            .put("intent", Intents.toJson(request.intent));
    return json.object();
  }

  /** A {@code browser} event; in host mode the CLI reports the browser, so none goes out here. */
  private void event(JSONObject body) {
    if (SCRIPT.equals(mode)) protocol.event("browser", body);
  }

  private static JSONObject put(JSONObject json, String key, Object value) {
    try {
      return json.put(key, value);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }
}
