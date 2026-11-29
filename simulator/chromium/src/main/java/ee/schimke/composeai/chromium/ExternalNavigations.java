package ee.schimke.composeai.chromium;

import java.util.EnumSet;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Keeps a page's navigations to URLs that are not the web's ({@link WebSchemes}: {@code
 * myapp://cb?code=…}, {@code intent:}, {@code tel:}) away from Chromium, and reports each one to a
 * {@link Handler}, which starts it on the device.
 *
 * <p>Chromium must never follow one itself: a full Chromium hands it to its external-protocol
 * handler, which asks, in a dialog no one sees (headless, or a window an agent is not looking at),
 * whether to open an external application, and the tab takes no pointer input after. So:
 *
 * <ul>
 *   <li>a script run before each document's own ({@link #GUARD_SCRIPT}) cancels it in the
 *       Navigation API's {@code navigate} event and reports it ({@code Runtime.addBinding}): a
 *       link, {@code location.href}, a form;
 *   <li>a document's {@code 3xx} to one is failed at {@code Fetch.requestPaused} rather than
 *       followed;
 *   <li>{@code Page.frameRequestedNavigation} and a document's {@code Network.requestWillBeSent}
 *       catch what those miss (a navigation the Navigation API cannot cancel), and the page's
 *       loading is stopped.
 * </ul>
 *
 * Each navigation is reported once, however many of those see it; the same link followed again is
 * reported again. The handler runs on the connection's events thread ({@link Cdp}).
 */
public final class ExternalNavigations implements AutoCloseable {

  /** Hears each navigation to a URL the browser does not load. */
  public interface Handler {
    void external(String url);
  }

  /** The binding the page's guard reports an app's link through. */
  public static final String BINDING = "__simulatorExternalNavigation";

  /**
   * Runs in every document before its own scripts: a navigation to anything but the web's schemes
   * is cancelled through the Navigation API's {@code navigate} event and reported, as Chrome on a
   * phone turns it into an intent.
   */
  public static final String GUARD_SCRIPT =
      "(() => {\n"
          + "  if (!window.navigation) return;\n"
          + "  const report = globalThis."
          + BINDING
          + ";\n"
          + "  if (typeof report !== 'function') return;\n"
          + "  const web = /"
          + WebSchemes.protocolPattern().replace("/", "\\/")
          + "/;\n"
          + "  navigation.addEventListener('navigate', (e) => {\n"
          + "    let scheme;\n"
          + "    try { scheme = new URL(e.destination.url).protocol; } catch (x) { return; }\n"
          + "    if (web.test(scheme)) return;\n"
          + "    if (!e.cancelable) return;\n"
          + "    e.preventDefault();\n"
          + "    report(e.destination.url);\n"
          + "  });\n"
          + "})();";

  /** Where a report came from: one navigation may be seen by several. */
  private enum Source {
    GUARD,
    FETCH,
    REQUESTED,
    REQUEST
  }

  private final Cdp cdp;
  private final String session;
  private final Handler handler;
  private final Cdp.Listener listener = this::event;

  /** Guards the de-duplication below; never held across a call or the handler. */
  private final Object lock = new Object();

  private String lastUrl;
  private final Set<Source> lastSources = EnumSet.noneOf(Source.class);

  private ExternalNavigations(Cdp cdp, String session, Handler handler) {
    this.cdp = cdp;
    this.session = session;
    this.handler = handler;
  }

  /**
   * Guards [session]'s page, before its next document: enables {@code Page}, {@code Network},
   * {@code Runtime} and {@code Fetch} (documents' responses) on it, and listens. A target waiting
   * for its debugger (a popup, auto-attached) is guarded from its first navigation if this runs
   * before {@code Runtime.runIfWaitingForDebugger}. It waits for answers, so not on the
   * connection's events thread ({@link Cdp}).
   */
  public static ExternalNavigations install(Cdp cdp, String session, Handler handler) {
    ExternalNavigations guard = new ExternalNavigations(cdp, session, handler);
    cdp.listen(session, guard.listener);
    try {
      cdp.call(session, "Page.enable", null);
      cdp.call(session, "Network.enable", null);
      cdp.call(session, "Runtime.enable", null);
      cdp.call(session, "Runtime.addBinding", json("name", BINDING));
      cdp.call(session, "Page.addScriptToEvaluateOnNewDocument", json("source", GUARD_SCRIPT));
      JSONObject documents =
          json("urlPattern", "*", "resourceType", "Document", "requestStage", "Response");
      cdp.call(session, "Fetch.enable", json("patterns", new JSONArray().put(documents)));
    } catch (RuntimeException e) {
      guard.close();
      throw e;
    }
    return guard;
  }

  /** Stops listening; the page keeps its guard script until it closes. */
  @Override
  public void close() {
    cdp.unlisten(session, listener);
  }

  private void event(String method, JSONObject params) {
    switch (method) {
      case "Runtime.bindingCalled":
        if (BINDING.equals(params.optString("name"))) {
          report(params.optString("payload"), Source.GUARD);
        }
        break;
      case "Fetch.requestPaused":
        paused(params);
        break;
      case "Page.frameRequestedNavigation":
        // Any frame's: an iframe's link to an app opens the app as the top page's would.
        report(params.optString("url"), Source.REQUESTED);
        break;
      case "Network.requestWillBeSent":
        {
          JSONObject request = params.optJSONObject("request");
          boolean document =
              "Document".equals(params.optString("type")) || params.has("redirectResponse");
          if (request == null || !document) break;
          String url = request.optString("url") + request.optString("urlFragment", "");
          if (WebSchemes.isWeb(url)) {
            // A document the browser loads: a new navigation, whatever its redirects reach.
            newNavigation();
          } else {
            report(url, Source.REQUEST);
          }
          break;
        }
      case "Page.frameNavigated":
        newNavigation();
        break;
      default:
        break;
    }
  }

  /**
   * A document's response, paused: a redirect to an app's scheme is failed rather than followed,
   * and reported; anything else goes on as it was.
   */
  private void paused(JSONObject params) {
    String requestId = params.optString("requestId");
    String location = redirectLocation(params);
    if (location != null && !WebSchemes.isWeb(location)) {
      cdp.send(
          session, "Fetch.failRequest", json("requestId", requestId, "errorReason", "Aborted"));
      report(location, Source.FETCH);
    } else {
      cdp.send(session, "Fetch.continueRequest", json("requestId", requestId));
    }
  }

  /** A paused {@code 3xx} response's {@code Location}, or null. */
  static String redirectLocation(JSONObject params) {
    int status = params.optInt("responseStatusCode", 0);
    if (status < 300 || status >= 400) return null;
    JSONArray headers = params.optJSONArray("responseHeaders");
    for (int i = 0; headers != null && i < headers.length(); i++) {
      JSONObject header = headers.optJSONObject(i);
      if (header != null && "location".equalsIgnoreCase(header.optString("name"))) {
        return header.optString("value");
      }
    }
    return null;
  }

  /**
   * A web document started loading or committed: what is reported next is another navigation's,
   * even to the URL reported last (a link to {@code myapp://cb}, then a server's redirect there).
   */
  private void newNavigation() {
    synchronized (lock) {
      lastUrl = null;
      lastSources.clear();
    }
  }

  private void report(String url, Source source) {
    if (url == null || url.isEmpty() || WebSchemes.isWeb(url)) return;
    synchronized (lock) {
      // One navigation, seen again by another of the sources: not a second. A source seeing the
      // same URL again is the page navigating to it again, and a web document in between
      // (newNavigation) starts another navigation.
      if (url.equals(lastUrl) && !lastSources.contains(source)) {
        lastSources.add(source);
        return;
      }
      lastUrl = url;
      lastSources.clear();
      lastSources.add(source);
    }
    if (source == Source.REQUESTED || source == Source.REQUEST) {
      // The guard did not stop it: Chromium is following it. Stop the page's loading before its
      // external-protocol handler asks.
      cdp.send(session, "Page.stopLoading", null);
    }
    handler.external(url);
  }

  /** A JSON object of [keysAndValues], alternately a key and its value. */
  public static JSONObject json(Object... keysAndValues) {
    JSONObject object = new JSONObject();
    for (int i = 0; i + 1 < keysAndValues.length; i += 2) {
      try {
        object.put((String) keysAndValues[i], keysAndValues[i + 1]);
      } catch (JSONException e) {
        throw new IllegalArgumentException(e);
      }
    }
    return object;
  }
}
