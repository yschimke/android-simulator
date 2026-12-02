package ee.schimke.composeai.cli.simulator.desktop

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposePanel
import androidx.compose.ui.unit.dp
import ee.schimke.composeai.rcplayer.compose.RcComposePlayer
import ee.schimke.composeai.rcplayer.compose.rcInputComponents
import ee.schimke.composeai.rcplayer.runtime.RcInputDrafts
import ee.schimke.composeai.rcplayer.runtime.RcNamedValue
import ee.schimke.composeai.rcplayer.runtime.RcPlayerEvent
import ee.schimke.composeai.simulator.controls.ControlPanelDocument
import ee.schimke.composeai.simulator.controls.ControlPanelDocument.Control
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
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.SwingUtilities
import javax.swing.Timer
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
 * A panel's document is its plugin's own (`ControlPanel.document()`, fetched once through
 * [document]) or, by default, the one [ControlPanelDocument] writes from its controls: an
 * `rc:input` per control, each showing the named value of its key. Panels come from the `controls`
 * command and its events, as JSON ([update]), whose values become those named values; an input a
 * person changes, or an action they press, is sent back through [set] as `controls` `set`.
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
  private val panels = LinkedHashMap<String, PanelView>()
  /** The person closed the window: a panel becoming active no longer opens it. */
  @Volatile private var dismissed = false
  private var placed = false

  init {
    list.layout = BoxLayout(list, BoxLayout.Y_AXIS)
    list.border = BorderFactory.createEmptyBorder(8, 8, 8, 8)
    val scroll = JScrollPane(list)
    scroll.border = null
    dialog.contentPane.add(scroll, BorderLayout.CENTER)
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
      val view =
        panels[id]
          ?: PanelView(id, panel).also {
            panels[id] = it
            relayout()
          }
      val becameActive = view.update(panel)
      if (becameActive && !dismissed && !dialog.isVisible) reveal()
    }
  }

  private fun relayout() {
    list.removeAll()
    panels.values.sortedWith(compareBy({ it.order }, { it.id })).forEach {
      list.add(it.root)
      list.add(Box.createVerticalStrut(8))
    }
    list.revalidate()
    list.repaint()
    if (dialog.isVisible) dialog.pack()
  }

  private fun reveal() {
    dialog.pack()
    dialog.size = Dimension(maxOf(dialog.width, 400), minOf(maxOf(dialog.height, 200), 720))
    if (!placed) {
      // Beside the device's window, on its right.
      dialog.setLocation(owner.x + owner.width + 8, owner.y)
      placed = true
    }
    dialog.isVisible = true
  }

  fun close() = SwingUtilities.invokeLater { dialog.dispose() }

  /** An edit waiting to be sent: as typed, and as `controls` `set` takes it. */
  private class Edit(val raw: String, val value: JsonPrimitive)

  private inner class PanelView(val id: String, described: JsonObject) {
    val order = (described["order"] as? JsonPrimitive)?.intOrNull ?: 0
    val root = JPanel(BorderLayout())
    private val badge = JLabel()
    private val controls = ControlPanelDocument.controls(described).associateBy { it.key }
    /** The document's named values: one string per control, as the simulator last reported. */
    private val namedValues: SnapshotStateMap<String, RcNamedValue> = mutableStateMapOf()
    private val drafts = RcInputDrafts()
    private val bytes = mutableStateOf<ByteArray?>(null)
    private var active: Boolean? = null
    /** Edits wait this long for the next keystroke or drag step, then go as one `set`. */
    private val pending = LinkedHashMap<String, Edit>()
    private val debounce = Timer(120) { flush() }.apply { isRepeats = false }

    init {
      root.border =
        BorderFactory.createCompoundBorder(
          BorderFactory.createLineBorder(Color.GRAY),
          BorderFactory.createEmptyBorder(6, 8, 8, 8),
        )
      root.alignmentX = 0f
      val header = JPanel(BorderLayout(8, 0))
      val title = JLabel((described["title"] as? JsonPrimitive)?.contentOrNull ?: id)
      title.font = title.font.deriveFont(java.awt.Font.BOLD)
      header.add(title, BorderLayout.WEST)
      header.add(badge, BorderLayout.EAST)
      root.add(header, BorderLayout.NORTH)

      val player = ComposePanel()
      val heightDp = 16 + controls.size * 64
      player.preferredSize = Dimension(ControlPanelDocument.WIDTH_DP, heightDp)
      player.setContent { Player(heightDp) }
      root.add(player, BorderLayout.CENTER)

      // Captured (or fetched) off the EDT: either can take a moment, and fetching waits on the
      // simulator's reply.
      val own = (described["document"] as? JsonPrimitive)?.booleanOrNull == true
      Thread(
          {
            val made = runCatching {
              (if (own) document(id) else null) ?: ControlPanelDocument.capture(described)
            }
              .onFailure { System.err.println("android-simulator: controls $id: $it") }
              .getOrNull()
            SwingUtilities.invokeLater { bytes.value = made }
          },
          "controls-document-$id",
        )
        .apply { isDaemon = true }
        .start()
    }

    @Composable
    private fun Player(heightDp: Int) {
      val document = bytes.value ?: return
      val inputs =
        remember(document) {
          rcInputComponents(
            drafts,
            editable = true,
            onChange = { key, value -> edited(key, value) },
          )
        }
      RcComposePlayer(
        document,
        modifier = Modifier.fillMaxWidth().height(heightDp.dp),
        namedValues = namedValues,
        onEvent = { event ->
          if (event is RcPlayerEvent.HostNamedAction && controls[event.name] is Control.Action) {
            set(id, event.name, JsonPrimitive(true))
          }
        },
        customComponents = inputs,
      )
    }

    /** An input's raw edit: sent once it is a value its control accepts. */
    private fun edited(key: String, raw: String) {
      val control = controls[key] as? Control.Input ?: return
      val value = ControlPanelDocument.typedValue(control, raw)
      SwingUtilities.invokeLater {
        if (value == null) {
          // Half-typed (`1.` on its way to `1.5`): what was queued before it is stale, and must
          // not be sent, nor this draft reset, when the debounce fires.
          pending.remove(key)
        } else {
          pending[key] = Edit(raw, value)
          debounce.restart()
        }
      }
    }

    private fun flush() {
      for ((key, edit) in pending) {
        set(id, key, edit.value)
        // The simulator's value is the truth from here: the field follows it again, rather than
        // holding the person's draft over every later change. Unless the person has typed on
        // since: then the draft is theirs, still.
        if (drafts.snapshot()[key] == edit.raw) drafts.reset(key)
      }
      pending.clear()
    }

    /** Applies [described]'s activity and values; true when the panel has just become active. */
    fun update(described: JsonObject): Boolean {
      val values = described["values"] as? JsonObject
      for ((key, control) in controls) {
        if (key in pending) continue
        ControlPanelDocument.inputValue(control, values?.get(key))?.let {
          namedValues[key] = RcNamedValue.Text(it)
        }
      }
      val now = (described["active"] as? JsonPrimitive)?.booleanOrNull == true
      val was = active
      active = now
      badge.text = if (now) "in use" else "not in use"
      badge.foreground = if (now) Color(0x35, 0x67, 0xE8) else Color.GRAY
      return now && was != true
    }
  }
}
