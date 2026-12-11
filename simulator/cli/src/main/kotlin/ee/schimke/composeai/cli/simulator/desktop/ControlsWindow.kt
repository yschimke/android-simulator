package ee.schimke.composeai.cli.simulator.desktop

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeDialog
import androidx.compose.ui.unit.dp
import ee.schimke.composeai.rcplayer.runtime.RcNamedValue
import ee.schimke.composeai.simulator.controls.ControlPanelDocument
import ee.schimke.composeai.simulator.controls.NativeControlPanelDocument
import ee.schimke.composeai.simulator.controls.player.NativePanelPlayer
import ee.schimke.composeai.simulator.controls.player.setNativeValues
import java.awt.Dimension
import java.awt.Frame
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.SwingUtilities
import javax.swing.WindowConstants
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * The simulator's control panels (`controls`: Health Services' steps and heart rate, the device's
 * location, a plugin's own) in a Compose Multiplatform tool window beside the device's, each one a
 * Remote Compose document played by rc-players' CMP player ([NativePanelPlayer]).
 *
 * A panel's document draws the whole panel, header included: its plugin's own
 * (`ControlPanel.document()`, captured at the plugin's build and fetched once through [document])
 * or, by default, the one [NativeControlPanelDocument] writes from its controls, played by
 * [NativePanelPlayer]. Panels come from the `controls` command and its events, as JSON ([update]),
 * whose values become the document's named values; the document reports an edit as a host action,
 * which is sent back through [set] as `controls` `set`.
 *
 * The window lists the featured panels (generally useful, such as the device's location) and those
 * the app is using; the rest wait behind "Show N more panels". It shows itself the first time a
 * panel becomes active (the app registered a Health Services callback, asked for location…), unless
 * the person has closed it; View › Controls shows and hides it.
 */
internal class ControlsWindow(
  private val owner: Frame,
  private val set: (panel: String, key: String, value: JsonPrimitive) -> Unit,
  /** A panel's own document, or null for the generated one. Blocks: never on the EDT. */
  private val document: (panel: String) -> ByteArray? = { null },
) {
  @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
  private val dialog: ComposeDialog = onEdt { ComposeDialog(owner, false) }
  private val panels = mutableStateMapOf<String, PanelState>()
  private var showIdle by mutableStateOf(false)
  /** The person closed the window: a panel becoming active no longer opens it. */
  @Volatile private var dismissed = false
  private var placed = false

  init {
    onEdt {
      dialog.title = "Controls"
      dialog.defaultCloseOperation = WindowConstants.HIDE_ON_CLOSE
      dialog.size = scaledSize(WINDOW_WIDTH, MIN_HEIGHT)
      dialog.addWindowListener(
        object : WindowAdapter() {
          override fun windowClosing(e: WindowEvent) {
            dismissed = true
          }
        },
      )
      dialog.setContent { SimulatorDesktopTheme { Content() } }
      dockTo(owner, dialog)
    }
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
      val state = panels[id] ?: PanelState(id, panel).also { panels[id] = it }
      val wasActive = state.isActive
      val becameActive = state.update(panel)
      if ((state.isActive != wasActive || stale != null) && dialog.isVisible) fit()
      if (becameActive && !dismissed && !dialog.isVisible) reveal()
    }
  }

  /** Sizes to the panels shown, but no taller than [MAX_HEIGHT]: past that, the list scrolls. */
  private fun fit() {
    val visible = panels.values.filter { it.isShown || showIdle }
    val idleHeader = if (panels.values.any { !it.isShown }) 44 else 0
    val panelsHeight = visible.sumOf { it.heightDp + 17 }
    val height = (idleHeader + panelsHeight + 16).coerceIn(MIN_HEIGHT, MAX_HEIGHT)
    val size = scaledSize(WINDOW_WIDTH, height)
    // At a fractional scale MAX_HEIGHT's points can pass the screen's: past it, the list scrolls.
    val usable =
      (dialog.graphicsConfiguration ?: owner.graphicsConfiguration)?.let { config ->
        val insets = java.awt.Toolkit.getDefaultToolkit().getScreenInsets(config)
        config.bounds.height - insets.top - insets.bottom
      } ?: Int.MAX_VALUE
    dialog.size = Dimension(maxOf(dialog.width, size.width), minOf(size.height, usable))
  }

  private fun reveal() {
    fit()
    if (!placed) {
      // Beside the device on its right, or its left where the right has no room; on the screen
      // either way, raised as far as its bottom needs.
      val area = usableScreen(owner)
      val right = owner.x + owner.width + GAP
      val x =
        when {
          area == null || right + dialog.width <= area.x + area.width -> right
          owner.x - GAP - dialog.width >= area.x -> owner.x - GAP - dialog.width
          else -> maxOf(area.x, area.x + area.width - dialog.width)
        }
      val y =
        if (area == null) owner.y
        else maxOf(area.y, minOf(owner.y, area.y + area.height - dialog.height))
      dialog.setLocation(x, y)
      placed = true
    }
    dialog.isVisible = true
  }

  fun close() = SwingUtilities.invokeLater { dialog.dispose() }

  @Composable
  private fun Content() {
    val all = panels.values.toList()
    val idleCount = all.count { !it.isShown }
    val visible =
      all.filter { it.isShown || showIdle }.sortedWith(compareBy({ it.order }, { it.id }))
    val scrollState = rememberScrollState()

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
      Column(modifier = Modifier.fillMaxSize()) {
        if (idleCount > 0) {
          val label = if (idleCount == 1) "Show 1 more panel" else "Show $idleCount more panels"
          Row(
            modifier =
              Modifier.fillMaxWidth()
                .clickable {
                  showIdle = !showIdle
                  if (dialog.isVisible) fit()
                }
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            Checkbox(
              checked = showIdle,
              onCheckedChange = {
                showIdle = it
                if (dialog.isVisible) fit()
              },
            )
            Text(text = label, style = MaterialTheme.typography.bodySmall)
          }
          HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
          Column(
            modifier =
              Modifier.fillMaxSize()
                .verticalScroll(scrollState)
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            visible.forEachIndexed { index, panel ->
              Box(
                modifier =
                  Modifier.width(ControlPanelDocument.WIDTH_DP.dp).height(panel.heightDp.dp),
              ) {
                panel.Player()
              }
              if (index < visible.lastIndex) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
              }
            }
            if (visible.isEmpty()) {
              Spacer(Modifier.height(12.dp))
              Text(
                text = "No active control panels",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 8.dp),
              )
            }
          }
          VerticalScrollbar(
            adapter = rememberScrollbarAdapter(scrollState),
            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
          )
        }
      }
    }
  }

  private inner class PanelState(val id: String, described: JsonObject) {
    val order = (described["order"] as? JsonPrimitive)?.intOrNull ?: 0
    /** Generally useful (the device's location): shown whether or not the app uses it. */
    val featured = (described["featured"] as? JsonPrimitive)?.booleanOrNull == true
    /** The controls this view was written for, as the simulator listed them. */
    val controlsJson: String = described["controls"].toString()
    private val controls = NativeControlPanelDocument.controls(described)
    /** The document's named values, as the simulator last reported the panel. */
    private val namedValues: SnapshotStateMap<String, RcNamedValue> = mutableStateMapOf()
    private var bytes by mutableStateOf<ByteArray?>(null)
    var heightDp by mutableStateOf(NativeControlPanelDocument.heightDp(controls))
      private set

    private var active by mutableStateOf<Boolean?>(null)

    /** Whether the app is using this panel's service, as the simulator last said. */
    val isActive: Boolean
      get() = active == true

    /** Shown without asking: featured, or in use by the app. The rest wait behind "more". */
    val isShown: Boolean
      get() = featured || isActive

    init {
      setNativeValues(namedValues, controls, described)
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
              made?.let(NativeControlPanelDocument::heightDp)?.let { heightDp = it }
              bytes = made
              if (dialog.isVisible) fit()
            }
          },
          "controls-document-$id",
        )
        .apply { isDaemon = true }
        .start()
    }

    @Composable
    fun Player() {
      val document = bytes ?: return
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

  private companion object {
    val WINDOW_WIDTH = maxOf(ControlPanelDocument.WIDTH_DP + 32, 400)
    const val MIN_HEIGHT = 200
    const val MAX_HEIGHT = 720
  }
}
