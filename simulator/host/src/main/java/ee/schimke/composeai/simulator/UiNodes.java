package ee.schimke.composeai.simulator;

import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The nodes on screen with what a person or a test reads of them, for the {@code capture}
 * command's redraw report ({@link RedrawReport}): Compose's semantics (unmerged, so each text is a
 * node of its own, with its {@code testTag} whether or not the app exposes tags as resource ids),
 * keyed by semantics id, and views with text, a content description or a resource id, keyed by
 * the view. Bounds are on screen.
 */
final class UiNodes {

  private static final int MAX_NODES = 4_000;

  private UiNodes() {}

  static List<RedrawReport.UiNode> collect(List<View> roots) {
    List<RedrawReport.UiNode> out = new ArrayList<>();
    for (View root : roots) view(root, out);
    return out;
  }

  private static void view(View view, List<RedrawReport.UiNode> out) {
    if (out.size() >= MAX_NODES || !view.isShown()) return;
    if (compose(view, out)) return;
    String text = view instanceof TextView ? string(((TextView) view).getText()) : null;
    String desc = string(view.getContentDescription());
    String id = resourceName(view);
    if (text != null || desc != null || id != null) {
      int[] at = new int[2];
      view.getLocationOnScreen(at);
      out.add(
          new RedrawReport.UiNode(
              "v" + Integer.toHexString(System.identityHashCode(view)),
              view.getClass().getName(),
              at[0],
              at[1],
              at[0] + view.getWidth(),
              at[1] + view.getHeight(),
              text,
              desc,
              null,
              id));
    }
    if (view instanceof ViewGroup) {
      ViewGroup group = (ViewGroup) view;
      for (int i = 0; i < group.getChildCount(); i++) view(group.getChildAt(i), out);
    }
  }

  /** Reads a Compose host's semantics into [out]; false when [view] is not one. */
  private static boolean compose(View view, List<RedrawReport.UiNode> out) {
    Object owner;
    Object root;
    try {
      Method getOwner = view.getClass().getMethod("getSemanticsOwner");
      owner = getOwner.invoke(view);
      if (owner == null) return true;
      root = owner.getClass().getMethod("getUnmergedRootSemanticsNode").invoke(owner);
    } catch (NoSuchMethodException e) {
      return false;
    } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
      return true;
    }
    int[] at = new int[2];
    view.getLocationOnScreen(at);
    String host = "c" + Integer.toHexString(System.identityHashCode(view)) + ":";
    semantics(root, host, at, new HashSet<>(), out);
    // An AndroidView inside the composition: its views are children of the host view.
    if (view instanceof ViewGroup) {
      ViewGroup group = (ViewGroup) view;
      for (int i = 0; i < group.getChildCount(); i++) view(group.getChildAt(i), out);
    }
    return true;
  }

  private static void semantics(
      Object node, String host, int[] at, Set<Integer> seen, List<RedrawReport.UiNode> out) {
    if (out.size() >= MAX_NODES) return;
    try {
      Class<?> type = node.getClass();
      int id = (int) type.getMethod("getId").invoke(node);
      if (!seen.add(id)) return;
      String text = null;
      String desc = null;
      String tag = null;
      Object config = type.getMethod("getConfig").invoke(node);
      if (config instanceof Iterable<?>) {
        for (Object e : (Iterable<?>) config) {
          if (!(e instanceof Map.Entry<?, ?>)) continue;
          Map.Entry<?, ?> entry = (Map.Entry<?, ?>) e;
          Object key = entry.getKey();
          if (key == null) continue;
          String name = String.valueOf(key.getClass().getMethod("getName").invoke(key));
          switch (name) {
            case "Text":
              text = join(entry.getValue());
              break;
            case "EditableText":
              if (text == null) text = string(entry.getValue());
              break;
            case "ContentDescription":
              desc = join(entry.getValue());
              break;
            case "TestTag":
              tag = string(entry.getValue());
              break;
            default:
              break;
          }
        }
      }
      if (text != null || desc != null || tag != null) {
        Object bounds = type.getMethod("getBoundsInRoot").invoke(node);
        Class<?> rect = bounds.getClass();
        int left = Math.round((float) rect.getMethod("getLeft").invoke(bounds));
        int top = Math.round((float) rect.getMethod("getTop").invoke(bounds));
        int right = Math.round((float) rect.getMethod("getRight").invoke(bounds));
        int bottom = Math.round((float) rect.getMethod("getBottom").invoke(bounds));
        if (right > left && bottom > top) {
          out.add(
              new RedrawReport.UiNode(
                  host + id,
                  "compose",
                  at[0] + left,
                  at[1] + top,
                  at[0] + right,
                  at[1] + bottom,
                  text,
                  desc,
                  tag,
                  null));
        }
      }
      Object children = type.getMethod("getChildren").invoke(node);
      if (children instanceof Iterable<?>) {
        for (Object child : (Iterable<?>) children) {
          if (child != null) semantics(child, host, at, seen, out);
        }
      }
    } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
      // A node this Compose version reads otherwise: left out.
    }
  }

  /**
   * Whether a running Compose {@code Recomposer} has work to do (changes to apply, frames awaited);
   * false without Compose.
   */
  static boolean composePending(ClassLoader loader) {
    try {
      Class<?> recomposer = Class.forName("androidx.compose.runtime.Recomposer", false, loader);
      Object companion = recomposer.getField("Companion").get(null);
      Object flow = companion.getClass().getMethod("getRunningRecomposers").invoke(companion);
      Method value =
          Class.forName("kotlinx.coroutines.flow.StateFlow", false, loader).getMethod("getValue");
      for (Object info : (Iterable<?>) value.invoke(flow)) {
        // RecomposerInfoImpl is an inner class of the Recomposer it describes.
        for (java.lang.reflect.Field f : info.getClass().getDeclaredFields()) {
          if (!recomposer.isAssignableFrom(f.getType())) continue;
          f.setAccessible(true);
          Object owner = f.get(info);
          if (owner != null
              && Boolean.TRUE.equals(recomposer.getMethod("getHasPendingWork").invoke(owner))) {
            return true;
          }
        }
      }
    } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
      // No Compose, or a version that keeps it otherwise: the screen's stillness decides.
    }
    return false;
  }

  private static String join(Object value) {
    if (value instanceof Iterable<?>) {
      StringBuilder b = new StringBuilder();
      for (Object o : (Iterable<?>) value) {
        if (b.length() > 0) b.append(' ');
        b.append(o);
      }
      return b.length() == 0 ? null : b.toString();
    }
    return string(value);
  }

  private static String string(Object value) {
    if (value == null) return null;
    String s = value.toString();
    return s.isEmpty() ? null : s;
  }

  private static String resourceName(View view) {
    int id = view.getId();
    if (id == View.NO_ID || (id >>> 24) == 0) return null;
    try {
      return view.getResources().getResourceName(id);
    } catch (RuntimeException e) {
      return null;
    }
  }
}
