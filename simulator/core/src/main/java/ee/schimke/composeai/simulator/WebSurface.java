package ee.schimke.composeai.simulator;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The page of the device's browser ({@link BrowserActivity}): draws the host Chromium's latest
 * picture of it, and hands it the touches, keys and text this view gets, in CSS pixels. A touch
 * that stays put is a click; one that moves scrolls the page.
 *
 * <p>Its accessibility nodes are the page's: the links, buttons, fields and text in view ({@link
 * ChromiumTab#elements}), read when asked, so {@code hierarchy}, {@code find} and {@code tap
 * {"text":…}} see the page as they see the app's views. A field's label is its content description
 * and hint; its value its text.
 */
final class WebSurface extends View {

  private final BrowserActivity activity;
  private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
  private final Rect source = new Rect();
  private final Rect target = new Rect();
  private final float density;
  private final int slop;
  private Bitmap frame;
  private float downX;
  private float downY;
  private float lastX;
  private float lastY;
  private boolean scrolling;
  private JSONArray nodes = new JSONArray();

  WebSurface(BrowserActivity activity) {
    super(activity);
    this.activity = activity;
    this.density = activity.getResources().getDisplayMetrics().density;
    this.slop = SystemWork.viewConfiguration(activity).getScaledTouchSlop();
    setFocusable(true);
    setFocusableInTouchMode(true);
    setBackgroundColor(Color.WHITE);
    setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
  }

  void show(Bitmap bitmap) {
    frame = bitmap;
    invalidate();
  }

  @Override
  protected void onSizeChanged(int w, int h, int oldw, int oldh) {
    super.onSizeChanged(w, h, oldw, oldh);
    if (w > 0 && h > 0) activity.surfaceSized(w, h);
  }

  @Override
  protected void onDraw(Canvas canvas) {
    super.onDraw(canvas);
    Bitmap shown = frame;
    if (shown == null) return;
    // The frame is the viewport at the device's scale; a resize shows the last one stretched
    // until the next arrives.
    source.set(0, 0, shown.getWidth(), shown.getHeight());
    target.set(0, 0, getWidth(), getHeight());
    canvas.drawBitmap(shown, source, target, paint);
  }

  // ---------------------------------------------------------------------------------------------
  // Touch

  @Override
  public boolean onTouchEvent(MotionEvent event) {
    switch (event.getActionMasked()) {
      case MotionEvent.ACTION_DOWN:
        requestFocus();
        downX = lastX = event.getX();
        downY = lastY = event.getY();
        scrolling = false;
        return true;
      case MotionEvent.ACTION_MOVE:
        if (!scrolling && Math.hypot(event.getX() - downX, event.getY() - downY) > slop) {
          scrolling = true;
        }
        if (scrolling) {
          float dx = event.getX() - lastX;
          float dy = event.getY() - lastY;
          lastX = event.getX();
          lastY = event.getY();
          ChromiumTab tab = activity.tab();
          if (tab != null) tab.scroll(css(downX), css(downY), css(dx), css(dy));
        }
        return true;
      case MotionEvent.ACTION_UP:
        ChromiumTab tab = activity.tab();
        if (tab != null) {
          if (!scrolling) tab.tap(css(event.getX()), css(event.getY()));
          activity.refresh();
        }
        return true;
      default:
        return true;
    }
  }

  private double css(float px) {
    return px / density;
  }

  // ---------------------------------------------------------------------------------------------
  // Keys and text

  @Override
  public boolean onKeyDown(int keyCode, KeyEvent event) {
    if (keyCode == KeyEvent.KEYCODE_BACK) return super.onKeyDown(keyCode, event);
    ChromiumTab tab = activity.tab();
    if (tab == null) return super.onKeyDown(keyCode, event);
    int modifiers =
        ChromiumTab.modifiers(
            event.isAltPressed(),
            event.isCtrlPressed(),
            event.isMetaPressed(),
            event.isShiftPressed());
    BrowserKeys.Key key = BrowserKeys.of(keyCode);
    boolean shortcut = event.isCtrlPressed() || event.isMetaPressed();
    if (shortcut && BrowserKeys.command(keyCode) != null) {
      tab.command(
          BrowserKeys.command(keyCode),
          BrowserKeys.letter(keyCode),
          BrowserKeys.windowsLetter(keyCode),
          modifiers);
    } else if (key != null) {
      tab.key(key.key, key.code, key.windowsCode, modifiers);
    } else {
      int unicode = event.getUnicodeChar(event.getMetaState());
      if (unicode == 0 || shortcut) return super.onKeyDown(keyCode, event);
      tab.insertText(new String(Character.toChars(unicode)));
    }
    activity.refresh();
    return true;
  }

  @Override
  public boolean onKeyUp(int keyCode, KeyEvent event) {
    if (keyCode == KeyEvent.KEYCODE_BACK) return super.onKeyUp(keyCode, event);
    return activity.tab() != null || super.onKeyUp(keyCode, event);
  }

  @Override
  public InputConnection onCreateInputConnection(EditorInfo info) {
    info.inputType = EditorInfo.TYPE_CLASS_TEXT;
    info.imeOptions = EditorInfo.IME_ACTION_GO;
    return new BaseInputConnection(this, false) {
      @Override
      public boolean commitText(CharSequence text, int newCursorPosition) {
        ChromiumTab tab = activity.tab();
        if (tab != null) tab.insertText(text.toString());
        return true;
      }

      @Override
      public boolean deleteSurroundingText(int beforeLength, int afterLength) {
        ChromiumTab tab = activity.tab();
        if (tab != null) {
          for (int i = 0; i < beforeLength; i++) tab.key("Backspace", "Backspace", 8, 0);
        }
        return true;
      }
    };
  }

  // ---------------------------------------------------------------------------------------------
  // The page's accessibility nodes

  @Override
  public AccessibilityNodeProvider getAccessibilityNodeProvider() {
    return provider;
  }

  private final AccessibilityNodeProvider provider =
      new AccessibilityNodeProvider() {
        @Override
        public AccessibilityNodeInfo createAccessibilityNodeInfo(int virtualId) {
          if (virtualId == HOST_VIEW_ID) return host();
          JSONObject element = nodes.optJSONObject(virtualId - 1);
          return element == null ? null : node(virtualId, element);
        }

        @Override
        public boolean performAction(int virtualId, int action, Bundle arguments) {
          return false;
        }
      };

  private AccessibilityNodeInfo host() {
    AccessibilityNodeInfo info = AccessibilityNodeInfo.obtain(this);
    onInitializeAccessibilityNodeInfo(info);
    info.setClassName("android.webkit.WebView");
    ChromiumTab tab = activity.tab();
    try {
      nodes = tab == null ? new JSONArray() : tab.elements();
    } catch (RuntimeException e) {
      nodes = new JSONArray();
    }
    for (int i = 0; i < nodes.length(); i++) info.addChild(this, i + 1);
    return info;
  }

  private AccessibilityNodeInfo node(int virtualId, JSONObject element) {
    AccessibilityNodeInfo info = AccessibilityNodeInfo.obtain(this, virtualId);
    info.setParent(this);
    info.setPackageName(getContext().getPackageName());
    boolean editable = element.optBoolean("editable");
    boolean clickable = element.optBoolean("clickable");
    info.setClassName(
        editable
            ? "android.widget.EditText"
            : clickable ? "android.widget.Button" : "android.widget.TextView");
    String text = element.optString("text");
    String hint = element.optString("hint");
    if (!text.isEmpty()) info.setText(text);
    if (!hint.isEmpty()) {
      info.setContentDescription(hint);
      if (android.os.Build.VERSION.SDK_INT >= 26) info.setHintText(hint);
    }
    String id = element.optString("id");
    if (!id.isEmpty()) info.setViewIdResourceName(id);
    info.setEditable(editable);
    info.setClickable(clickable);
    info.setFocusable(clickable || editable);
    info.setFocused(element.optBoolean("focused"));
    info.setPassword(element.optBoolean("password"));
    if (element.optBoolean("checked")) {
      info.setCheckable(true);
      info.setChecked(true);
    }
    info.setEnabled(true);
    info.setVisibleToUser(true);
    Rect local = bounds(element);
    info.setBoundsInParent(local);
    int[] origin = new int[2];
    getLocationOnScreen(origin);
    Rect screen = new Rect(local);
    screen.offset(origin[0], origin[1]);
    screen.intersect(origin[0], origin[1], origin[0] + getWidth(), origin[1] + getHeight());
    info.setBoundsInScreen(screen);
    return info;
  }

  private Rect bounds(JSONObject element) {
    double x = element.optDouble("x") * density;
    double y = element.optDouble("y") * density;
    double w = element.optDouble("w") * density;
    double h = element.optDouble("h") * density;
    return new Rect(
        (int) Math.round(x), (int) Math.round(y), (int) Math.round(x + w), (int) Math.round(y + h));
  }
}
