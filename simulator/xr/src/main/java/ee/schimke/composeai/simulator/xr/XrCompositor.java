package ee.schimke.composeai.simulator.xr;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import ee.schimke.composeai.simulator.Displays;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 3D perspective compositor and inverse-homography pointer router for Android XR Full Space.
 *
 * <p>Projects every live {@link XrCore.EntityRecord} panel into the XR display's 2D viewport using
 * {@link XrMath.OrbitCamera} and {@link Matrix#setPolyToPoly}, renders them back-to-front over a
 * simulated passthrough room environment, routes display-space {@link MotionEvent}s front-to-back
 * into the hit panel's local coordinates via {@link Matrix#invert}, and projects accessibility
 * {@link Rect}s for {@code hierarchy} / {@code find} / {@code tap}.
 */
final class XrCompositor {

  private static final float VERTICAL_FOV_DEG = 56f;
  private static final int FOCUS_MARGIN_PX = 48;

  /** Cached per-panel projection from the latest frame (or computed on demand). */
  private static final class ProjectedPanel {
    final XrCore.EntityRecord panel;
    final View view;
    final int viewWidth;
    final int viewHeight;
    final float depth;
    final float[] quad; // [x0,y0, x1,y1, x2,y2, x3,y3]
    final Matrix localToScreen;
    final Matrix screenToLocal;
    final boolean invertible;
    final float alpha;
    final float cornerRadiusPx;

    ProjectedPanel(
        XrCore.EntityRecord panel,
        View view,
        int viewWidth,
        int viewHeight,
        float depth,
        float[] quad,
        Matrix localToScreen,
        Matrix screenToLocal,
        boolean invertible,
        float alpha,
        float cornerRadiusPx) {
      this.panel = panel;
      this.view = view;
      this.viewWidth = viewWidth;
      this.viewHeight = viewHeight;
      this.depth = depth;
      this.quad = quad;
      this.localToScreen = localToScreen;
      this.screenToLocal = screenToLocal;
      this.invertible = invertible;
      this.alpha = alpha;
      this.cornerRadiusPx = cornerRadiusPx;
    }
  }

  private final XrCore core;
  private int lastWidth = 2048;
  private int lastHeight = 1280;
  private View capturedGestureView;
  private Matrix capturedGestureInverse;
  private boolean capturedGestureIsOverlay;
  private volatile boolean projectionsDirty = true;
  private final Map<View, ProjectedPanel> lastByView = new HashMap<>();

  XrCompositor(XrCore core) {
    this.core = core;
  }

  /** Marks cached panel projections stale after camera, space, or entity mutations. */
  void invalidate() {
    projectionsDirty = true;
  }

  /** Recomputes cached panel projections against the latest camera, poses, and visibility. */
  void refreshProjections() {
    XrMath.OrbitCamera camera = buildCamera(lastWidth, lastHeight);
    computePanels(camera, lastWidth, lastHeight);
  }

  /** Renders the Full Space scene and any overlay dialogs/popups into a new bitmap. */
  Bitmap capture(int displayId, int widthPx, int heightPx) {
    lastWidth = Math.max(1, widthPx);
    lastHeight = Math.max(1, heightPx);
    Bitmap frame = Bitmap.createBitmap(lastWidth, lastHeight, Bitmap.Config.ARGB_8888);
    Canvas canvas = new Canvas(frame);

    XrMath.OrbitCamera camera = buildCamera(lastWidth, lastHeight);
    drawBackdrop(canvas, camera, lastWidth, lastHeight);

    List<ProjectedPanel> panels = computePanels(camera, lastWidth, lastHeight);
    // Painter's algorithm: farthest first (largest depth first).
    panels.sort(Comparator.comparingDouble((ProjectedPanel p) -> -p.depth));

    Paint panelPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    borderPaint.setStyle(Paint.Style.STROKE);
    borderPaint.setStrokeWidth(Math.max(1.5f, lastWidth * 0.0012f));
    borderPaint.setColor(Color.argb(72, 226, 232, 240));

    Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    shadowPaint.setStyle(Paint.Style.FILL);

    for (ProjectedPanel p : panels) {
      drawPanel(canvas, p, panelPaint, borderPaint, shadowPaint);
    }

    // Draw non-panel overlays (Android Dialog, AlertDialog, PopupWindow, dropdowns) above 3D panels.
    List<View> overlays = overlayWindowsTopFirst(displayId);
    if (!overlays.isEmpty()) {
      List<View> bottomToTop = new ArrayList<>(overlays);
      Collections.reverse(bottomToTop);
      Paint overlayPaint = new Paint();
      for (View overlay : bottomToTop) {
        drawOverlayWindow(canvas, overlay, overlayPaint);
      }
    }

    drawHud(canvas, panels.size() + overlays.size(), lastWidth, lastHeight);
    return frame;
  }

  /**
   * Routes a display-space {@link MotionEvent} to any front-most overlay window ({@code Dialog} /
   * {@code PopupWindow}) first, then through inverse homography to the front-most hit spatial
   * panel (or the target that captured {@code ACTION_DOWN} for the active gesture).
   */
  boolean inject(MotionEvent event, int displayId) {
    int action = event.getActionMasked();
    boolean generic =
        event.isFromSource(InputDevice.SOURCE_MOUSE)
            && (action == MotionEvent.ACTION_SCROLL || action == MotionEvent.ACTION_HOVER_MOVE);

    if (!generic && action != MotionEvent.ACTION_DOWN && capturedGestureView != null) {
      View target = capturedGestureView;
      Matrix inv = capturedGestureInverse;
      boolean wasOverlay = capturedGestureIsOverlay;
      if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
        capturedGestureView = null;
        capturedGestureInverse = null;
        capturedGestureIsOverlay = false;
      }
      if (target.isAttachedToWindow()) {
        if (wasOverlay) {
          return dispatchToOverlay(target, event, false);
        }
        if (inv != null) {
          return dispatchMapped(target, inv, event, false);
        }
      }
    }

    int idx = event.getActionIndex();
    float sx = event.getX(idx);
    float sy = event.getY(idx);

    // Non-panel overlays (dialogs, popups) sit in front of spatial panels and take pointer input first.
    List<View> overlays = overlayWindowsTopFirst(displayId);
    for (View overlay : overlays) {
      if (!isTouchableOverlay(overlay)) continue;
      boolean modal = isTouchModalOverlay(overlay);
      boolean inside = isInsideOverlay(overlay, sx, sy);
      if (modal || inside) {
        if (!generic && action == MotionEvent.ACTION_DOWN) {
          capturedGestureView = overlay;
          capturedGestureInverse = null;
          capturedGestureIsOverlay = true;
        }
        return dispatchToOverlay(overlay, event, generic);
      } else if (!generic
          && action == MotionEvent.ACTION_DOWN
          && hasOverlayFlag(overlay, WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH)) {
        dispatchOutsideOverlay(overlay, event);
      }
    }

    XrMath.OrbitCamera camera = buildCamera(lastWidth, lastHeight);
    List<ProjectedPanel> panels = computePanels(camera, lastWidth, lastHeight);
    // Hit-test nearest first (smallest depth first).
    panels.sort(Comparator.comparingDouble((ProjectedPanel p) -> p.depth));

    float[] pt = new float[2];
    for (ProjectedPanel p : panels) {
      if (!p.invertible) continue;
      pt[0] = sx;
      pt[1] = sy;
      p.screenToLocal.mapPoints(pt);
      if (pt[0] >= 0f && pt[0] <= p.viewWidth && pt[1] >= 0f && pt[1] <= p.viewHeight) {
        if (!generic && action == MotionEvent.ACTION_DOWN) {
          capturedGestureView = p.view;
          capturedGestureInverse = new Matrix(p.screenToLocal);
          capturedGestureIsOverlay = false;
        }
        return dispatchMapped(p.view, p.screenToLocal, event, generic);
      }
    }
    if (!generic && action == MotionEvent.ACTION_DOWN) {
      capturedGestureView = null;
      capturedGestureInverse = null;
      capturedGestureIsOverlay = false;
    }
    return true;
  }

  /** Projects a {@link Rect} in {@code root}'s window coordinates into composed display pixels. */
  boolean mapRootRect(View root, Rect rect) {
    if (projectionsDirty) {
      refreshProjections();
    }
    ProjectedPanel projected = lastByView.get(root);
    if (projected == null) return false;
    int[] loc = new int[2];
    root.getLocationOnScreen(loc);
    RectF local =
        new RectF(
            rect.left - loc[0], rect.top - loc[1], rect.right - loc[0], rect.bottom - loc[1]);
    RectF mapped = new RectF();
    projected.localToScreen.mapRect(mapped, local);
    if (mapped.right <= 0 || mapped.bottom <= 0 || mapped.left >= lastWidth || mapped.top >= lastHeight) {
      return false;
    }
    rect.set(
        Math.round(mapped.left),
        Math.round(mapped.top),
        Math.round(mapped.right),
        Math.round(mapped.bottom));
    return true;
  }

  private List<View> overlayWindowsTopFirst(int displayId) {
    List<View> windows;
    try {
      windows = Displays.windows(displayId);
    } catch (Throwable ignored) {
      return Collections.emptyList();
    }
    if (windows == null || windows.isEmpty()) return Collections.emptyList();
    List<View> overlays = new ArrayList<>();
    for (View view : windows) {
      if (view == null
          || view.getVisibility() != View.VISIBLE
          || view.getWidth() <= 0
          || view.getHeight() <= 0) {
        continue;
      }
      if (core.isSpatialPanelRoot(view) || core.isHiddenMainRoot(view)) continue;
      overlays.add(view);
    }
    return overlays;
  }

  private void drawOverlayWindow(Canvas canvas, View overlay, Paint paint) {
    WindowManager.LayoutParams lp = overlayLayoutParams(overlay);
    if (lp != null && (lp.flags & WindowManager.LayoutParams.FLAG_DIM_BEHIND) != 0) {
      float dim = Math.max(0f, Math.min(1f, lp.dimAmount));
      if (dim > 0f) {
        canvas.drawColor(Color.argb(Math.round(dim * 255f), 0, 0, 0));
      }
    }
    int w = overlay.getWidth();
    int h = overlay.getHeight();
    if (w <= 0 || h <= 0) return;
    int[] loc = new int[2];
    overlay.getLocationOnScreen(loc);
    Bitmap window = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    try {
      Displays.drawWindowView(overlay, window);
      canvas.drawBitmap(window, loc[0], loc[1], paint);
    } finally {
      window.recycle();
    }
  }

  private static WindowManager.LayoutParams overlayLayoutParams(View view) {
    android.view.ViewGroup.LayoutParams lp = view.getLayoutParams();
    return lp instanceof WindowManager.LayoutParams ? (WindowManager.LayoutParams) lp : null;
  }

  private static boolean hasOverlayFlag(View view, int flag) {
    WindowManager.LayoutParams lp = overlayLayoutParams(view);
    return lp != null && (lp.flags & flag) == flag;
  }

  private static boolean isTouchableOverlay(View view) {
    return !hasOverlayFlag(view, WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
  }

  private static boolean isTouchModalOverlay(View view) {
    return !hasOverlayFlag(view, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        && !hasOverlayFlag(view, WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL);
  }

  private static boolean isInsideOverlay(View view, float sx, float sy) {
    int[] loc = new int[2];
    view.getLocationOnScreen(loc);
    return sx >= loc[0]
        && sx <= loc[0] + view.getWidth()
        && sy >= loc[1]
        && sy <= loc[1] + view.getHeight();
  }

  private static boolean dispatchToOverlay(View overlay, MotionEvent event, boolean generic) {
    int[] loc = new int[2];
    overlay.getLocationOnScreen(loc);
    MotionEvent copy = MotionEvent.obtain(event);
    try {
      copy.offsetLocation(-loc[0], -loc[1]);
      return generic ? overlay.dispatchGenericMotionEvent(copy) : overlay.dispatchTouchEvent(copy);
    } finally {
      copy.recycle();
    }
  }

  private static void dispatchOutsideOverlay(View overlay, MotionEvent event) {
    int[] loc = new int[2];
    overlay.getLocationOnScreen(loc);
    MotionEvent outside = MotionEvent.obtain(event);
    try {
      outside.setAction(MotionEvent.ACTION_OUTSIDE);
      outside.offsetLocation(-loc[0], -loc[1]);
      overlay.dispatchTouchEvent(outside);
    } finally {
      outside.recycle();
    }
  }

  private boolean dispatchMapped(View target, Matrix screenToLocal, MotionEvent event, boolean generic) {
    MotionEvent copy = MotionEvent.obtain(event);
    try {
      copy.transform(screenToLocal);
      return generic ? target.dispatchGenericMotionEvent(copy) : target.dispatchTouchEvent(copy);
    } finally {
      copy.recycle();
    }
  }

  private XrMath.OrbitCamera buildCamera(int widthPx, int heightPx) {
    XrMath.Vec3 target = XrMath.Vec3.ZERO;
    String focus = core.focusedPanel();
    if (focus != null && !focus.isEmpty()) {
      for (XrCore.EntityRecord panel : core.visiblePanels()) {
        if (focus.equalsIgnoreCase(panel.name) || focus.equalsIgnoreCase(panel.id)) {
          target = panel.worldPose().pos;
          break;
        }
      }
    }
    return new XrMath.OrbitCamera(
        target,
        core.cameraYawDeg(),
        core.cameraPitchDeg(),
        core.cameraDistanceMeters(),
        VERTICAL_FOV_DEG,
        widthPx,
        heightPx);
  }

  private List<ProjectedPanel> computePanels(XrMath.OrbitCamera camera, int widthPx, int heightPx) {
    List<ProjectedPanel> result = new ArrayList<>();
    Map<View, ProjectedPanel> byView = new HashMap<>();
    String focus = core.focusedPanel();
    XrCore.EntityRecord focusRecord = null;
    if (focus != null && !focus.isEmpty()) {
      for (XrCore.EntityRecord panel : core.visiblePanels()) {
        if (focus.equalsIgnoreCase(panel.name) || focus.equalsIgnoreCase(panel.id)) {
          focusRecord = panel;
          break;
        }
      }
    }

    for (XrCore.EntityRecord panel : core.visiblePanels()) {
      View view = core.resolvePanelView(panel);
      if (view == null || view.getVisibility() != View.VISIBLE) continue;
      int vw = view.getWidth() > 0 ? view.getWidth() : Math.max(1, panel.widthPx);
      int vh = view.getHeight() > 0 ? view.getHeight() : Math.max(1, panel.heightPx);
      if (vw <= 0 || vh <= 0) continue;

      float[] quad;
      float depth;
      if (focusRecord != null) {
        if (panel != focusRecord) continue;
        float availW = Math.max(1f, widthPx - FOCUS_MARGIN_PX * 2f);
        float availH = Math.max(1f, heightPx - FOCUS_MARGIN_PX * 2f);
        float scale = Math.min(availW / vw, availH / vh);
        float dw = vw * scale;
        float dh = vh * scale;
        float left = (widthPx - dw) * 0.5f;
        float top = (heightPx - dh) * 0.5f;
        quad = new float[] {left, top, left + dw, top, left + dw, top + dh, left, top + dh};
        depth = 1.0f;
      } else {
        XrMath.Pose3d worldPose = panel.worldPose();
        XrMath.Vec3 worldScale = panel.worldScale();
        quad = camera.projectPanelQuad(worldPose, panel.widthMeters, panel.heightMeters, worldScale);
        if (quad == null) continue;
        depth = camera.depthOf(worldPose.pos);
        if (depth <= XrMath.OrbitCamera.NEAR_PLANE) continue;
      }

      float[] src = {0f, 0f, vw, 0f, vw, vh, 0f, vh};
      Matrix localToScreen = new Matrix();
      if (!localToScreen.setPolyToPoly(src, 0, quad, 0, 4)) continue;
      Matrix screenToLocal = new Matrix();
      boolean invertible = localToScreen.invert(screenToLocal);
      float cornerPx =
          panel.widthMeters > 0f
              ? (panel.cornerRadiusMeters / panel.widthMeters) * vw
              : Math.min(vw, vh) * 0.04f;
      ProjectedPanel projected =
          new ProjectedPanel(
              panel,
              view,
              vw,
              vh,
              depth,
              quad,
              localToScreen,
              screenToLocal,
              invertible,
              panel.effectiveAlpha(),
              Math.max(0f, Math.min(cornerPx, Math.min(vw, vh) * 0.25f)));
      result.add(projected);
      byView.put(view, projected);
    }

    lastByView.clear();
    lastByView.putAll(byView);
    projectionsDirty = false;
    return result;
  }

  private void drawBackdrop(Canvas canvas, XrMath.OrbitCamera camera, int w, int h) {
    float passthrough = Math.max(0f, Math.min(1f, core.passthroughOpacity()));
    int topColor = blendArgb(Color.rgb(8, 11, 18), Color.rgb(22, 30, 44), passthrough);
    int midColor = blendArgb(Color.rgb(10, 14, 24), Color.rgb(30, 38, 52), passthrough);
    int bottomColor = blendArgb(Color.rgb(6, 9, 15), Color.rgb(18, 22, 32), passthrough);

    Paint bg = new Paint();
    bg.setShader(
        new LinearGradient(
            0f,
            0f,
            0f,
            h,
            new int[] {topColor, midColor, bottomColor},
            new float[] {0f, 0.52f, 1f},
            Shader.TileMode.CLAMP));
    canvas.drawRect(0f, 0f, w, h, bg);

    if (!core.showRoomGuides() || (core.focusedPanel() != null && !core.focusedPanel().isEmpty())) {
      return;
    }

    // Subtle floor perspective grid at y = -1.2m so depth and parallax read immediately.
    Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
    grid.setStrokeWidth(Math.max(1f, w * 0.0007f));
    grid.setColor(Color.argb(Math.round(28 + 30 * passthrough), 148, 163, 184));
    float floorY = -1.2f;
    for (float x = -3.0f; x <= 3.01f; x += 0.5f) {
      drawLine3d(canvas, camera, new XrMath.Vec3(x, floorY, -3.5f), new XrMath.Vec3(x, floorY, 2.0f), grid);
    }
    for (float z = -3.5f; z <= 2.01f; z += 0.5f) {
      drawLine3d(canvas, camera, new XrMath.Vec3(-3.0f, floorY, z), new XrMath.Vec3(3.0f, floorY, z), grid);
    }

    // Subtle ARCore simulated wall & anchor wireframes.
    Paint wallPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    wallPaint.setStrokeWidth(Math.max(1.2f, w * 0.0009f));
    wallPaint.setColor(Color.argb(Math.round(26 + 26 * passthrough), 96, 165, 250));
    for (XrCore.PlaneRecord plane : core.planes()) {
      if (!"WALL".equals(plane.label)) continue;
      float hx = plane.extentX * 0.5f;
      float hz = plane.extentZ * 0.5f;
      XrMath.Vec3 c0 = plane.pose.transformPoint(new XrMath.Vec3(-hx, 0f, -hz));
      XrMath.Vec3 c1 = plane.pose.transformPoint(new XrMath.Vec3(hx, 0f, -hz));
      XrMath.Vec3 c2 = plane.pose.transformPoint(new XrMath.Vec3(hx, 0f, hz));
      XrMath.Vec3 c3 = plane.pose.transformPoint(new XrMath.Vec3(-hx, 0f, hz));
      drawLine3d(canvas, camera, c0, c1, wallPaint);
      drawLine3d(canvas, camera, c1, c2, wallPaint);
      drawLine3d(canvas, camera, c2, c3, wallPaint);
      drawLine3d(canvas, camera, c3, c0, wallPaint);
    }
  }

  private static void drawLine3d(
      Canvas canvas, XrMath.OrbitCamera camera, XrMath.Vec3 a, XrMath.Vec3 b, Paint paint) {
    float da = camera.depthOf(a);
    float db = camera.depthOf(b);
    float near = XrMath.OrbitCamera.NEAR_PLANE + 0.02f;
    if (da <= near && db <= near) return;
    XrMath.Vec3 pA = a;
    XrMath.Vec3 pB = b;
    if (da <= near) {
      float t = (near - da) / (db - da);
      pA = a.add(b.sub(a).scale(t));
    } else if (db <= near) {
      float t = (near - db) / (da - db);
      pB = b.add(a.sub(b).scale(t));
    }
    XrMath.ProjectedPoint sa = camera.project(pA);
    XrMath.ProjectedPoint sb = camera.project(pB);
    if (sa != null && sb != null) {
      canvas.drawLine(sa.x, sa.y, sb.x, sb.y, paint);
    }
  }

  private void drawPanel(
      Canvas canvas,
      ProjectedPanel p,
      Paint panelPaint,
      Paint borderPaint,
      Paint shadowPaint) {
    ensureLaidOut(p.view, p.viewWidth, p.viewHeight);
    Bitmap panelBitmap = Bitmap.createBitmap(p.viewWidth, p.viewHeight, Bitmap.Config.ARGB_8888);
    try {
      Displays.drawWindowView(p.view, panelBitmap);

      // Soft drop shadow slightly offset downward.
      Path shadowPath = new Path();
      float drop = Math.max(4f, lastHeight * 0.008f);
      shadowPath.moveTo(p.quad[0], p.quad[1] + drop);
      shadowPath.lineTo(p.quad[2], p.quad[3] + drop);
      shadowPath.lineTo(p.quad[4], p.quad[5] + drop);
      shadowPath.lineTo(p.quad[6], p.quad[7] + drop);
      shadowPath.close();
      shadowPaint.setColor(Color.argb(Math.round(70 * p.alpha), 0, 0, 0));
      canvas.drawPath(shadowPath, shadowPaint);

      int save = canvas.save();
      canvas.concat(p.localToScreen);
      if (p.cornerRadiusPx > 0.5f) {
        Path clip = new Path();
        clip.addRoundRect(
            new RectF(0f, 0f, p.viewWidth, p.viewHeight),
            p.cornerRadiusPx,
            p.cornerRadiusPx,
            Path.Direction.CW);
        canvas.clipPath(clip);
      }
      panelPaint.setAlpha(Math.round(Math.max(0f, Math.min(1f, p.alpha)) * 255f));
      canvas.drawBitmap(panelBitmap, 0f, 0f, panelPaint);
      canvas.restoreToCount(save);

      // Crisp glass bezel outline around the projected quad.
      Path outline = new Path();
      outline.moveTo(p.quad[0], p.quad[1]);
      outline.lineTo(p.quad[2], p.quad[3]);
      outline.lineTo(p.quad[4], p.quad[5]);
      outline.lineTo(p.quad[6], p.quad[7]);
      outline.close();
      canvas.drawPath(outline, borderPaint);
    } finally {
      panelBitmap.recycle();
    }
  }

  private static void ensureLaidOut(View view, int w, int h) {
    if (view.getWidth() > 0 && view.getHeight() > 0) return;
    int mw = View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY);
    int mh = View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY);
    view.measure(mw, mh);
    view.layout(0, 0, w, h);
  }

  private void drawHud(Canvas canvas, int panelCount, int w, int h) {
    if (panelCount > 0) return;
    Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    text.setColor(Color.argb(180, 203, 213, 225));
    text.setTextAlign(Paint.Align.CENTER);
    text.setTextSize(Math.max(18f, h * 0.026f));
    canvas.drawText("Android XR — Full Space (no visible spatial panels)", w * 0.5f, h * 0.5f, text);
  }

  private static int blendArgb(int a, int b, float t) {
    int r = Math.round(Color.red(a) + (Color.red(b) - Color.red(a)) * t);
    int g = Math.round(Color.green(a) + (Color.green(b) - Color.green(a)) * t);
    int bl = Math.round(Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t);
    return Color.rgb(r, g, bl);
  }
}
