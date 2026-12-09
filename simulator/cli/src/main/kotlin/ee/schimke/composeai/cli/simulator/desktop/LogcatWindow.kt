package ee.schimke.composeai.cli.simulator.desktop

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeDialog
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ee.schimke.composeai.cli.simulator.device.LogcatEntry
import ee.schimke.composeai.cli.simulator.device.LogcatOptions
import java.awt.Frame
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.WindowConstants
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/**
 * The app's logcat in a Compose Multiplatform tool window beside the device's (View › Logcat): each
 * entry's time, level, tag and message, coloured by level, filtered by a minimum level and by text
 * in the tag or message.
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
  @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
  private val dialog: ComposeDialog = onEdt { ComposeDialog(owner, false) }
  private val entries = mutableStateListOf<LogcatEntry>()
  private var selectedLevel by mutableStateOf('V')
  private var filterText by mutableStateOf("")
  private var paused by mutableStateOf(false)
  private var errorNotice by mutableStateOf<String?>(null)
  private var expandedRow by mutableStateOf<Int?>(null)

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
    onEdt {
      dialog.title = "Logcat"
      dialog.defaultCloseOperation = WindowConstants.HIDE_ON_CLOSE
      // At most the screen: at a fractional scale its points can pass a small screen's.
      dialog.size = cappedTo(scaledSize(900, 420), usableScreen(owner))
      dialog.addComponentListener(
        object : ComponentAdapter() {
          override fun componentShown(e: ComponentEvent) = syncTimer()

          override fun componentHidden(e: ComponentEvent) = syncTimer()
        },
      )
      dialog.setContent { SimulatorDesktopTheme { Content() } }
      dockTo(owner, dialog)
    }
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
        val below = owner.y + owner.height + GAP
        val y =
          if (screen == null || below + dialog.height <= screen.y + screen.height) below
          else maxOf(screen.y, screen.y + screen.height - dialog.height)
        // Moved left as far as it must be for its right edge to stay on the screen.
        val x =
          if (screen == null) owner.x
          else maxOf(screen.x, minOf(owner.x, screen.x + screen.width - dialog.width))
        dialog.setLocation(x, y)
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
    if (dialog.isVisible && !paused) {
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
              errorNotice = "The simulator did not answer"
              return@invokeLater
            }
            errorNotice = null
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
    if ((reply["reset"] as? JsonPrimitive)?.booleanOrNull == true) {
      entries.clear()
      expandedRow = null
    }
    (reply["next"] as? JsonPrimitive)?.intOrNull?.let { since = it }
    (reply["generation"] as? JsonPrimitive)?.intOrNull?.let { generation = it }
    val added =
      (reply["entries"] as? JsonArray).orEmpty().mapNotNull {
        (it as? JsonObject)?.let(LogcatEntry::of)
      }
    if (added.isNotEmpty()) {
      entries.addAll(added)
      val over = entries.size - MAX_ENTRIES
      if (over > 0) {
        entries.removeRange(0, over)
        expandedRow = null
      }
    }
  }

  @Composable
  private fun Content() {
    val dark = isSystemInDarkTheme()
    val filtered by remember {
      derivedStateOf {
        val minimum = LogcatOptions.priority(selectedLevel)
        val needle = filterText.trim().lowercase(Locale.ROOT)
        entries.filter { entry ->
          if (LogcatOptions.priority(entry.level) < minimum) return@filter false
          needle.isEmpty() ||
            entry.tag.lowercase(Locale.ROOT).contains(needle) ||
            entry.message.lowercase(Locale.ROOT).contains(needle)
        }
      }
    }
    val listState = rememberLazyListState()
    val atBottom by remember {
      derivedStateOf {
        val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
        listState.layoutInfo.totalItemsCount == 0 ||
          last >= listState.layoutInfo.totalItemsCount - 2
      }
    }
    LaunchedEffect(filtered.size) {
      if (filtered.isNotEmpty() && atBottom) {
        listState.scrollToItem(filtered.lastIndex)
      }
    }

    val statusText =
      errorNotice
        ?: buildList {
            if (entries.isNotEmpty()) add("${filtered.size} of ${entries.size}")
            if (paused) add("paused")
          }
          .joinToString(" · ")

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
      Column(modifier = Modifier.fillMaxSize()) {
        Toolbar(statusText)
        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
        HeaderRow()
        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
          LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
            itemsIndexed(filtered) { index, entry ->
              val expanded = expandedRow == index
              val fg = levelColor(entry.level, dark) ?: MaterialTheme.colorScheme.onSurface
              val bg =
                if (expanded) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                else if (index % 2 == 1) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.2f)
                else Color.Transparent
              Row(
                modifier =
                  Modifier.fillMaxWidth()
                    .background(bg)
                    .clickable { expandedRow = if (expanded) null else index }
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.Top,
              ) {
                Text(
                  text = entry.time,
                  style = MonoStyle,
                  color = fg.copy(alpha = 0.85f),
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                  modifier = Modifier.width(142.dp),
                )
                Text(
                  text = entry.level.toString(),
                  style = MonoStyle.copy(fontWeight = FontWeight.Bold),
                  color = fg,
                  textAlign = TextAlign.Center,
                  maxLines = 1,
                  modifier = Modifier.width(26.dp),
                )
                Text(
                  text = entry.tag,
                  style = MonoStyle,
                  color = fg,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                  modifier = Modifier.width(154.dp).padding(end = 6.dp),
                )
                Text(
                  text = if (expanded) entry.message else entry.message.replace('\n', ' '),
                  style = MonoStyle,
                  color = fg,
                  maxLines = if (expanded) Int.MAX_VALUE else 1,
                  overflow = TextOverflow.Ellipsis,
                  modifier = Modifier.weight(1f),
                )
              }
            }
          }
          VerticalScrollbar(
            adapter = rememberScrollbarAdapter(listState),
            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
          )
        }
      }
    }
  }

  @Composable
  private fun Toolbar(statusText: String) {
    var levelMenuOpen by remember { mutableStateOf(false) }
    val levelLabel = LEVELS.first { it.first == selectedLevel }.second
    Surface(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)) {
      Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Box {
          OutlinedButton(
            onClick = { levelMenuOpen = true },
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            modifier = Modifier.height(32.dp),
          ) {
            Text(text = "$levelLabel ▾", style = MaterialTheme.typography.labelMedium)
          }
          DropdownMenu(expanded = levelMenuOpen, onDismissRequest = { levelMenuOpen = false }) {
            for ((code, name) in LEVELS) {
              DropdownMenuItem(
                text = { Text(name, style = MaterialTheme.typography.bodyMedium) },
                onClick = {
                  selectedLevel = code
                  levelMenuOpen = false
                },
              )
            }
          }
        }

        Box(
          modifier =
            Modifier.width(240.dp)
              .height(32.dp)
              .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(6.dp))
              .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(6.dp))
              .padding(horizontal = 8.dp),
          contentAlignment = Alignment.CenterStart,
        ) {
          if (filterText.isEmpty()) {
            Text(
              text = "Filter tag or message…",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          BasicTextField(
            value = filterText,
            onValueChange = { filterText = it },
            singleLine = true,
            textStyle =
              MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            modifier = Modifier.fillMaxWidth(),
          )
        }

        if (paused) {
          FilledTonalButton(
            onClick = {
              paused = false
              syncTimer()
            },
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            modifier = Modifier.height(32.dp),
          ) {
            Text("Resume", style = MaterialTheme.typography.labelMedium)
          }
        } else {
          OutlinedButton(
            onClick = {
              paused = true
              syncTimer()
            },
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            modifier = Modifier.height(32.dp),
          ) {
            Text("Pause", style = MaterialTheme.typography.labelMedium)
          }
        }

        OutlinedButton(
          onClick = {
            entries.clear()
            expandedRow = null
          },
          contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
          modifier = Modifier.height(32.dp),
        ) {
          Text("Clear", style = MaterialTheme.typography.labelMedium)
        }

        Spacer(Modifier.weight(1f))

        if (statusText.isNotEmpty()) {
          Text(
            text = statusText,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
          )
        }
      }
    }
  }

  @Composable
  private fun HeaderRow() {
    Row(
      modifier =
        Modifier.fillMaxWidth()
          .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
          .padding(horizontal = 8.dp, vertical = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      val style =
        MaterialTheme.typography.labelSmall.copy(
          fontWeight = FontWeight.SemiBold,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      Text("Time", style = style, modifier = Modifier.width(142.dp))
      Text("", style = style, modifier = Modifier.width(26.dp))
      Text("Tag", style = style, modifier = Modifier.width(154.dp))
      Text("Message", style = style, modifier = Modifier.weight(1f))
    }
  }

  companion object {
    const val POLL_MS = 1000
    /** The first ask's last entries: older ones are left out. */
    const val FIRST_TAIL = 1000
    const val MAX_ENTRIES = 5000
    private val MonoStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp)
    private val LEVELS =
      listOf('V' to "Verbose", 'D' to "Debug", 'I' to "Info", 'W' to "Warn", 'E' to "Error")

    private fun levelColor(level: Char, dark: Boolean): Color? =
      when (level) {
        'V' -> Color(0xFF7A7A7A)
        'D' -> if (dark) Color(0xFF7CACF8) else Color(0xFF1E6FD9)
        'I' -> null
        'W' -> if (dark) Color(0xFFFDD663) else Color(0xFFB26A00)
        'E',
        'F',
        'A' -> if (dark) Color(0xFFF28B82) else Color(0xFFC5221F)
        else -> null
      }
  }
}
