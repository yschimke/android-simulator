package ee.schimke.composeai.simulator;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import ee.schimke.composeai.chromium.Cdp;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/**
 * The device browser's screen ({@link DeviceBrowser}): a toolbar — the page's title and URL, and
 * for a Custom Tab a close button, in the tab's toolbar color — over the page, which a host
 * Chromium tab renders ({@link WebSurface}). Back goes back in the page's history, then closes.
 *
 * <p>A navigation to a URL no web page serves is started on the device as Chrome starts it; a
 * Custom Tab closes first, so the app the link opens is on top, as when Chrome hands an OAuth
 * redirect to the app that opened the tab. An {@code intent:} URL nothing takes loads its {@code
 * S.browser_fallback_url}; anything else nothing takes leaves the page where it is.
 */
public final class BrowserActivity extends Activity implements ChromiumTab.Listener {

  static final String EXTRA_TOOLBAR_COLOR = "android.support.customtabs.extra.TOOLBAR_COLOR";

  private static final int TOOLBAR_DP = 56;

  /**
   * How long input waits for a fresh picture of the page: a page mid-navigation has none to give,
   * and the screencast's next frame shows it then.
   */
  private static final long REFRESH_TIMEOUT_MS = 500;

  private static final int DEFAULT_TOOLBAR = 0xFFF1F3F4;

  private final Handler main = new Handler(Looper.getMainLooper());

  /** Chromium's calls that may take long (its start, a load) run here, in order. */
  private final ExecutorService engine =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread thread = new Thread(r, "device-browser");
            thread.setDaemon(true);
            return thread;
          });

  private final AtomicReference<byte[]> nextFrame = new AtomicReference<>();
  private final AtomicBoolean framePosted = new AtomicBoolean();

  private DeviceBrowser browser;
  private volatile ChromiumTab tab;
  private Future<?> opening;
  private WebSurface surface;
  private TextView title;
  private TextView address;
  private boolean customTab;
  private String startUrl;
  private String lastUrl;
  private boolean returned;

  /** This page's number among the browser's, from 1: its {@code tab} in events and state. */
  private int number;

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    setTheme(android.R.style.Theme_Material_Light_NoActionBar);
    super.onCreate(savedInstanceState);
    browser = DeviceBrowser.current;
    Intent intent = getIntent();
    customTab = intent.hasExtra(ScriptBrowser.EXTRA_CUSTOM_TABS_SESSION);
    startUrl = intent.getDataString();
    lastUrl = startUrl;
    setContentView(layout(intent.getIntExtra(EXTRA_TOOLBAR_COLOR, DEFAULT_TOOLBAR)));
    showLocation(startUrl, "");
    if (browser != null) {
      number = browser.nextTab++;
      browser.open.add(this);
    }
    JSONObject open = describe();
    DeviceBrowser.put(open, "intent", Intents.toJson(intent));
    event("open", open);
  }

  private View layout(int toolbarColor) {
    float density = getResources().getDisplayMetrics().density;
    boolean dark = Color.luminance(toolbarColor) < 0.5f;
    int ink = dark ? Color.WHITE : 0xFF202124;
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackgroundColor(Color.WHITE);

    LinearLayout toolbar = new LinearLayout(this);
    toolbar.setOrientation(LinearLayout.HORIZONTAL);
    toolbar.setGravity(Gravity.CENTER_VERTICAL);
    toolbar.setBackgroundColor(toolbarColor);
    int pad = (int) (8 * density);
    toolbar.setPadding(customTab ? 0 : 4 * pad / 2, 0, pad, 0);
    if (customTab) {
      TextView close = new TextView(this);
      close.setText("✕");
      close.setTextColor(ink);
      close.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
      close.setGravity(Gravity.CENTER);
      close.setContentDescription("Close tab");
      close.setClickable(true);
      close.setOnClickListener(v -> finish());
      toolbar.addView(close, new LinearLayout.LayoutParams((int) (TOOLBAR_DP * density), -1));
    }
    LinearLayout texts = new LinearLayout(this);
    texts.setOrientation(LinearLayout.VERTICAL);
    title = new TextView(this);
    title.setTextColor(ink);
    title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
    title.setTypeface(Typeface.DEFAULT_BOLD);
    title.setSingleLine(true);
    title.setEllipsize(TextUtils.TruncateAt.END);
    address = new TextView(this);
    address.setTextColor(dark ? 0xCCFFFFFF : 0xFF5F6368);
    address.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
    address.setSingleLine(true);
    address.setEllipsize(TextUtils.TruncateAt.END);
    texts.addView(title);
    texts.addView(address);
    toolbar.addView(texts, new LinearLayout.LayoutParams(0, -2, 1));
    root.addView(
        toolbar,
        new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, (int) (TOOLBAR_DP * density)));

    surface = new WebSurface(this);
    root.addView(surface, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
    surface.requestFocus();
    return root;
  }

  /** The surface has its size: the page opens at it, or follows it. */
  void surfaceSized(int width, int height) {
    float density = getResources().getDisplayMetrics().density;
    int cssWidth = Math.max(1, Math.round(width / density));
    int cssHeight = Math.max(1, Math.round(height / density));
    if (opening == null) {
      opening =
          engine.submit(
              () -> {
                try {
                  ChromiumTab opened =
                      ChromiumTab.open(
                          DeviceBrowser.engine.start(), this, cssWidth, cssHeight, density);
                  tab = opened;
                  if (isDestroyed()) {
                    opened.close();
                    return;
                  }
                  opened.navigate(startUrl);
                } catch (Exception e) {
                  System.err.println("browser: cannot open " + startUrl + ": " + e);
                  main.post(() -> failed(e));
                }
              });
    } else {
      engine.execute(
          () -> {
            ChromiumTab now = tab;
            if (now != null) now.resize(cssWidth, cssHeight, density);
          });
    }
  }

  private void failed(Exception e) {
    JSONObject body = describe();
    DeviceBrowser.put(body, "error", String.valueOf(e.getMessage()));
    event("error", body);
    title.setText("The browser could not start");
    address.setText(String.valueOf(e.getMessage()));
  }

  /** The page, once it is open: waits for it a little, as a touch right after the start does. */
  ChromiumTab tab() {
    ChromiumTab now = tab;
    if (now != null || opening == null) return now;
    try {
      opening.get(Cdp.TIMEOUT_MS, TimeUnit.MILLISECONDS);
    } catch (Exception e) {
      return null;
    }
    return tab;
  }

  /**
   * After input, the picture of the page as it is now rather than the screencast's last frame,
   * which may not have arrived: a screenshot right after a tap shows what the tap did.
   */
  void refresh() {
    ChromiumTab now = tab;
    if (now == null) return;
    try {
      showFrame(now.capture("jpeg", REFRESH_TIMEOUT_MS));
    } catch (RuntimeException e) {
      // The screencast's next frame will do.
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The page's events, on its DevTools connection's events thread

  @Override
  public void frame(byte[] jpeg) {
    nextFrame.set(jpeg);
    if (framePosted.compareAndSet(false, true)) {
      main.post(
          () -> {
            framePosted.set(false);
            byte[] bytes = nextFrame.getAndSet(null);
            if (bytes != null) showFrame(bytes);
          });
    }
  }

  private void showFrame(byte[] bytes) {
    Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
    if (bitmap != null && surface != null) surface.show(bitmap);
  }

  @Override
  public void navigated(String url, String pageTitle) {
    main.post(
        () -> {
          if (isDestroyed()) return;
          boolean moved = !url.equals(lastUrl);
          lastUrl = url;
          showLocation(url, pageTitle);
          if (moved || !pageTitle.isEmpty()) {
            JSONObject body = describe();
            DeviceBrowser.put(body, "title", pageTitle);
            if (moved || !pageTitle.equals(shownTitle)) event("navigate", body);
          }
          shownTitle = pageTitle;
        });
  }

  private String shownTitle = "";

  @Override
  public void external(String url) {
    main.post(() -> handOver(url));
  }

  @Override
  public void closed() {
    main.post(
        () -> {
          if (!isFinishing() && !isDestroyed()) finish();
        });
  }

  /** [url], which the page navigated to and no web page serves, goes to the device. */
  private void handOver(String url) {
    if (isDestroyed() || browser == null) return;
    Intent link = browser.resolvable(url);
    JSONObject body = describe();
    DeviceBrowser.put(body, "to", url);
    if (link == null) {
      String fallback =
          BrowserUrls.kind(url) == BrowserUrls.Kind.INTENT ? BrowserUrls.fallbackUrl(url) : null;
      DeviceBrowser.put(body, "handled", false);
      DeviceBrowser.put(body, "ok", false);
      if (fallback != null) {
        DeviceBrowser.put(body, "fallback", fallback);
        engine.execute(() -> tab().navigate(fallback));
      }
      event("return", body);
      return;
    }
    DeviceBrowser.put(body, "intent", Intents.toJson(link));
    DeviceBrowser.put(body, "ok", true);
    event("return", body);
    returned = true;
    // A Custom Tab is the app's: it closes, and the link's activity comes up over the app.
    if (customTab) finish();
    startActivity(link);
  }

  private void showLocation(String url, String pageTitle) {
    if (title == null) return;
    String host = url;
    try {
      android.net.Uri uri = android.net.Uri.parse(url);
      if (uri.getHost() != null) host = uri.getHost();
    } catch (RuntimeException e) {
      // Not a URL to shorten.
    }
    title.setText(pageTitle == null || pageTitle.isEmpty() ? host : pageTitle);
    address.setText(url);
    setTitle(pageTitle == null || pageTitle.isEmpty() ? host : pageTitle);
  }

  // ---------------------------------------------------------------------------------------------

  @Override
  @SuppressWarnings("deprecation")
  public void onBackPressed() {
    ChromiumTab now = tab;
    if (now != null) {
      try {
        if (now.back()) return;
      } catch (RuntimeException e) {
        // Gone: close.
      }
    }
    finish();
  }

  @Override
  protected void onDestroy() {
    super.onDestroy();
    if (browser != null) browser.open.remove(this);
    ChromiumTab now = tab;
    engine.execute(
        () -> {
          ChromiumTab closing = tab;
          if (closing != null) closing.close();
        });
    engine.shutdown();
    JSONObject body = describe();
    DeviceBrowser.put(body, "returned", returned);
    event("closed", body);
    if (now == null && opening != null) opening.cancel(false);
  }

  JSONObject describe() {
    JSONObject json = new JSONObject();
    DeviceBrowser.put(json, "tab", number);
    DeviceBrowser.put(json, "url", lastUrl);
    DeviceBrowser.put(json, "customTab", customTab);
    ChromiumTab now = tab;
    if (now != null && !now.title().isEmpty()) DeviceBrowser.put(json, "title", now.title());
    return json;
  }

  private void event(String op, JSONObject body) {
    if (browser != null) browser.event(op, body);
  }
}
