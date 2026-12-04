package ee.schimke.composeai.cli.simulator.desktop

import java.awt.event.InputEvent
import java.awt.event.KeyEvent

/**
 * How a desktop window onto AI glasses' display takes the keyboard and the wheel, as the
 * simulator's own glasses window does (`GlassesTouchpad`): the glasses have a touchpad, not a
 * screen to scroll, so the arrows and the wheel stroke it and Enter or Space taps it.
 */
internal object GlassesInput {
  /** The AI glasses emulator's projected display, in dp: what a Glimmer app lays out for. */
  const val WIDTH_DP = 450
  const val HEIGHT_DP = 394

  /** The shortest time between two touchpad strokes the wheel sends. */
  const val STROKE_MS = 150L

  /** The touchpad gesture an unmodified key plays, or null for a key that is not one. */
  fun gestureForKey(keyCode: Int, modifiersEx: Int): String? {
    val modifiers =
      InputEvent.SHIFT_DOWN_MASK or
        InputEvent.CTRL_DOWN_MASK or
        InputEvent.ALT_DOWN_MASK or
        InputEvent.META_DOWN_MASK
    if (modifiersEx and modifiers != 0) return null
    return when (keyCode) {
      KeyEvent.VK_RIGHT -> "swipe_forward"
      KeyEvent.VK_LEFT -> "swipe_backward"
      KeyEvent.VK_UP -> "swipe_up"
      KeyEvent.VK_DOWN -> "swipe_down"
      KeyEvent.VK_ENTER,
      KeyEvent.VK_SPACE -> "tap"
      else -> null
    }
  }

  /** The stroke a wheel turn of [rotation] notches plays: down is forward. */
  fun gestureForWheel(rotation: Int): String? =
    when {
      rotation > 0 -> "swipe_forward"
      rotation < 0 -> "swipe_backward"
      else -> null
    }

  /**
   * The glasses' display at launch: the emulator's projected display (`small`, `land`, `night`,
   * `dpad`), at the screen's density so it draws one device pixel per screen pixel.
   */
  fun qualifiers(scale: Double): String =
    "w${WIDTH_DP}dp-h${HEIGHT_DP}dp-small-land-night-" +
      "${DesktopLaunch.densityQualifier(DesktopLaunch.dpi(scale))}-finger-dpad"

  /** Lets a stroke through at most once every [STROKE_MS], so a trackpad's flood does not queue. */
  class Throttle(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private var last = Long.MIN_VALUE / 2

    @Synchronized
    fun pass(): Boolean {
      val now = clock()
      if (now - last < STROKE_MS) return false
      last = now
      return true
    }
  }
}
