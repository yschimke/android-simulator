package ee.schimke.composeai.simulator;

import ee.schimke.composeai.chromium.Cdp;
import ee.schimke.composeai.chromium.Chromium;
import ee.schimke.composeai.chromium.ExternalNavigations;
import java.util.Base64;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * One page of {@link Chromium}: a target the device's browser shows, sized and scaled as the
 * device's screen ({@code Emulation.setDeviceMetricsOverride}, mobile, touch), painted through
 * {@code Page.startScreencast}, driven by the device's touches and keys ({@code Input.*}).
 *
 * <p>A navigation to a URL that is not the web's ({@code myapp://callback}, {@code intent:}) is the
 * device's to start: {@link Listener#external} hears it, and the page stays where it was. {@link
 * ExternalNavigations} keeps it from Chromium, whether the page asked for it ({@code
 * location.href}, a link, a form) or a server redirected to it (an OAuth server's {@code 302} to
 * {@code myapp://callback}).
 *
 * <p>Coordinates are CSS pixels of the page's viewport. Android-free, so it runs in plain tests.
 */
final class ChromiumTab implements AutoCloseable {

  /** What the page does that its screen shows or the device acts on. Called off the main thread. */
  interface Listener {
    /** A new picture of the viewport: a JPEG, of the viewport at the device's scale. */
    void frame(byte[] jpeg);

    /** The main frame committed [url]; [title] may follow later with the same url. */
    void navigated(String url, String title);

    /** The page navigated to [url], which no web page serves: an app's link. */
    void external(String url);

    /** The page closed itself ({@code window.close()}) or the browser went away. */
    void closed();
  }

  static final int JPEG_QUALITY = 85;

  /** {@code -Dcomposeai.simulator.browser.trace=true}: every page event but frames on stderr. */
  static volatile boolean trace = Boolean.getBoolean("composeai.simulator.browser.trace");

  private final Chromium browser;
  private final Cdp cdp;
  private final String targetId;
  private final String session;
  private final Listener listener;
  private volatile String url = "about:blank";
  private volatile String title = "";
  private volatile String mainFrame;
  private volatile boolean closed;
  private final Cdp.Listener sessionListener = this::event;
  private final Cdp.Listener browserListener = this::browserEvent;
  private volatile ExternalNavigations guard;
  private int width;
  private int height;
  private double scale;

  private ChromiumTab(Chromium browser, String targetId, String session, Listener listener) {
    this.browser = browser;
    this.cdp = browser.cdp;
    this.targetId = targetId;
    this.session = session;
    this.listener = listener;
  }

  /** A new page, [width]×[height] CSS pixels at [scale] device pixels each, showing nothing yet. */
  static ChromiumTab open(
      Chromium browser, Listener listener, int width, int height, double scale) {
    Cdp cdp = browser.cdp;
    String targetId =
        cdp.call("", "Target.createTarget", json("url", "about:blank")).optString("targetId");
    String session =
        cdp.call("", "Target.attachToTarget", json("targetId", targetId, "flatten", Boolean.TRUE))
            .optString("sessionId");
    ChromiumTab tab = new ChromiumTab(browser, targetId, session, listener);
    cdp.listen(session, tab.sessionListener);
    cdp.listen("", tab.browserListener);
    // An app's link must never reach Chromium's own handling of an unknown scheme: a full
    // Chromium asks, in a dialog no one sees, whether to open it, and the tab takes no pointer
    // input after.
    tab.guard = ExternalNavigations.install(cdp, session, listener::external);
    cdp.call("", "Target.setDiscoverTargets", json("discover", Boolean.TRUE));
    cdp.call(
        session,
        "Emulation.setUserAgentOverride",
        json("userAgent", browser.mobileUserAgent(), "platform", "Android"));
    cdp.call(
        session,
        "Emulation.setTouchEmulationEnabled",
        json("enabled", Boolean.TRUE, "maxTouchPoints", 5));
    JSONObject tree = cdp.call(session, "Page.getFrameTree", null);
    tab.mainFrame = tree.optJSONObject("frameTree").optJSONObject("frame").optString("id");
    tab.resize(width, height, scale);
    return tab;
  }

  String url() {
    return url;
  }

  String title() {
    return title;
  }

  /** Loads [url] in the page. */
  void navigate(String url) {
    this.url = url;
    cdp.call(session, "Page.navigate", json("url", url));
  }

  /** The viewport is now [width]×[height] CSS pixels at [scale]; the screencast follows it. */
  synchronized void resize(int width, int height, double scale) {
    if (width <= 0 || height <= 0) return;
    if (width == this.width && height == this.height && scale == this.scale) return;
    this.width = width;
    this.height = height;
    this.scale = scale;
    cdp.call(
        session,
        "Emulation.setDeviceMetricsOverride",
        json(
            "width",
            width,
            "height",
            height,
            "deviceScaleFactor",
            scale,
            "mobile",
            Boolean.TRUE,
            "screenWidth",
            width,
            "screenHeight",
            height));
    cdp.call(session, "Page.stopScreencast", null);
    cdp.call(
        session,
        "Page.startScreencast",
        json(
            "format",
            "jpeg",
            "quality",
            JPEG_QUALITY,
            "maxWidth",
            (int) Math.round(width * scale),
            "maxHeight",
            (int) Math.round(height * scale),
            "everyNthFrame",
            1));
  }

  /** A tap at ([x], [y]): the mouse presses and releases there, as a touch's click does. */
  void tap(double x, double y) {
    mouse("mouseMoved", x, y, 0);
    mouse("mousePressed", x, y, 1);
    mouse("mouseReleased", x, y, 1);
  }

  /** A finger dragged by ([dx], [dy]) at ([x], [y]): the page scrolls the other way. */
  void scroll(double x, double y, double dx, double dy) {
    cdp.call(
        session,
        "Input.dispatchMouseEvent",
        json("type", "mouseWheel", "x", x, "y", y, "deltaX", -dx, "deltaY", -dy));
  }

  private void mouse(String type, double x, double y, int clicks) {
    JSONObject params = json("type", type, "x", x, "y", y);
    if (clicks > 0) {
      put(params, "button", "left");
      put(params, "buttons", 1);
      put(params, "clickCount", clicks);
    }
    cdp.call(session, "Input.dispatchMouseEvent", params);
  }

  /** [text] typed into the focused field. */
  void insertText(String text) {
    cdp.call(session, "Input.insertText", json("text", text));
  }

  /**
   * An editing shortcut ({@code selectAll}, {@code copy}, {@code paste}, {@code cut}, {@code undo})
   * as its key would run it: Chromium runs a key's editing command only when told which.
   */
  void command(String command, String key, int keyCode, int modifiers) {
    JSONArray commands = new JSONArray().put(command);
    String code = "Key" + key.toUpperCase(Locale.ROOT);
    cdp.call(
        session,
        "Input.dispatchKeyEvent",
        json(
            "type", "rawKeyDown",
            "key", key,
            "code", code,
            "windowsVirtualKeyCode", keyCode,
            "modifiers", modifiers,
            "commands", commands));
    cdp.call(
        session,
        "Input.dispatchKeyEvent",
        json(
            "type", "keyUp",
            "key", key,
            "code", code,
            "windowsVirtualKeyCode", keyCode,
            "modifiers", modifiers));
  }

  /**
   * A key that is not text — {@code Enter}, {@code Backspace}, {@code Tab}, an arrow — pressed and
   * released; [code] is its DOM {@code code}, [keyCode] its Windows virtual key code.
   */
  void key(String key, String code, int keyCode, int modifiers) {
    JSONObject down =
        json(
            "type",
            "rawKeyDown",
            "key",
            key,
            "code",
            code,
            "windowsVirtualKeyCode",
            keyCode,
            "nativeVirtualKeyCode",
            keyCode,
            "modifiers",
            modifiers);
    // Enter's keypress is what submits a form.
    if ("Enter".equals(key)) {
      put(down, "type", "keyDown");
      put(down, "text", "\r");
    }
    cdp.call(session, "Input.dispatchKeyEvent", down);
    cdp.call(
        session,
        "Input.dispatchKeyEvent",
        json(
            "type",
            "keyUp",
            "key",
            key,
            "code",
            code,
            "windowsVirtualKeyCode",
            keyCode,
            "nativeVirtualKeyCode",
            keyCode,
            "modifiers",
            modifiers));
  }

  /** Back in the page's history; false when it is at its first entry. */
  boolean back() {
    JSONObject history = cdp.call(session, "Page.getNavigationHistory", null);
    int current = history.optInt("currentIndex");
    JSONArray entries = history.optJSONArray("entries");
    if (current <= 0 || entries == null) return false;
    // about:blank, where every tab starts, is not a page to go back to.
    JSONObject previous = entries.optJSONObject(current - 1);
    if (previous != null && "about:blank".equals(previous.optString("url"))) return false;
    cdp.call(
        session,
        "Page.navigateToHistoryEntry",
        json("entryId", previous == null ? 0 : previous.optInt("id")));
    return true;
  }

  /** The viewport now, as a [format] ({@code png}, {@code jpeg}) image at the device's scale. */
  byte[] capture(String format, long timeoutMs) {
    String data =
        cdp.call(session, "Page.captureScreenshot", json("format", format), timeoutMs)
            .optString("data");
    return Base64.getDecoder().decode(data);
  }

  /** A JavaScript expression's value, by value ({@code Runtime.evaluate}). */
  Object evaluate(String expression) {
    JSONObject result =
        cdp.call(
            session,
            "Runtime.evaluate",
            json("expression", expression, "returnByValue", Boolean.TRUE));
    JSONObject exception = result.optJSONObject("exceptionDetails");
    if (exception != null) throw new IllegalStateException("page script failed: " + exception);
    JSONObject value = result.optJSONObject("result");
    return value == null ? null : value.opt("value");
  }

  /**
   * What the page shows that a person reads or touches, in the viewport, shadow roots included:
   * links, buttons, fields, headings and text, each {@code {tag, role, text, hint, x, y, w, h,
   * clickable, editable, focused, checked, password, id}} in CSS pixels.
   */
  JSONArray elements() {
    Object value = evaluate(ELEMENTS_SCRIPT);
    if (value instanceof JSONArray array) return array;
    if (value instanceof String text) {
      try {
        return new JSONArray(text);
      } catch (JSONException e) {
        return new JSONArray();
      }
    }
    return new JSONArray();
  }

  @Override
  public void close() {
    if (closed) return;
    closed = true;
    cdp.unlisten(session, sessionListener);
    cdp.unlisten("", browserListener);
    ExternalNavigations now = guard;
    if (now != null) now.close();
    try {
      cdp.send("", "Target.closeTarget", json("targetId", targetId));
    } catch (RuntimeException e) {
      // The browser has gone already.
    }
  }

  boolean isClosed() {
    return closed;
  }

  private void browserEvent(String method, JSONObject params) {
    if ("Target.targetInfoChanged".equals(method)) {
      // The title as the tab strip shows it, whichever way the page got it (a load, a script,
      // the back-forward cache).
      JSONObject info = params.optJSONObject("targetInfo");
      if (info != null && targetId.equals(info.optString("targetId"))) {
        String committed = info.optString("url", "");
        String now = info.optString("title", "");
        // A page without a title of its own is named by its URL, without the scheme.
        if (now.equals(committed) || committed.endsWith("://" + now)) now = "";
        boolean moved = !committed.isEmpty() && !committed.equals(url);
        if (moved) url = committed;
        if (moved || !now.equals(title)) {
          title = now;
          listener.navigated(url, title);
        }
      }
      return;
    }
    if ("Target.targetDestroyed".equals(method)
        && targetId.equals(params.optString("targetId"))
        && !closed) {
      closed = true;
      listener.closed();
    }
  }

  private void event(String method, JSONObject params) {
    if (trace && !method.equals("Page.screencastFrame")) {
      System.err.println("browser: cdp " + method + " " + abbreviate(params.toString()));
    }
    switch (method) {
      case "Page.screencastFrame":
        cdp.send(session, "Page.screencastFrameAck", json("sessionId", params.optInt("sessionId")));
        listener.frame(Base64.getDecoder().decode(params.optString("data")));
        break;
      case "Page.frameNavigated":
        {
          JSONObject frame = params.optJSONObject("frame");
          if (frame != null && frame.optString("parentId", "").isEmpty()) {
            mainFrame = frame.optString("id");
            String committed = frame.optString("url") + frame.optString("urlFragment", "");
            // A new document: the last one's title is not its own.
            if (!committed.equals(url)) title = "";
            url = committed;
            listener.navigated(url, title);
          }
          break;
        }
      case "Page.navigatedWithinDocument":
        if (isMainFrame(params.optString("frameId"))) {
          url = params.optString("url");
          listener.navigated(url, title);
        }
        break;
      case "Page.loadEventFired":
      case "Page.domContentEventFired":
        refreshTitle();
        break;
      case "Inspector.detached":
      case "Inspector.targetCrashed":
        if (!closed) {
          closed = true;
          listener.closed();
        }
        break;
      default:
        break;
    }
  }

  private boolean isMainFrame(String frameId) {
    return mainFrame == null || mainFrame.equals(frameId);
  }

  private void refreshTitle() {
    cdp.send(session, "Runtime.evaluate", json("expression", "document.title"))
        .thenAccept(
            result -> {
              JSONObject value = result.optJSONObject("result");
              String now = value == null ? "" : value.optString("value", "");
              if (!now.equals(title)) {
                title = now;
                listener.navigated(url, title);
              }
            });
  }

  private static String abbreviate(String text) {
    return text.length() > 300 ? text.substring(0, 300) + "…" : text;
  }

  /** A JSON object of [keysAndValues], alternately a key and its value. */
  static JSONObject json(Object... keysAndValues) {
    JSONObject object = new JSONObject();
    for (int i = 0; i + 1 < keysAndValues.length; i += 2)
      put(object, (String) keysAndValues[i], keysAndValues[i + 1]);
    return object;
  }

  private static void put(JSONObject object, String key, Object value) {
    try {
      object.put(key, value);
    } catch (JSONException e) {
      throw new IllegalArgumentException(e);
    }
  }

  /** Modifier bits of {@code Input.dispatchKeyEvent}. */
  static int modifiers(boolean alt, boolean ctrl, boolean meta, boolean shift) {
    return (alt ? 1 : 0) | (ctrl ? 2 : 0) | (meta ? 4 : 0) | (shift ? 8 : 0);
  }

  @Override
  public String toString() {
    return String.format(Locale.ROOT, "ChromiumTab(%s, %dx%d@%.2f)", url, width, height, scale);
  }

  /** Walks the DOM and every open shadow root; returns the elements as a JSON string. */
  static final String ELEMENTS_SCRIPT =
      "(() => {\n"
          + "  const out = [];\n"
          + "  const vw = innerWidth, vh = innerHeight;\n"
          + "  const interactive ="
          + " 'a[href],button,input,textarea,select,summary,[role=button],[role=link],[role=checkbox],[role=radio],[role=switch],[role=tab],[role=menuitem],[role=option],[role=textbox],[contenteditable=true],[onclick],[tabindex]';\n"
          + "  const textOf = (el) => {\n"
          + "    let t = '';\n"
          + "    for (const n of el.childNodes) if (n.nodeType === 3) t += n.textContent;\n"
          + "    return t.replace(/\\s+/g, ' ').trim();\n"
          + "  };\n"
          + "  const deepActive = () => {\n"
          + "    let a = document.activeElement;\n"
          + "    while (a && a.shadowRoot && a.shadowRoot.activeElement) a ="
          + " a.shadowRoot.activeElement;\n"
          + "    return a;\n"
          + "  };\n"
          + "  const focused = deepActive();\n"
          // A field's label, else its placeholder or name; [named] (a button, check box or the
          // like) only what names it to a screen reader: its labels or aria-label.
          + "  const labelOf = (el, named) => {\n"
          + "    const by = el.getAttribute('aria-labelledby');\n"
          + "    if (by) {\n"
          + "      const root = el.getRootNode();\n"
          + "      const t = by.split(/\\s+/).map(id => root.getElementById ?"
          + " root.getElementById(id) : null).filter(Boolean).map(e => e.textContent).join('"
          + " ').replace(/\\s+/g, ' ').trim();\n"
          + "      if (t) return t;\n"
          + "    }\n"
          + "    if (el.labels && el.labels.length) return"
          + " el.labels[0].textContent.replace(/\\s+/g, ' ').trim();\n"
          + "    if (named) return el.getAttribute('aria-label') || '';\n"
          + "    return el.getAttribute('aria-label') || el.getAttribute('placeholder') ||"
          + " el.getAttribute('name') || '';\n"
          + "  };\n"
          + "  const visible = (r, el) => r.width > 0 && r.height > 0 && r.bottom > 0 && r.right >"
          + " 0 && r.top < vh && r.left < vw && getComputedStyle(el).visibility !== 'hidden';\n"
          + "  const visit = (el, inClickable) => {\n"
          + "    if (out.length >= 300) return;\n"
          + "    const tag = el.tagName.toLowerCase();\n"
          + "    if (tag === 'script' || tag === 'style' || tag === 'template') return;\n"
          + "    const r = el.getBoundingClientRect();\n"
          + "    const inputType = tag === 'input' ? (el.getAttribute('type') ||"
          + " 'text').toLowerCase() : '';\n"
          // A button, check box or the like is pressed, not typed in: an <input type=submit> is
          // a Button node, as a device's WebView reports it, not an EditText named by its `name`.
          + "    const pressed = ['submit', 'button', 'reset', 'image', 'checkbox', 'radio',"
          + " 'range', 'color', 'file'].includes(inputType);\n"
          + "    if (inputType === 'hidden') return;\n"
          + "    const isField = (tag === 'input' && !pressed) || tag === 'textarea' || tag ==="
          + " 'select' || el.isContentEditable || el.getAttribute('role') === 'textbox';\n"
          // A pressed input is clickable whatever its tab order: tabindex=-1 only keeps the
          // keyboard from tabbing to it, and it has no text of its own to be added for.
          + "    const clickable = !isField && (pressed || (el.matches(interactive) &&"
          + " el.getAttribute('tabindex') !== '-1'));\n"
          + "    const own = textOf(el);\n"
          + "    let added = false;\n"
          + "    if (visible(r, el) && (isField || (clickable && !inClickable) || own)) {\n"
          + "      const type = (el.getAttribute('type') || '').toLowerCase();\n"
          + "      let text = own;\n"
          + "      if (clickable && !own) text = (el.innerText || '').replace(/\\s+/g, ' ').trim()"
          + " || el.getAttribute('aria-label') || el.getAttribute('title') || '';\n"
          + "      if (isField) text = type === 'password' ? '' : (el.value || el.textContent ||"
          + " '');\n"
          // A button input shows its value; an image button is named by its alt text.
          + "      if (type === 'submit' || type === 'button' || type === 'reset') text = el.value"
          + " || text;\n"
          + "      if (type === 'image') text = el.getAttribute('alt') || text;\n"
          + "      out.push({tag, id: el.id || '', role: el.getAttribute('role') || '', text:"
          + " String(text).slice(0, 200), hint: isField ? labelOf(el, false) : pressed ?"
          + " labelOf(el, true) : (el.getAttribute('aria-label') || ''), x: r.left, y: r.top, w: r.width, h: r.height,"
          + " clickable: clickable || isField || inClickable, editable: isField && !el.disabled &&"
          + " !el.readOnly, focused: el === focused, checked: el.checked === true, password: type"
          + " === 'password'});\n"
          + "      added = true;\n"
          + "    }\n"
          + "    const kids = (root) => { for (const c of root.children) visit(c, inClickable ||"
          + " clickable); };\n"
          + "    if (el.shadowRoot) kids(el.shadowRoot);\n"
          + "    kids(el);\n"
          + "  };\n"
          + "  if (document.body) visit(document.body, false);\n"
          + "  return JSON.stringify(out);\n"
          + "})()";
}
