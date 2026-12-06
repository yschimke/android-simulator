package ee.schimke.composeai.cli.simulator.desktop

import java.awt.Rectangle
import java.awt.Window
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import kotlin.math.abs

/**
 * Keeps a tool window ([dialog]: Controls, Logcat) with the device's window ([owner]): moving the
 * owner moves it by as much, and while it sits against the owner's right or bottom edge (where it
 * first opens, [GAP] away) it stays against that edge as the owner is resized or rotated. Moved
 * elsewhere by hand, it only follows the owner's moves. Call on the event thread.
 */
internal fun dockTo(owner: Window, dialog: Window) {
  var last = Rectangle(owner.bounds)
  owner.addComponentListener(
    object : ComponentAdapter() {
      override fun componentMoved(e: ComponentEvent) = follow()

      override fun componentResized(e: ComponentEvent) = follow()

      private fun follow() {
        val was = last
        val now = Rectangle(owner.bounds)
        last = now
        if (!dialog.isVisible || was == now) return
        var x = dialog.x + (now.x - was.x)
        var y = dialog.y + (now.y - was.y)
        if (abs(dialog.x - (was.x + was.width + GAP)) <= SNAP) x = now.x + now.width + GAP
        if (abs(dialog.y - (was.y + was.height + GAP)) <= SNAP) y = now.y + now.height + GAP
        dialog.setLocation(x, y)
      }
    },
  )
}

/** The space between the device's window and a tool window docked to it. */
internal const val GAP = 8

/** How near an edge, in points, a tool window counts as against it. */
private const val SNAP = 4
