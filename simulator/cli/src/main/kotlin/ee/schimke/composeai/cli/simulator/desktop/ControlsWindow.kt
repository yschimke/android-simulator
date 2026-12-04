package ee.schimke.composeai.cli.simulator.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.awt.ComposePanel
import ee.schimke.composeai.rcplayer.runtime.RcNamedValue
import ee.schimke.composeai.simulator.controls.ControlPanelDocument
import ee.schimke.composeai.simulator.controls.NativeControlPanelDocument
import ee.schimke.composeai.simulator.controls.player.NativePanelPlayer
import ee.schimke.composeai.simulator.controls.player.setNativeValues
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Frame
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JDialog
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.SwingUtilities
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * The simulator's control panels (`controls`: Health Services' steps and heart rate, the device's
 * location, a plugin's own) in a tool window beside the device's, each one a Remote Compose
 * document played by rc-players' CMP player ([RcComposePlayer] in a Swing [ComposePanel]).
 *
 * A panel's document draws the whole panel, header included: its plugin's own
 * (`ControlPanel.document()`, captured at the plugin's build and fetched once through [document])
 * or, by default, the one [NativeControlPanelDocument] writes from its controls, played by
 * [NativePanelPlayer]. Panels come from the `controls` command and its events, as JSON ([update]),
 * whose values become the document's named values; the document reports an edit as a host action,
 * which is sent back through [set] as `controls` `set`.
 *
 * The window shows itself the first time a panel becomes active (the app registered a Health
 * Services callback, asked for location…), unless the person has closed it; View › Controls shows
 * and hides it.
 */
internal class ControlsWindow(
  private val owner: Frame,
  private val set: (panel: String, key: String, value: JsonPrimitive) -> Unit,
  /** A panel's own document, or null for the generated one. Blocks: never on the EDT. */
  private val document: (panel: String) -> ByteArray? = { null },
) {
  private val dialog = JDialog(owner, "Controls", false)
  private val list = JPanel()
  private val showIdle = javax.swing.JCheckBox()
  private val panels = LinkedHashMap<String, PanelView>()
  /** The person closed the window: a panel becoming active no longer opens it. */
  @Volatile private var dismissed = false
  private var placed = false

  init {
    list.layout = BoxLayout(list, BoxLayout.Y_AXIS)
    list.border = BorderFactory.createEmptyBorder(8, 8, 8, 8)
    val scroll = JScrollPane(list)
    scroll.border = null
    // Swing scrolls a pixel a notch by default: a panel is hundreds tall.
    scroll.verticalScrollBar.unitIncrement = 24
    dialog.contentPane.add(scroll, BorderLayout.CENTER)
    // Panels the app is not using are hidden until the person asks for them.
    showIdle.border = BorderFactory.createEmptyBorder(6, 8, 0, 8)
    showIdle.addActionListener { relayout() }
    dialog.contentPane.add(showIdle, BorderLayout.NORTH)
    dialog.defaultCloseOperation = javax.swing.WindowConstants.HIDE_ON_CLOSE
    dialog.addWindowListener(
      object : WindowAdapter() {
        override fun windowClosing(e: WindowEvent) {
          dismissed = true
        }
      },
    )
  }

  val isEmpty: Boolean
    get() = panels.isEmpty()

  val isVisible: Boolean
    get() = dialog.isVisible

  /** Shows or hides the window, as View › Controls does. */
  fun toggle() = SwingUtilities.invokeLater {
    if (dialog.isVisible) {
      dismissed = true
      dialog.isVisible = false
    } else {
      dismissed = false
      reveal()
    }
  }

  /**
   * A panel as the simulator describes it: `{id, title, order, active, document, controls,
   * values}`.
   */
  fun update(panel: JsonObject) {
    val id = (panel["id"] as? JsonPrimitive)?.contentOrNull ?: return
    SwingUtilities.invokeLater {
      // A panel registered again with other controls (a watch face's slots and options are the
      // face's own) gets a new view, with a document written for them.
      val stale = panels[id]?.takeIf { it.controlsJson != panel["controls"].toString() }
      if (stale != null) panels.remove(id)
      val view =
        panels[id]
          ?: PanelView(id, panel).also {
            panels[id] = it
            relayout()
          }
      val wasActive = view.isActive
      val becameActive = view.update(panel)
      if (view.isActive != wasActive) relayout()
      if (becameActive && !dismissed && !dialog.isVisible) reveal()
    }
  }

  private fun relayout() {
    list.removeAll()
    val idle = panels.values.count { !it.isActive }
    showIdle.text =
      if (idle == 1) "Show 1 panel the app is not using"
      else "Show $idle panels the app is not using"
    showIdle.isVisible = idle > 0
    panels.values
      .filter { it.isActive || showIdle.isSelected }
      .sortedWith(compareBy({ it.order }, { it.id }))
      .forEach {
        list.add(it.root)
        list.add(Box.createVerticalStrut(8))
      }
    list.revalidate()
    list.repaint()
    if (dialog.isVisible) fit()
  }

  /** Packs to the panels shown, but no taller than 720: past that, the list scrolls. */
  private fun fit() {
    dialog.pack()
    dialog.size = Dimension(maxOf(dialog.width, 400), minOf(maxOf(dialog.height, 200), 720))
  }

  private fun reveal() {
    fit()
    if (!placed) {
      // Beside the device's window, on its right.
      dialog.setLocation(owner.x + owner.width + 8, owner.y)
      placed = true
    }
    dialog.isVisible = true
  }

  fun close() = SwingUtilities.invokeLater { dialog.dispose() }

  private inner class PanelView(val id: String, described: JsonObject) {
    val order = (described["order"] as? JsonPrimitive)?.intOrNull ?: 0
    /** The controls this view was written for, as the simulator listed them. */
    val controlsJson: String = described["controls"].toString()
    val root = JPanel(BorderLayout())
    private val controls = NativeControlPanelDocument.controls(described)
    /** The document's named values, as the simulator last reported the panel. */
    private val namedValues: SnapshotStateMap<String, RcNamedValue> = mutableStateMapOf()
    private val bytes = mutableStateOf<ByteArray?>(null)
    private var active: Boolean? = null

    /** Whether the app is using this panel's service, as the simulator last said. */
    val isActive: Boolean
      get() = active == true

    init {
      // The document draws the panel's header (its title and whether it is in use): the window
      // only separates one panel from the next.
      root.border = BorderFactory.createMatteBorder(0, 0, 1, 0, Color.GRAY)
      root.alignmentX = 0f
      setNativeValues(namedValues, controls, described)

      val player = ComposePanel()
      player.preferredSize =
        Dimension(ControlPanelDocument.WIDTH_DP, NativeControlPanelDocument.heightDp(controls))
      player.setContent { Player() }
      root.add(player, BorderLayout.CENTER)

      // Captured (or fetched) off the EDT: either can take a moment, and fetching waits on the
      // simulator's reply.
      val own = (described["document"] as? JsonPrimitive)?.booleanOrNull == true
      Thread(
          {
            val made = runCatching {
              (if (own) document(id) else null) ?: NativeControlPanelDocument.capture(described)
            }
              .onFailure { System.err.println("android-simulator: controls $id: $it") }
              .getOrNull()
            SwingUtilities.invokeLater {
              // A plugin's own document is as tall as it says; the default one, as its controls.
              made?.let(NativeControlPanelDocument::heightDp)?.let {
                player.preferredSize = Dimension(ControlPanelDocument.WIDTH_DP, it)
                root.revalidate()
              }
              bytes.value = made
            }
          },
          "controls-document-$id",
        )
        .apply { isDaemon = true }
        .start()
    }

    @Composable
    private fun Player() {
      val document = bytes.value ?: return
      NativePanelPlayer(
        document,
        controls,
        namedValues,
        onSet = { key, value -> set(id, key, value) },
      )
    }

    /** Applies [described]'s activity and values; true when the panel has just become active. */
    fun update(described: JsonObject): Boolean {
      setNativeValues(namedValues, controls, described)
      val now = (described["active"] as? JsonPrimitive)?.booleanOrNull == true
      val was = active
      active = now
      return now && was != true
    }
  }
}
