package ee.schimke.composeai.simulator;

import android.graphics.Rect;
import android.os.Bundle;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A web page's accessibility nodes, under the view that shows it: the links, buttons, fields and
 * text in view ({@link ChromiumTab#ELEMENTS_SCRIPT}), read each time the host's node is asked for,
 * so {@code hierarchy}, {@code find} and {@code tap {"text":…}} see the page. A field's label is its
 * content description and hint, its value its text. The WebView's counterpart of {@link
 * WebSurface}'s provider.
 */
final class PageNodes extends AccessibilityNodeProvider {

  private final View host;
  private final Supplier<JSONArray> elements;
  private final String hostClass;
  private JSONArray nodes = new JSONArray();

  PageNodes(View host, Supplier<JSONArray> elements, String hostClass) {
    this.host = host;
    this.elements = elements;
    this.hostClass = hostClass;
  }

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

  private AccessibilityNodeInfo host() {
    AccessibilityNodeInfo info = AccessibilityNodeInfo.obtain(host);
    host.onInitializeAccessibilityNodeInfo(info);
    info.setClassName(hostClass);
    try {
      JSONArray read = elements.get();
      nodes = read == null ? new JSONArray() : read;
    } catch (RuntimeException e) {
      nodes = new JSONArray();
    }
    for (int i = 0; i < nodes.length(); i++) info.addChild(host, i + 1);
    return info;
  }

  private AccessibilityNodeInfo node(int virtualId, JSONObject element) {
    AccessibilityNodeInfo info = AccessibilityNodeInfo.obtain(host, virtualId);
    info.setParent(host);
    info.setPackageName(host.getContext().getPackageName());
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
    host.getLocationOnScreen(origin);
    Rect screen = new Rect(local);
    screen.offset(origin[0], origin[1]);
    screen.intersect(origin[0], origin[1], origin[0] + host.getWidth(), origin[1] + host.getHeight());
    info.setBoundsInScreen(screen);
    return info;
  }

  private Rect bounds(JSONObject element) {
    float density = host.getResources().getDisplayMetrics().density;
    double x = element.optDouble("x") * density;
    double y = element.optDouble("y") * density;
    double w = element.optDouble("w") * density;
    double h = element.optDouble("h") * density;
    return new Rect(
        (int) Math.round(x), (int) Math.round(y), (int) Math.round(x + w), (int) Math.round(y + h));
  }
}
