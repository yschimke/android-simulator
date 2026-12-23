package ee.schimke.composeai.simulator;

import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.OverScroller;

/**
 * A finger's or a mouse's scrolling of a web page drawn in [view], as Android's WebView does it: a
 * drag moves the page with the finger, a lift at speed flings it on, a touch stops it, and a mouse's
 * wheel moves it by notches. The page is in a browser of its own, so each frame's movement is sent
 * to it as a wheel's ({@link Sink}).
 */
final class PageScroll {

  /** Takes a movement of the page at ([x], [y]), all in CSS pixels; a positive [dy] goes down it. */
  interface Sink {
    void scroll(double x, double y, double dx, double dy);
  }

  private final View view;
  private final float density;
  private final Sink sink;
  private final ViewConfiguration config;
  private final OverScroller scroller;
  private final Runnable step = this::step;
  private VelocityTracker velocity;
  private float downX;
  private float downY;
  private float lastX;
  private float lastY;
  private int flungX;
  private int flungY;
  private boolean dragging;

  PageScroll(View view, ViewConfiguration config, Sink sink) {
    this.view = view;
    this.density = view.getResources().getDisplayMetrics().density;
    this.config = config;
    this.sink = sink;
    this.scroller = new OverScroller(view.getContext());
  }

  /**
   * One event of a gesture. True once it scrolls the page, so its lift is no tap: past the touch
   * slop, with a second finger down, or when it went down on a page still flinging.
   */
  boolean touch(MotionEvent event) {
    int action = event.getActionMasked();
    if (action == MotionEvent.ACTION_DOWN) {
      downX = lastX = event.getX();
      downY = lastY = event.getY();
      dragging = !scroller.isFinished();
      stop();
      if (velocity != null) velocity.recycle();
      velocity = VelocityTracker.obtain();
    }
    if (velocity != null) velocity.addMovement(event);
    switch (action) {
      case MotionEvent.ACTION_MOVE:
        if (Math.hypot(event.getX() - downX, event.getY() - downY) > config.getScaledTouchSlop()) {
          dragging = true;
        }
        if (dragging) {
          by(lastX - event.getX(), lastY - event.getY());
          lastX = event.getX();
          lastY = event.getY();
        }
        break;
      case MotionEvent.ACTION_POINTER_DOWN:
        dragging = true;
        break;
      case MotionEvent.ACTION_POINTER_UP:
        // The finger that goes on is followed from where it is, not from the lifted one's place.
        int on = event.getActionIndex() == 0 ? 1 : 0;
        lastX = event.getX(on);
        lastY = event.getY(on);
        break;
      case MotionEvent.ACTION_UP:
        if (dragging) fling();
        break;
      case MotionEvent.ACTION_CANCEL:
        dragging = false;
        break;
      default:
        break;
    }
    return dragging;
  }

  /** A mouse's wheel or a touchpad's scroll; false for any other event. */
  boolean wheel(MotionEvent event) {
    if (event.getActionMasked() != MotionEvent.ACTION_SCROLL) return false;
    stop();
    downX = event.getX();
    downY = event.getY();
    by(
        event.getAxisValue(MotionEvent.AXIS_HSCROLL) * config.getScaledHorizontalScrollFactor(),
        -event.getAxisValue(MotionEvent.AXIS_VSCROLL) * config.getScaledVerticalScrollFactor());
    return true;
  }

  private void fling() {
    if (velocity == null) return;
    velocity.computeCurrentVelocity(1000, config.getScaledMaximumFlingVelocity());
    int vx = Math.round(-velocity.getXVelocity());
    int vy = Math.round(-velocity.getYVelocity());
    velocity.recycle();
    velocity = null;
    if (Math.hypot(vx, vy) < config.getScaledMinimumFlingVelocity()) return;
    flungX = flungY = 0;
    // The page knows where it ends, and takes no more there.
    scroller.fling(0, 0, vx, vy, -FAR, FAR, -FAR, FAR);
    view.postOnAnimation(step);
  }

  private void step() {
    if (!view.isAttachedToWindow() || !scroller.computeScrollOffset()) return;
    by(scroller.getCurrX() - flungX, scroller.getCurrY() - flungY);
    flungX = scroller.getCurrX();
    flungY = scroller.getCurrY();
    view.postOnAnimation(step);
  }

  private void stop() {
    scroller.forceFinished(true);
    view.removeCallbacks(step);
  }

  private void by(float dx, float dy) {
    if (dx == 0 && dy == 0) return;
    sink.scroll(downX / density, downY / density, dx / density, dy / density);
  }

  private static final int FAR = 1_000_000;
}
