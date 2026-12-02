package ee.schimke.composeai.cli.simulator.desktop

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Frame
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSlider
import javax.swing.JTextField
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.math.roundToLong
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/**
 * The simulator's control panels (`controls`: Health Services' steps and heart rate, the device's
 * location, a plugin's own), drawn with Swing in a tool window beside the device's.
 *
 * Panels come from the `controls` command and its events, as JSON ([update]); a change a person
 * makes is sent back through [set] as `controls` `set`. The window shows itself the first time a
 * panel becomes active (the app registered a Health Services callback, asked for location…), unless
 * the person has closed it; View › Controls shows and hides it.
 */
internal class ControlsWindow(
  private val owner: Frame,
  private val set: (panel: String, key: String, value: JsonPrimitive) -> Unit,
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

  /** A panel as the simulator describes it: `{id, title, order, active, controls, values}`. */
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
    dialog.size = Dimension(maxOf(dialog.width, 360), minOf(maxOf(dialog.height, 200), 640))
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
    val root = JPanel(GridBagLayout())
    private val badge = JLabel()
    private val updates = LinkedHashMap<String, (JsonPrimitive?) -> Unit>()
    private var active: Boolean? = null

    init {
      root.border =
        BorderFactory.createCompoundBorder(
          BorderFactory.createLineBorder(Color.GRAY),
          BorderFactory.createEmptyBorder(6, 8, 8, 8),
        )
      root.alignmentX = 0f
      val title = JLabel((described["title"] as? JsonPrimitive)?.contentOrNull ?: id)
      title.font = title.font.deriveFont(java.awt.Font.BOLD)
      row(0, title, badge)
      var y = 1
      var group: String? = null
      for (control in (described["controls"] as? JsonArray).orEmpty()) {
        val c = control as? JsonObject ?: continue
        val g = (c["group"] as? JsonPrimitive)?.contentOrNull
        if (g != null && g != group) {
          group = g
          row(y++, JLabel(g.uppercase()).apply { foreground = Color.GRAY }, null)
        }
        build(c)?.let { (label, editor) -> row(y++, label, editor) }
      }
    }

    private fun row(y: Int, left: JComponent, right: JComponent?) {
      val gc = GridBagConstraints()
      gc.gridy = y
      gc.insets = Insets(2, 0, 2, 6)
      gc.anchor = GridBagConstraints.WEST
      gc.gridx = 0
      root.add(left, gc)
      if (right != null) {
        gc.gridx = 1
        gc.weightx = 1.0
        gc.fill = GridBagConstraints.HORIZONTAL
        root.add(right, gc)
      }
    }

    /** Applies [described]'s activity and values; true when the panel has just become active. */
    fun update(described: JsonObject): Boolean {
      val values = described["values"] as? JsonObject
      updates.forEach { (key, apply) -> apply(values?.get(key) as? JsonPrimitive) }
      val now = (described["active"] as? JsonPrimitive)?.booleanOrNull == true
      val was = active
      active = now
      badge.text = if (now) "in use" else "not in use"
      badge.foreground = if (now) Color(0x35, 0x67, 0xE8) else Color.GRAY
      return now && was != true
    }

    private fun build(c: JsonObject): Pair<JComponent, JComponent>? {
      val key = (c["key"] as? JsonPrimitive)?.contentOrNull ?: return null
      val labelText = (c["label"] as? JsonPrimitive)?.contentOrNull ?: key
      val unit = (c["unit"] as? JsonPrimitive)?.contentOrNull
      val label = JLabel(if (unit != null) "$labelText ($unit)" else labelText)
      val send = { value: JsonPrimitive -> set(id, key, value) }
      return when ((c["type"] as? JsonPrimitive)?.contentOrNull) {
        "number",
        "integer" -> {
          val integer = (c["type"] as JsonPrimitive).content == "integer"
          val min = (c["min"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
          val max = (c["max"] as? JsonPrimitive)?.doubleOrNull ?: 100.0
          val step = ((c["step"] as? JsonPrimitive)?.doubleOrNull ?: 1.0).takeIf { it > 0 } ?: 1.0
          val ticks = ((max - min) / step).roundToLong().coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
          val slider = JSlider(0, ticks, 0)
          val field = JTextField(8)
          fun format(v: Double) =
            if (integer) v.roundToLong().toString()
            else
              java.math
                .BigDecimal(v)
                .setScale(decimals(step), java.math.RoundingMode.HALF_UP)
                .stripTrailingZeros()
                .toPlainString()
          fun valueAt(tick: Int) = (min + tick * step).coerceIn(min, max)
          fun wire(v: Double) = if (integer) JsonPrimitive(v.roundToLong()) else JsonPrimitive(v)
          var applying = false
          val debounce =
            Timer(150) { send(wire(valueAt(slider.value))) }.apply { isRepeats = false }
          slider.addChangeListener {
            if (applying) return@addChangeListener
            field.text = format(valueAt(slider.value))
            debounce.restart()
          }
          field.addActionListener {
            val v =
              field.text.trim().toDoubleOrNull()?.takeIf { it in min..max }
                ?: return@addActionListener
            applying = true
            slider.value = ((v - min) / step).roundToLong().toInt()
            applying = false
            send(wire(v))
          }
          updates[key] = { p ->
            val v = p?.doubleOrNull
            if (v != null && !slider.valueIsAdjusting && !field.hasFocus()) {
              applying = true
              slider.value = ((v - min) / step).roundToLong().toInt()
              field.text = format(v)
              applying = false
            }
          }
          val editor = JPanel(BorderLayout(4, 0))
          editor.add(slider, BorderLayout.CENTER)
          editor.add(field, BorderLayout.EAST)
          label to editor
        }
        "toggle" -> {
          val box = JCheckBox()
          var applying = false
          box.addActionListener { if (!applying) send(JsonPrimitive(box.isSelected)) }
          updates[key] = { p ->
            applying = true
            box.isSelected = p?.booleanOrNull == true
            applying = false
          }
          label to box
        }
        "choice" -> {
          val options =
            (c["options"] as? JsonArray).orEmpty().mapNotNull {
              (it as? JsonPrimitive)?.contentOrNull
            }
          val combo = JComboBox(options.toTypedArray())
          var applying = false
          combo.addActionListener {
            if (!applying) (combo.selectedItem as? String)?.let { send(JsonPrimitive(it)) }
          }
          updates[key] = { p ->
            p?.contentOrNull?.let {
              applying = true
              combo.selectedItem = it
              applying = false
            }
          }
          label to combo
        }
        "text" -> {
          val field = JTextField(16)
          field.addActionListener { send(JsonPrimitive(field.text)) }
          updates[key] = { p -> if (!field.hasFocus()) p?.contentOrNull?.let { field.text = it } }
          label to field
        }
        "action" -> {
          val button = JButton(labelText)
          button.addActionListener { send(JsonPrimitive(true)) }
          JLabel("") to button
        }
        else -> null
      }
    }
  }

  private companion object {
    fun decimals(step: Double): Int =
      java.math.BigDecimal(step.toString()).stripTrailingZeros().scale().coerceIn(0, 6)
  }
}
