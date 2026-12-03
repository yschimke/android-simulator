package ee.schimke.composeai.cli.simulator.desktop

import ee.schimke.composeai.cli.simulator.device.LogcatEntry
import ee.schimke.composeai.cli.simulator.device.LogcatOptions
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Frame
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.JToggleButton
import javax.swing.ListSelectionModel
import javax.swing.RowFilter
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.UIManager
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.TableRowSorter
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/**
 * The app's logcat in a tool window beside the device's (View › Logcat): each entry's time, level,
 * tag and message, coloured by level, filtered by a minimum level and by text in the tag or
 * message.
 *
 * While the window shows, it asks the simulator every [POLL_MS] for what was logged since it last
 * asked ([dump]: `logcat` `dump` with `since`, whose `next` is where the next ask starts), so each
 * entry comes once and the simulator's one follower stays the virtual device's `adb logcat`'s.
 * Pause stops asking; Clear empties the window, not the device's log.
 */
internal class LogcatWindow(
  private val owner: Frame,
  /**
   * `logcat` `dump` from index `since` of the log as of `generation` (its clears), the last `tail`
   * of it; null on failure. Blocks.
   */
  private val dump: (since: Int, tail: Int?, generation: Int?) -> JsonObject?,
) {
  private val dialog = JDialog(owner, "Logcat", false)
  private val model = EntriesModel()
  private val table = JTable(model)
  private val sorter = TableRowSorter(model)
  private val scroll = JScrollPane(table)
  private val level = JComboBox(LEVELS.map { it.second }.toTypedArray())
  private val filter = JTextField(18)
  private val pause = JToggleButton("Pause")
  private val status = JLabel(" ")
  private val inFlight = AtomicBoolean(false)
  /** The index to ask from next; 0 before the first ask. */
  @Volatile private var since = 0
  /**
   * The log's clears as of the last ask, for the simulator to tell a clear since; null at first.
   */
  @Volatile private var generation: Int? = null
  private var placed = false
  private val timer = Timer(POLL_MS) { poll() }

  init {
    table.rowSorter = sorter
    table.font = Font(Font.MONOSPACED, Font.PLAIN, table.font.size)
    table.rowHeight = table.getFontMetrics(table.font).height + 2
    table.autoResizeMode = JTable.AUTO_RESIZE_LAST_COLUMN
    table.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)
    table.setShowGrid(false)
    table.intercellSpacing = Dimension(6, 0)
    table.setDefaultRenderer(Any::class.java, LevelRenderer())
    for ((index, width) in listOf(150, 28, 160, 600).withIndex()) {
      table.columnModel.getColumn(index).preferredWidth = width
    }
    table.columnModel.getColumn(1).maxWidth = 40
    for (column in 0 until model.columnCount) sorter.setSortable(column, false)

    level.addActionListener { refilter() }
    filter.toolTipText = "Only entries whose tag or message contains this"
    filter.document.addDocumentListener(
      object : DocumentListener {
        override fun insertUpdate(e: DocumentEvent) = refilter()

        override fun removeUpdate(e: DocumentEvent) = refilter()

        override fun changedUpdate(e: DocumentEvent) = refilter()
      },
    )
    pause.addActionListener {
      pause.text = if (pause.isSelected) "Resume" else "Pause"
      syncTimer()
      syncStatus()
    }
    val clear = JButton("Clear")
    clear.toolTipText = "Empty this window; the device's log is kept"
    clear.addActionListener {
      model.clear()
      syncStatus()
    }

    val bar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4))
    bar.add(level)
    bar.add(JLabel("Filter:"))
    bar.add(filter)
    bar.add(pause)
    bar.add(clear)
    bar.add(status)
    scroll.border = BorderFactory.createEmptyBorder()
    dialog.contentPane.add(bar, BorderLayout.NORTH)
    dialog.contentPane.add(scroll, BorderLayout.CENTER)
    dialog.defaultCloseOperation = javax.swing.WindowConstants.HIDE_ON_CLOSE
    dialog.size = Dimension(900, 420)
    dialog.addComponentListener(
      object : java.awt.event.ComponentAdapter() {
        override fun componentShown(e: java.awt.event.ComponentEvent) = syncTimer()

        override fun componentHidden(e: java.awt.event.ComponentEvent) = syncTimer()
      },
    )
  }

  val isVisible: Boolean
    get() = dialog.isVisible

  /** Shows or hides the window, as View › Logcat does. */
  fun toggle() = SwingUtilities.invokeLater {
    if (dialog.isVisible) {
      dialog.isVisible = false
    } else {
      if (!placed) {
        // Below the device's window, where there is room; else over its lower part.
        val screen = owner.graphicsConfiguration?.bounds
        val below = owner.y + owner.height + 8
        val y =
          if (screen == null || below + dialog.height <= screen.y + screen.height) below
          else maxOf(screen.y, screen.y + screen.height - dialog.height)
        dialog.setLocation(owner.x, y)
        placed = true
      }
      dialog.isVisible = true
    }
  }

  fun close() = SwingUtilities.invokeLater {
    timer.stop()
    dialog.dispose()
  }

  private fun syncTimer() {
    if (dialog.isVisible && !pause.isSelected) {
      if (!timer.isRunning) {
        timer.start()
        poll()
      }
    } else {
      timer.stop()
    }
  }

  /** Asks for what is new, off the EDT; at most one ask at a time. */
  private fun poll() {
    if (!inFlight.compareAndSet(false, true)) return
    val from = since
    val asked = generation
    Thread(
        {
          val reply = runCatching {
            dump(from, if (from == 0) FIRST_TAIL else null, asked)
          }
            .getOrNull()
          SwingUtilities.invokeLater {
            inFlight.set(false)
            if (reply == null) {
              status.text = "The simulator did not answer"
              return@invokeLater
            }
            onDump(reply)
          }
        },
        "desktop-logcat",
      )
      .apply { isDaemon = true }
      .start()
  }

  /** A `logcat` `dump` reply: its `entries`, and `next` to ask from. */
  private fun onDump(reply: JsonObject) {
    if ((reply["reset"] as? JsonPrimitive)?.booleanOrNull == true) model.clear()
    (reply["next"] as? JsonPrimitive)?.intOrNull?.let { since = it }
    (reply["generation"] as? JsonPrimitive)?.intOrNull?.let { generation = it }
    val entries =
      (reply["entries"] as? JsonArray).orEmpty().mapNotNull {
        (it as? JsonObject)?.let(LogcatEntry::of)
      }
    if (entries.isNotEmpty()) {
      val bar = scroll.verticalScrollBar
      val atBottom = bar.value + bar.visibleAmount >= bar.maximum - table.rowHeight * 2
      model.add(entries)
      if (atBottom) {
        SwingUtilities.invokeLater {
          table.scrollRectToVisible(table.getCellRect(table.rowCount - 1, 0, true))
        }
      }
    }
    syncStatus()
  }

  private fun refilter() {
    val minimum = LogcatOptions.priority(LEVELS[level.selectedIndex].first)
    val needle = filter.text.trim().lowercase(Locale.ROOT)
    sorter.rowFilter =
      object : RowFilter<EntriesModel, Int>() {
        override fun include(row: Entry<out EntriesModel, out Int>): Boolean {
          val entry = row.model.entry(row.identifier)
          if (LogcatOptions.priority(entry.level) < minimum) return false
          return needle.isEmpty() ||
            entry.tag.lowercase(Locale.ROOT).contains(needle) ||
            entry.message.lowercase(Locale.ROOT).contains(needle)
        }
      }
    syncStatus()
  }

  private fun syncStatus() {
    val parts = mutableListOf<String>()
    if (model.rowCount > 0) parts += "${table.rowCount} of ${model.rowCount}"
    if (pause.isSelected) parts += "paused"
    status.text = parts.joinToString(" · ").ifEmpty { " " }
  }

  /** The entries shown, oldest first, at most [MAX_ENTRIES]. */
  internal class EntriesModel : AbstractTableModel() {
    private val entries = ArrayList<LogcatEntry>()

    fun entry(row: Int): LogcatEntry = entries[row]

    fun add(added: List<LogcatEntry>) {
      val first = entries.size
      entries.addAll(added)
      val over = entries.size - MAX_ENTRIES
      if (over > 0) {
        entries.subList(0, over).clear()
        fireTableDataChanged()
      } else {
        fireTableRowsInserted(first, entries.size - 1)
      }
    }

    fun clear() {
      entries.clear()
      fireTableDataChanged()
    }

    override fun getRowCount() = entries.size

    override fun getColumnCount() = COLUMNS.size

    override fun getColumnName(column: Int) = COLUMNS[column]

    override fun getValueAt(row: Int, column: Int): Any {
      val entry = entries[row]
      return when (column) {
        0 -> entry.time
        1 -> entry.level.toString()
        2 -> entry.tag
        // One line in the table; the whole of it (a stack trace) in its tooltip.
        else -> entry.message.replace('\n', ' ')
      }
    }
  }

  private inner class LevelRenderer : DefaultTableCellRenderer() {
    override fun getTableCellRendererComponent(
      table: JTable,
      value: Any?,
      isSelected: Boolean,
      hasFocus: Boolean,
      row: Int,
      column: Int,
    ): Component {
      super.getTableCellRendererComponent(table, value, isSelected, false, row, column)
      val entry = model.entry(table.convertRowIndexToModel(row))
      if (!isSelected) foreground = colour(entry.level) ?: table.foreground
      font = if (column == 1) table.font.deriveFont(Font.BOLD) else table.font
      horizontalAlignment = if (column == 1) CENTER else LEFT
      toolTipText =
        if (column == 3 && entry.message.contains('\n'))
          "<html><pre>" + escape(entry.message) + "</pre></html>"
        else if (column == 2) entry.tag else null
      return this
    }
  }

  companion object {
    const val POLL_MS = 1000
    /** The first ask's last entries: older ones are left out. */
    const val FIRST_TAIL = 1000
    const val MAX_ENTRIES = 5000
    private val COLUMNS = listOf("Time", "", "Tag", "Message")
    private val LEVELS =
      listOf('V' to "Verbose", 'D' to "Debug", 'I' to "Info", 'W' to "Warn", 'E' to "Error")

    private fun dark(): Boolean {
      val background = UIManager.getColor("Table.background") ?: return false
      return (background.red + background.green + background.blue) / 3 < 128
    }

    private fun colour(level: Char): Color? =
      when (level) {
        'V' -> Color.GRAY
        'D' -> if (dark()) Color(0x7C, 0xAC, 0xF8) else Color(0x1E, 0x6F, 0xD9)
        'I' -> null
        'W' -> if (dark()) Color(0xFD, 0xD6, 0x63) else Color(0xB2, 0x6A, 0x00)
        'E',
        'F',
        'A' -> if (dark()) Color(0xF2, 0x8B, 0x82) else Color(0xC5, 0x22, 0x1F)
        else -> null
      }

    private fun escape(text: String) =
      text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
  }
}
