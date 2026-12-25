package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Rect;
import android.os.Bundle;
import android.view.DisplayCutout;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowInsetsState;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.Robolectric;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowLooper;

/**
 * The emulator's cutout overlays as {@link DisplayCutouts} builds them, and an app's window
 * getting one in its insets ({@link SimulatorShadowInsetsState}) with a status bar as tall as it.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35, qualifiers = "w411dp-h914dp-420dpi", shadows = SimulatorShadowInsetsState.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class DisplayCutoutsTest {

  /** A 1080 x 2400 display at 420 dpi, as the emulator's Pixel. */
  private static final int WIDTH = 1080;

  private static final int HEIGHT = 2400;

  private static final float DENSITY = 2.625f;

  @AfterEach
  public void noCutout() {
    DisplayCutouts.set(DisplayCutouts.Shape.NONE);
  }

  @Test
  public void namesTakeTheOverlaysToo() {
    assertEquals(DisplayCutouts.Shape.PUNCH_HOLE, DisplayCutouts.Shape.of("hole"));
    assertEquals(DisplayCutouts.Shape.PUNCH_HOLE, DisplayCutouts.Shape.of("punch-hole"));
    assertEquals(
        DisplayCutouts.Shape.TALL,
        DisplayCutouts.Shape.of("com.android.internal.display.cutout.emulation.tall"));
    assertEquals(DisplayCutouts.Shape.NONE, DisplayCutouts.Shape.of("none"));
  }

  @Test
  public void tallIsANotchAtTheTopCentre() {
    DisplayCutout cutout = cutout(DisplayCutouts.Shape.TALL, 0);
    List<Rect> rects = cutout.getBoundingRects();
    assertEquals(1, rects.size());
    Rect notch = rects.get(0);
    assertEquals(0, notch.top);
    // 96dp wide, 48dp deep, centred.
    assertEquals(Math.round(48 * DENSITY), notch.bottom, 1);
    assertEquals(WIDTH / 2f, notch.exactCenterX(), 2);
    assertEquals(Math.round(96 * DENSITY), notch.width(), 2);
    assertEquals(notch.bottom, cutout.getSafeInsetTop());
    assertEquals(0, cutout.getSafeInsetBottom());
    assertNotNull(cutout.getCutoutPath());
    assertFalse(cutout.getCutoutPath().isEmpty());
  }

  @Test
  public void eachShapeSitsWhereTheOverlayPutsIt() {
    Rect hole = cutout(DisplayCutouts.Shape.PUNCH_HOLE, 0).getBoundingRects().get(0);
    assertTrue("near the left: " + hole, hole.right < WIDTH / 3);
    Rect corner = cutout(DisplayCutouts.Shape.CORNER, 0).getBoundingRects().get(0);
    assertEquals(WIDTH, corner.right, 1);
    DisplayCutout dbl = cutout(DisplayCutouts.Shape.DOUBLE, 0);
    assertEquals(2, dbl.getBoundingRects().size());
    assertTrue(dbl.getSafeInsetTop() > 0);
    assertTrue(dbl.getSafeInsetBottom() > 0);
    DisplayCutout waterfall = cutout(DisplayCutouts.Shape.WATERFALL, 0);
    assertEquals(Math.round(20 * DENSITY), waterfall.getWaterfallInsets().left);
    assertEquals(Math.round(20 * DENSITY), waterfall.getWaterfallInsets().right);
    assertEquals(0, waterfall.getWaterfallInsets().top);
  }

  @Test
  public void turnsWithTheDisplay() {
    // A quarter turn: the top of the natural display is now the left edge.
    DisplayCutout turned = cutout(DisplayCutouts.Shape.TALL, 1);
    assertEquals(0, turned.getSafeInsetTop());
    assertEquals(Math.round(48 * DENSITY), turned.getSafeInsetLeft(), 1);
  }

  @Test
  public void anEdgeToEdgeWindowGetsTheCutoutInItsInsets() {
    SystemBars.robolectricStatusBar();
    DisplayCutouts.set(DisplayCutouts.Shape.TALL);
    Activity activity = Robolectric.buildActivity(EdgeToEdge.class).setup().get();
    ShadowLooper.idleMainLooper();
    WindowInsets insets = activity.getWindow().getDecorView().getRootWindowInsets();
    assertNotNull(insets);
    DisplayCutout cutout = insets.getDisplayCutout();
    assertNotNull("the window's insets carry the cutout", cutout);
    int depth = Math.round(48 * DENSITY);
    assertEquals(depth, cutout.getSafeInsetTop(), 1);
    Insets type = insets.getInsets(WindowInsets.Type.displayCutout());
    assertEquals(depth, type.top, 1);
    // The status bar is at least as tall as the cutout: the overlay's 48dp.
    assertEquals(depth, insets.getInsets(WindowInsets.Type.statusBars()).top, 1);
  }

  @Test
  @Config(sdk = 33)
  public void onApi33TheCutoutsInsetsComeFromItsFixedSourceTypes() {
    SystemBars.robolectricStatusBar();
    DisplayCutouts.set(DisplayCutouts.Shape.TALL);
    Activity activity = Robolectric.buildActivity(EdgeToEdge.class).setup().get();
    ShadowLooper.idleMainLooper();
    WindowInsets insets = activity.getWindow().getDecorView().getRootWindowInsets();
    int depth = Math.round(48 * DENSITY);
    assertNotNull(insets.getDisplayCutout());
    assertEquals(depth, insets.getInsets(WindowInsets.Type.displayCutout()).top, 1);
  }

  @Test
  public void takingTheCutoutAwayTakesItFromTheInsets() {
    SystemBars.robolectricStatusBar();
    DisplayCutouts.set(DisplayCutouts.Shape.CORNER);
    Activity activity = Robolectric.buildActivity(EdgeToEdge.class).setup().get();
    ShadowLooper.idleMainLooper();
    View decor = activity.getWindow().getDecorView();
    assertNotNull(decor.getRootWindowInsets().getDisplayCutout());

    DisplayCutouts.set(DisplayCutouts.Shape.NONE);
    DisplayCutouts.relayout();
    ShadowLooper.idleMainLooper();

    WindowInsets insets = decor.getRootWindowInsets();
    assertNull(insets.getDisplayCutout());
    assertEquals(Insets.NONE, insets.getInsets(WindowInsets.Type.displayCutout()));
    assertEquals(Math.round(24 * DENSITY), insets.getInsets(WindowInsets.Type.statusBars()).top, 1);
  }

  @Test
  public void api35EnforcesEdgeToEdgeSoAPlainActivitySeesTheCutout() {
    SystemBars.robolectricStatusBar();
    DisplayCutouts.set(DisplayCutouts.Shape.TALL);
    Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
    activity.setContentView(new View(activity));
    ShadowLooper.idleMainLooper();
    WindowInsets insets = activity.getWindow().getDecorView().getRootWindowInsets();
    assertEquals(
        Math.round(48 * DENSITY), insets.getInsets(WindowInsets.Type.displayCutout()).top, 1);
  }

  @Test
  @Config(sdk = 34)
  public void beforeApi35ADecorThatFitsTheBarsKeepsContentBelowTheCutout() {
    SystemBars.robolectricStatusBar();
    DisplayCutouts.set(DisplayCutouts.Shape.TALL);
    Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
    View content = new View(activity);
    activity.setContentView(content);
    ShadowLooper.idleMainLooper();
    int[] xy = new int[2];
    content.getLocationOnScreen(xy);
    // The status bar is the overlay's 48dp, the notch's depth, and the content starts under it.
    assertTrue("content at " + xy[1], xy[1] >= Math.round(48 * DENSITY) - 1);
  }

  @Test
  public void withoutACutoutTheInsetsHaveNone() {
    SystemBars.robolectricStatusBar();
    Activity activity = Robolectric.buildActivity(EdgeToEdge.class).setup().get();
    ShadowLooper.idleMainLooper();
    WindowInsets insets = activity.getWindow().getDecorView().getRootWindowInsets();
    assertNull(insets.getDisplayCutout());
    assertEquals(Math.round(24 * DENSITY), insets.getInsets(WindowInsets.Type.statusBars()).top, 1);
  }

  @Test
  public void aCaptureDrawsTheCutoutBlack() {
    DisplayCutouts.set(DisplayCutouts.Shape.TALL);
    Robolectric.buildActivity(EdgeToEdge.class).setup();
    ShadowLooper.idleMainLooper();
    android.util.DisplayMetrics metrics =
        org.robolectric.RuntimeEnvironment.getApplication().getResources().getDisplayMetrics();
    int width = metrics.widthPixels;
    int height = metrics.heightPixels;
    Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
    bitmap.eraseColor(Color.WHITE);
    DisplayCutouts.draw(new Canvas(bitmap), width, height);
    int notchMiddle = Math.round(24 * DENSITY);
    assertEquals(Color.BLACK, bitmap.getPixel(width / 2, notchMiddle));
    assertEquals(Color.WHITE, bitmap.getPixel(10, notchMiddle));
    assertEquals(Color.WHITE, bitmap.getPixel(width / 2, height / 2));
  }

  @Test
  public void aCutoutChosenAtLaunchIsTheDisplaysFromTheStart() {
    DisplayCutouts.set(DisplayCutouts.Shape.TALL);
    android.app.Application app = org.robolectric.RuntimeEnvironment.getApplication();
    new DeviceDisplay(app, new Navigator(app, Protocol.create()));
    android.view.Display display =
        app.getSystemService(android.hardware.display.DisplayManager.class)
            .getDisplay(android.view.Display.DEFAULT_DISPLAY);
    DisplayCutout cutout = display.getCutout();
    assertNotNull("Display.getCutout() before any change", cutout);
    assertEquals(Math.round(48 * DENSITY), cutout.getSafeInsetTop(), 1);
  }

  @Test
  public void aWindowOnAnotherDisplayGetsNoCutout() {
    SystemBars.robolectricStatusBar();
    DisplayCutouts.set(DisplayCutouts.Shape.TALL);
    android.app.Application app = org.robolectric.RuntimeEnvironment.getApplication();
    // As big as the default display, so its window's frame alone cannot tell them apart.
    int id = org.robolectric.shadows.ShadowDisplayManager.addDisplay("w411dp-h914dp-420dpi");
    android.view.Display other =
        app.getSystemService(android.hardware.display.DisplayManager.class).getDisplay(id);
    android.content.Context context = app.createDisplayContext(other);
    android.view.WindowManager.LayoutParams params =
        new android.view.WindowManager.LayoutParams(
            android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY);
    params.layoutInDisplayCutoutMode =
        android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
    params.setFitInsetsTypes(0);
    View view = new FrameLayout(context);
    context.getSystemService(android.view.WindowManager.class).addView(view, params);
    ShadowLooper.idleMainLooper();
    WindowInsets insets = view.getRootWindowInsets();
    assertNotNull(insets);
    assertNull(insets.getDisplayCutout());
    assertEquals(Insets.NONE, insets.getInsets(WindowInsets.Type.displayCutout()));
  }

  @Test
  public void aDefaultModeWindowReachesOnlyACutoutInsideABar() {
    int bar = Math.round(48 * DENSITY);
    int nav = Math.round(24 * DENSITY);
    // Upright: the tall notch is inside the status bar.
    DisplayCutout upright = cutout(DisplayCutouts.Shape.TALL, 0);
    assertTrue(FindingWatch.inABar(upright.getBoundingRects().get(0), HEIGHT, bar, nav));
    // Turned: the notch is at the side, where a device keeps the window clear of it.
    DisplayCutout turned = cutout(DisplayCutouts.Shape.TALL, 1);
    int barLandscape = Math.round(24 * DENSITY);
    assertFalse(FindingWatch.inABar(turned.getBoundingRects().get(0), WIDTH, barLandscape, nav));
    // A waterfall's edges run the display's height: not in a bar either.
    for (Rect edge : cutout(DisplayCutouts.Shape.WATERFALL, 0).getBoundingRects()) {
      if (edge.isEmpty()) continue;
      assertFalse(edge.toString(), FindingWatch.inABar(edge, HEIGHT, bar, nav));
    }
  }

  @Test
  public void aDialogKeepsItsOwnCutoutModeUnderEdgeToEdge() {
    int never = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER;
    int dflt = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT;
    int shortEdges =
        android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
    // Enforced, an activity's window is ALWAYS whatever it asks for.
    assertEquals(FindingWatch.REACH_ALL, FindingWatch.cutoutReach(never, true, false));
    assertEquals(FindingWatch.REACH_ALL, FindingWatch.cutoutReach(dflt, true, false));
    // A dialog is not made edge to edge: DEFAULT keeps it clear of the cutout altogether.
    assertEquals(FindingWatch.REACH_NONE, FindingWatch.cutoutReach(dflt, true, true));
    assertEquals(FindingWatch.REACH_NONE, FindingWatch.cutoutReach(never, true, true));
    assertEquals(FindingWatch.REACH_ALL, FindingWatch.cutoutReach(shortEdges, true, true));
    // Not enforced: DEFAULT reaches only a cutout in a bar, NEVER none.
    assertEquals(FindingWatch.REACH_BARS, FindingWatch.cutoutReach(dflt, false, false));
    assertEquals(FindingWatch.REACH_NONE, FindingWatch.cutoutReach(never, false, false));
    assertEquals(FindingWatch.REACH_NONE, FindingWatch.cutoutReach(dflt, false, true));
  }

  @Test
  public void underEdgeToEdgeADialogIsKeptClearOfTheCutoutAndItsActivityIsNot() {
    // An app targeting API 35, on API 35: edge to edge is enforced.
    android.content.pm.ApplicationInfo info =
        org.robolectric.RuntimeEnvironment.getApplication().getApplicationInfo();
    int target = info.targetSdkVersion;
    info.targetSdkVersion = 35;
    try {
      dialogAndActivityUnderTheNotch();
    } finally {
      info.targetSdkVersion = target;
    }
  }

  private void dialogAndActivityUnderTheNotch() {
    DisplayCutouts.set(DisplayCutouts.Shape.TALL);
    Activity activity = Robolectric.buildActivity(EdgeToEdge.class).setup().get();
    android.app.Dialog dialog = new android.app.AlertDialog.Builder(activity)
        .setTitle("Delete?")
        .setPositiveButton("Delete", null)
        .show();
    org.robolectric.shadows.ShadowLooper.idleMainLooper();
    View dialogDecor = dialog.getWindow().getDecorView();
    FindingScan.Screen screen = new FindingScan.Screen(WIDTH, HEIGHT, DENSITY);
    // The activity is edge to edge: all of the notch. The dialog, DEFAULT and floating: none.
    assertFalse(FindingWatch.cutoutsOf(activity.getWindow().getDecorView(), screen).isEmpty());
    assertTrue(FindingWatch.cutoutsOf(dialogDecor, screen).isEmpty());
  }

  @Test
  public void aCutoutGivenWithASizeIsAppliedToo() throws Exception {
    android.app.Application app = org.robolectric.RuntimeEnvironment.getApplication();
    DeviceDisplay display = new DeviceDisplay(app, new Navigator(app, Protocol.create()));
    // The size is Device's (null: not answered here), but the cutout is set first.
    assertNull(
        display.command(
            "display", new org.json.JSONObject().put("size", "1080x2400").put("cutout", "tall")));
    assertEquals(DisplayCutouts.Shape.TALL, DisplayCutouts.current());
  }

  private static DisplayCutout cutout(DisplayCutouts.Shape shape, int rotation) {
    boolean turned = rotation % 2 == 1;
    DisplayCutout cutout =
        DisplayCutouts.cutout(
            shape, turned ? HEIGHT : WIDTH, turned ? WIDTH : HEIGHT, DENSITY, rotation);
    assertNotNull(shape + " builds", cutout);
    return cutout;
  }

  /** Laid out behind the system bars, as {@code enableEdgeToEdge()} has it. */
  public static class EdgeToEdge extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
      super.onCreate(savedInstanceState);
      getWindow().setDecorFitsSystemWindows(false);
      getWindow().getAttributes().layoutInDisplayCutoutMode =
          android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
      FrameLayout root = new FrameLayout(this);
      root.addView(new View(this));
      setContentView(root);
    }
  }
}
