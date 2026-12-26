package ee.schimke.composeai.simulator

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Insets
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.view.Display
import android.view.DisplayCutout
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.widget.FrameLayout
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.aroundEachTest
import de.infix.testBalloon.integration.robolectric.RobolectricTestSuiteContent
import ee.schimke.composeai.simulator.DisplayCutouts.Shape
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.json.JSONObject
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode
import org.robolectric.config.ConfigurationRegistry
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.shadows.ShadowLooper

/** A 1080 x 2400 display at 420 dpi, as the emulator's Pixel. */
private const val WIDTH = 1080
private const val HEIGHT = 2400
private const val DENSITY = 2.625f

private fun dp(value: Int): Int = (value * DENSITY).roundToInt()

private fun assertNear(expected: Number, actual: Number, delta: Int = 1, message: String? = null) =
  assertEquals(expected.toFloat(), actual.toFloat(), delta.toFloat(), message)

private val noCutoutAfterwards = TestConfig.aroundEachTest { action ->
  try {
    action()
  } finally {
    DisplayCutouts.set(Shape.NONE)
  }
}

private fun cutout(shape: Shape, rotation: Int = 0): DisplayCutout {
  val turned = rotation % 2 == 1
  return assertNotNull(
    DisplayCutouts.cutout(
      shape,
      if (turned) HEIGHT else WIDTH,
      if (turned) WIDTH else HEIGHT,
      DENSITY,
      rotation,
    ),
    "$shape builds",
  )
}

private inline fun <reified A : Activity> launch(): A =
  Robolectric.buildActivity(A::class.java).setup().get().also { ShadowLooper.idleMainLooper() }

private val Activity.insets: WindowInsets
  get() = assertNotNull(window.decorView.rootWindowInsets)

/** Laid out behind the system bars, as `enableEdgeToEdge()` has it. */
class EdgeToEdge : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    window.setDecorFitsSystemWindows(false)
    window.attributes.layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    setContentView(FrameLayout(this).apply { addView(View(context)) })
  }
}

internal class DisplayCutoutsTests :
  RobolectricTestSuiteContent({
    testSuite("the shapes", testConfig = noCutoutAfterwards) {
      for ((name, shape) in
        listOf(
          "hole" to Shape.PUNCH_HOLE,
          "punch-hole" to Shape.PUNCH_HOLE,
          "com.android.internal.display.cutout.emulation.tall" to Shape.TALL,
          "none" to Shape.NONE,
        )) {
        test("$name names $shape") { assertEquals(shape, Shape.of(name)) }
      }

      test("tall is a notch at the top centre") {
        val cutout = cutout(Shape.TALL)
        val notch = cutout.boundingRects.single()
        assertEquals(0, notch.top)
        // 96dp wide, 48dp deep, centred.
        assertNear(dp(48), notch.bottom)
        assertNear(WIDTH / 2f, notch.exactCenterX(), 2)
        assertNear(dp(96), notch.width(), 2)
        assertEquals(notch.bottom, cutout.safeInsetTop)
        assertEquals(0, cutout.safeInsetBottom)
        assertFalse(assertNotNull(cutout.cutoutPath).isEmpty)
      }

      test("a punch hole is near the left") {
        val hole = cutout(Shape.PUNCH_HOLE).boundingRects[0]
        assertTrue(hole.right < WIDTH / 3, "$hole")
      }

      test("a corner cutout reaches the right edge") {
        assertNear(WIDTH, cutout(Shape.CORNER).boundingRects[0].right)
      }

      test("a double cutout is at the top and the bottom") {
        val double = cutout(Shape.DOUBLE)
        assertEquals(2, double.boundingRects.size)
        assertTrue(double.safeInsetTop > 0)
        assertTrue(double.safeInsetBottom > 0)
      }

      test("a waterfall is down both sides") {
        val insets = cutout(Shape.WATERFALL).waterfallInsets
        assertEquals(dp(20), insets.left)
        assertEquals(dp(20), insets.right)
        assertEquals(0, insets.top)
      }

      test("turn with the display") {
        // A quarter turn: the top of the natural display is now the left edge.
        val turned = cutout(Shape.TALL, 1)
        assertEquals(0, turned.safeInsetTop)
        assertNear(dp(48), turned.safeInsetLeft)
      }
    }

    testSuite("a window's insets", testConfig = noCutoutAfterwards) {
      test("carry the cutout when it is edge to edge") {
        SystemBars.robolectricStatusBar()
        DisplayCutouts.set(Shape.TALL)
        val insets = launch<EdgeToEdge>().insets
        val cutout = assertNotNull(insets.displayCutout, "the window's insets carry the cutout")
        assertNear(dp(48), cutout.safeInsetTop)
        assertNear(dp(48), insets.getInsets(WindowInsets.Type.displayCutout()).top)
        // The status bar is at least as tall as the cutout: the overlay's 48dp.
        assertNear(dp(48), insets.getInsets(WindowInsets.Type.statusBars()).top)
      }

      test("lose the cutout when it is taken away") {
        SystemBars.robolectricStatusBar()
        DisplayCutouts.set(Shape.CORNER)
        val activity = launch<EdgeToEdge>()
        assertNotNull(activity.insets.displayCutout)

        DisplayCutouts.set(Shape.NONE)
        DisplayCutouts.relayout()
        ShadowLooper.idleMainLooper()

        assertNull(activity.insets.displayCutout)
        assertEquals(Insets.NONE, activity.insets.getInsets(WindowInsets.Type.displayCutout()))
        assertNear(dp(24), activity.insets.getInsets(WindowInsets.Type.statusBars()).top)
      }

      test("carry it for a plain activity, which API 35 makes edge to edge") {
        SystemBars.robolectricStatusBar()
        DisplayCutouts.set(Shape.TALL)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setContentView(View(activity))
        ShadowLooper.idleMainLooper()
        assertNear(dp(48), activity.insets.getInsets(WindowInsets.Type.displayCutout()).top)
      }

      test("have none without a cutout") {
        SystemBars.robolectricStatusBar()
        val insets = launch<EdgeToEdge>().insets
        assertNull(insets.displayCutout)
        assertNear(dp(24), insets.getInsets(WindowInsets.Type.statusBars()).top)
      }

      test("have none on another display") {
        SystemBars.robolectricStatusBar()
        DisplayCutouts.set(Shape.TALL)
        val app: Application = RuntimeEnvironment.getApplication()
        // As big as the default display, so its window's frame alone cannot tell them apart.
        val id = ShadowDisplayManager.addDisplay("w411dp-h914dp-420dpi")
        val other = app.getSystemService(DisplayManager::class.java).getDisplay(id)
        val context = app.createDisplayContext(other)
        val params = LayoutParams(LayoutParams.TYPE_APPLICATION_OVERLAY)
        params.layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        params.fitInsetsTypes = 0
        val view = FrameLayout(context)
        context.getSystemService(WindowManager::class.java).addView(view, params)
        ShadowLooper.idleMainLooper()
        val insets = assertNotNull(view.rootWindowInsets)
        assertNull(insets.displayCutout)
        assertEquals(Insets.NONE, insets.getInsets(WindowInsets.Type.displayCutout()))
      }
    }

    testSuite("the display", testConfig = noCutoutAfterwards) {
      test("draws the cutout black in a capture") {
        assertEquals(
          GraphicsMode.Mode.NATIVE,
          ConfigurationRegistry.get(GraphicsMode.Mode::class.java),
        )
        DisplayCutouts.set(Shape.TALL)
        launch<EdgeToEdge>()
        val metrics = RuntimeEnvironment.getApplication().resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        DisplayCutouts.draw(Canvas(bitmap), width, height)
        assertEquals(Color.BLACK, bitmap.getPixel(width / 2, dp(24)))
        assertEquals(Color.WHITE, bitmap.getPixel(10, dp(24)))
        assertEquals(Color.WHITE, bitmap.getPixel(width / 2, height / 2))
      }

      test("has a cutout chosen at launch from the start") {
        DisplayCutouts.set(Shape.TALL)
        val app = RuntimeEnvironment.getApplication()
        DeviceDisplay(app, Navigator(app, Protocol.create()))
        val display =
          app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val cutout = assertNotNull(display.cutout, "Display.getCutout() before any change")
        assertNear(dp(48), cutout.safeInsetTop)
      }

      test("takes a cutout sent with a size") {
        val app = RuntimeEnvironment.getApplication()
        val display = DeviceDisplay(app, Navigator(app, Protocol.create()))
        // The size is Device's (null: not answered here), but the cutout is set first.
        assertNull(
          display.command("display", JSONObject().put("size", "1080x2400").put("cutout", "tall")),
        )
        assertEquals(Shape.TALL, DisplayCutouts.current())
      }
    }

    testSuite("how far a window reaches", testConfig = noCutoutAfterwards) {
      test("a default mode window reaches only a cutout inside a bar") {
        val bar = dp(48)
        val nav = dp(24)
        // Upright: the tall notch is inside the status bar.
        assertTrue(FindingWatch.inABar(cutout(Shape.TALL).boundingRects[0], HEIGHT, bar, nav))
        // Turned: the notch is at the side, where a device keeps the window clear of it.
        assertFalse(FindingWatch.inABar(cutout(Shape.TALL, 1).boundingRects[0], WIDTH, dp(24), nav))
        // A waterfall's edges run the display's height: not in a bar either.
        for (edge in cutout(Shape.WATERFALL).boundingRects) {
          if (!edge.isEmpty) assertFalse(FindingWatch.inABar(edge, HEIGHT, bar, nav), "$edge")
        }
      }

      val never = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
      val default = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
      val shortEdges = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
      val modes = mapOf(never to "NEVER", default to "DEFAULT", shortEdges to "SHORT_EDGES")
      for (case in
        listOf(
          // Enforced, an activity's window is ALWAYS whatever it asks for.
          Reach(never, enforced = true, dialog = false, FindingWatch.REACH_ALL),
          Reach(default, enforced = true, dialog = false, FindingWatch.REACH_ALL),
          // A dialog is not made edge to edge: DEFAULT keeps it clear of the cutout altogether.
          Reach(default, enforced = true, dialog = true, FindingWatch.REACH_NONE),
          Reach(never, enforced = true, dialog = true, FindingWatch.REACH_NONE),
          Reach(shortEdges, enforced = true, dialog = true, FindingWatch.REACH_ALL),
          // Not enforced: DEFAULT reaches only a cutout in a bar, NEVER none.
          Reach(default, enforced = false, dialog = false, FindingWatch.REACH_BARS),
          Reach(never, enforced = false, dialog = false, FindingWatch.REACH_NONE),
          Reach(default, enforced = false, dialog = true, FindingWatch.REACH_NONE),
        )) {
        val window = if (case.dialog) "a dialog" else "an activity"
        val edge = if (case.enforced) "with" else "without"
        test("$window in ${modes[case.mode]} $edge edge to edge enforced") {
          assertEquals(
            case.reach,
            FindingWatch.cutoutReach(case.mode, case.enforced, case.dialog),
          )
        }
      }

      test("a dialog is kept clear of the cutout and its activity is not") {
        // An app targeting API 35, on API 35: edge to edge is enforced.
        val info = RuntimeEnvironment.getApplication().applicationInfo
        val target = info.targetSdkVersion
        info.targetSdkVersion = 35
        try {
          DisplayCutouts.set(Shape.TALL)
          val activity = Robolectric.buildActivity(EdgeToEdge::class.java).setup().get()
          val dialog =
            AlertDialog.Builder(activity)
              .setTitle("Delete?")
              .setPositiveButton("Delete", null)
              .show()
          ShadowLooper.idleMainLooper()
          val screen = FindingScan.Screen(WIDTH, HEIGHT, DENSITY)
          // The activity is edge to edge: all of the notch. The dialog, DEFAULT and floating: none.
          assertFalse(FindingWatch.cutoutsOf(activity.window.decorView, screen).isEmpty())
          assertTrue(FindingWatch.cutoutsOf(dialog.window!!.decorView, screen).isEmpty())
        } finally {
          info.targetSdkVersion = target
        }
      }
    }
  })

private class Reach(val mode: Int, val enforced: Boolean, val dialog: Boolean, val reach: Int)

internal class CutoutFixedSourceTypesTests :
  RobolectricTestSuiteContent({
    test("the cutout's insets come from its fixed source types", noCutoutAfterwards) {
      SystemBars.robolectricStatusBar()
      DisplayCutouts.set(Shape.TALL)
      val insets = launch<EdgeToEdge>().insets
      assertNotNull(insets.displayCutout)
      assertNear(dp(48), insets.getInsets(WindowInsets.Type.displayCutout()).top)
    }
  })

internal class CutoutBeforeEdgeToEdgeTests :
  RobolectricTestSuiteContent({
    test("a decor that fits the bars keeps content below the cutout", noCutoutAfterwards) {
      SystemBars.robolectricStatusBar()
      DisplayCutouts.set(Shape.TALL)
      val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
      val content = View(activity)
      activity.setContentView(content)
      ShadowLooper.idleMainLooper()
      val xy = IntArray(2)
      content.getLocationOnScreen(xy)
      // The status bar is the overlay's 48dp, the notch's depth, and the content starts under it.
      assertTrue(xy[1] >= dp(48) - 1, "content at ${xy[1]}")
    }
  })
