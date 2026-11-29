package ee.schimke.composeai.samples.adaptive

import android.app.Activity
import android.app.AppComponentFactory
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.layout.AnimatedPane
import androidx.compose.material3.adaptive.layout.ListDetailPaneScaffoldRole
import androidx.compose.material3.adaptive.layout.PaneAdaptedValue
import androidx.compose.material3.adaptive.navigation.NavigableListDetailPaneScaffold
import androidx.compose.material3.adaptive.navigation.rememberListDetailPaneScaffoldNavigator
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffoldDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import androidx.window.layout.WindowLayoutInfo
import kotlinx.coroutines.launch

/**
 * A responsive app for the simulator's `device`, `resize`, `rotate` and `posture` commands.
 *
 * Every layout decision it makes is logged as one line, so a run can be checked from logcat as well
 * as from screenshots:
 * ```
 * I/AdaptiveSample: STATE 673x841dp class=MEDIUM nav=NavigationRail dest=INBOX panes=2 selected=3 fold=FLAT,VERTICAL,separating=false tabletop=false
 * ```
 *
 * The activity has no no-argument constructor: [AdaptiveComponentFactory] constructs it, as Metro,
 * Dagger or Koin's factories construct an injected activity, so every re-creation a display change
 * causes must go through the app's factory too.
 */
class MainActivity(private val createdBy: String) : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    Log.i(TAG, "CREATE restored=${savedInstanceState != null} by=$createdBy")
    setContent { MaterialTheme(colorScheme = lightColorScheme()) { AdaptiveApp() } }
  }
}

/** The app's `android:appComponentFactory`: constructs [MainActivity] with its argument. */
class AdaptiveComponentFactory : AppComponentFactory() {
  override fun instantiateActivity(cl: ClassLoader, className: String, intent: Intent?): Activity =
    if (className == MainActivity::class.java.name) MainActivity(createdBy = "factory")
    else super.instantiateActivity(cl, className, intent)
}

internal const val TAG = "AdaptiveSample"

private enum class Destination(val label: String, val glyph: String) {
  INBOX("Inbox", "✉"),
  PHOTOS("Photos", "▦"),
  PLAYER("Player", "▶"),
}

/** Material 3's width breakpoints, named as `WindowSizeClass` documents them. */
private fun widthClass(widthDp: Int): String =
  when {
    widthDp < 600 -> "COMPACT"
    widthDp < 840 -> "MEDIUM"
    widthDp < 1200 -> "EXPANDED"
    widthDp < 1600 -> "LARGE"
    else -> "EXTRA_LARGE"
  }

private fun navName(type: NavigationSuiteType): String =
  when (type) {
    NavigationSuiteType.NavigationBar -> "NavigationBar"
    NavigationSuiteType.NavigationRail -> "NavigationRail"
    NavigationSuiteType.NavigationDrawer -> "NavigationDrawer"
    else -> type.toString()
  }

private fun foldText(info: WindowLayoutInfo?): String {
  val fold =
    info?.displayFeatures?.filterIsInstance<FoldingFeature>()?.firstOrNull() ?: return "none"
  return "${fold.state},${fold.orientation},${fold.occlusionType},separating=${fold.isSeparating}"
}

@Composable
private fun rememberWindowLayoutInfo(): WindowLayoutInfo? {
  val activity = LocalActivity.current ?: return null
  val flow =
    remember(activity) { WindowInfoTracker.getOrCreate(activity).windowLayoutInfo(activity) }
  return flow.collectAsState(initial = null).value
}

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
private fun AdaptiveApp() {
  val adaptiveInfo: WindowAdaptiveInfo = currentWindowAdaptiveInfo()
  val layoutInfo = rememberWindowLayoutInfo()
  val config = LocalConfiguration.current
  val widthDp = config.screenWidthDp
  val heightDp = config.screenHeightDp
  val navType = NavigationSuiteScaffoldDefaults.calculateFromAdaptiveInfo(adaptiveInfo)
  var destination by rememberSaveable { mutableStateOf(Destination.INBOX) }
  var paneState by remember { mutableStateOf("-") }
  val tabletop = adaptiveInfo.windowPosture.isTabletop

  val state =
    "${widthDp}x${heightDp}dp class=${widthClass(widthDp)} nav=${navName(navType)} " +
      "dest=$destination $paneState fold=${foldText(layoutInfo)} tabletop=$tabletop"
  LaunchedEffect(state) { Log.i(TAG, "STATE $state") }

  NavigationSuiteScaffold(
    layoutType = navType,
    navigationSuiteItems = {
      Destination.entries.forEach { d ->
        item(
          selected = d == destination,
          onClick = { destination = d },
          icon = { Text(d.glyph, fontSize = 20.sp) },
          label = { Text(d.label) },
        )
      }
    },
  ) {
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
      StatusStrip(state)
      Box(Modifier.weight(1f)) {
        when (destination) {
          Destination.INBOX -> Inbox(onPanes = { paneState = it })
          Destination.PHOTOS -> {
            val cols = "cols=${photoColumns(widthDp)}"
            LaunchedEffect(cols) { paneState = cols }
            Photos()
          }
          Destination.PLAYER -> {
            val player = "player=${if (tabletop) "tabletop" else "stacked"}"
            LaunchedEffect(player) { paneState = player }
            Player(tabletop = tabletop, layoutInfo = layoutInfo)
          }
        }
      }
    }
  }
}

@Composable
private fun StatusStrip(state: String) {
  Text(
    state,
    modifier =
      Modifier.fillMaxWidth()
        .background(Color(0xFF263238))
        .padding(horizontal = 8.dp, vertical = 4.dp),
    color = Color.White,
    fontSize = 11.sp,
    lineHeight = 13.sp,
  )
}

private val mails =
  List(24) { i ->
    val senders = listOf("Ada", "Grace", "Linus", "Margaret", "Alan", "Barbara")
    Triple(
      senders[i % senders.size],
      "Message ${i + 1}: ${listOf("Lunch?", "Build is green", "Fold test", "Release notes", "Re: review", "Tablet layout")[i % 6]}",
      "This is the body of message ${i + 1}. On a phone it opens full screen; on a foldable or " +
        "tablet it sits beside the list, and the selection survives a resize or a fold.",
    )
  }

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
private fun Inbox(onPanes: (String) -> Unit) {
  val navigator = rememberListDetailPaneScaffoldNavigator<Int>()
  val scope = rememberCoroutineScope()
  val selected = navigator.currentDestination?.contentKey
  val listShown =
    navigator.scaffoldValue[ListDetailPaneScaffoldRole.List] == PaneAdaptedValue.Expanded
  val detailShown =
    navigator.scaffoldValue[ListDetailPaneScaffoldRole.Detail] == PaneAdaptedValue.Expanded
  val panes = listOf(listShown, detailShown).count { it }
  val shown =
    listOfNotNull("list".takeIf { listShown }, "detail".takeIf { detailShown }).joinToString("+")
  LaunchedEffect(panes, shown, selected) {
    onPanes("panes=$panes($shown) selected=${selected ?: "none"}")
  }

  NavigableListDetailPaneScaffold(
    navigator = navigator,
    listPane = {
      AnimatedPane {
        LazyColumn(Modifier.fillMaxSize()) {
          items(mails.indices.toList()) { i ->
            val (from, subject, _) = mails[i]
            ListItem(
              headlineContent = { Text(subject) },
              supportingContent = { Text(from) },
              modifier =
                Modifier.clickable {
                    scope.launch { navigator.navigateTo(ListDetailPaneScaffoldRole.Detail, i) }
                  }
                  .background(if (i == selected) Color(0xFFE3F2FD) else Color.Transparent),
            )
            HorizontalDivider()
          }
        }
      }
    },
    detailPane = {
      AnimatedPane {
        val i = selected
        Surface(Modifier.fillMaxSize(), color = Color(0xFFF5F5F5)) {
          if (i == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
              Text("Select a message")
            }
          } else {
            Column(Modifier.padding(24.dp)) {
              Text(mails[i].second, style = MaterialTheme.typography.headlineSmall)
              Text("From ${mails[i].first}", style = MaterialTheme.typography.labelLarge)
              Spacer(Modifier.height(16.dp))
              Text(mails[i].third)
            }
          }
        }
      }
    },
  )
}

private fun photoColumns(widthDp: Int): Int = (widthDp / 120).coerceAtLeast(1)

@Composable
private fun Photos() {
  val colors =
    listOf(
      0xFFEF5350,
      0xFFAB47BC,
      0xFF5C6BC0,
      0xFF29B6F6,
      0xFF26A69A,
      0xFF9CCC65,
      0xFFFFCA28,
      0xFFFF7043,
    )
  LazyVerticalGrid(
    columns = GridCells.Adaptive(minSize = 120.dp),
    modifier = Modifier.fillMaxSize().padding(4.dp),
    horizontalArrangement = Arrangement.spacedBy(4.dp),
    verticalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    itemsIndexed(List(60) { it }) { i, _ ->
      Box(
        Modifier.aspectRatio(1f)
          .background(Color(colors[i % colors.size]), RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center,
      ) {
        Text("${i + 1}", color = Color.White, fontWeight = FontWeight.Bold)
      }
    }
  }
}

/**
 * A video player: in tabletop (a horizontal half-opened fold) the picture sits above the fold and
 * the controls below it, as on a laptop-shaped foldable; otherwise the controls follow the picture.
 */
@Composable
private fun Player(tabletop: Boolean, layoutInfo: WindowLayoutInfo?) {
  val density = LocalDensity.current
  val fold = layoutInfo?.displayFeatures?.filterIsInstance<FoldingFeature>()?.firstOrNull()
  if (tabletop && fold != null) {
    // The fold's bounds are in window pixels; split the column at the fold's top edge.
    val foldTopDp = with(density) { fold.bounds.top.toDp() }
    Column(Modifier.fillMaxSize()) {
      Box(Modifier.fillMaxWidth().height(foldTopDp - 40.dp)) { Picture() }
      Spacer(Modifier.height(with(density) { fold.bounds.height().toDp() } + 24.dp))
      Controls(Modifier.weight(1f))
    }
  } else {
    Column(Modifier.fillMaxSize()) {
      Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) { Picture() }
      Controls(Modifier.weight(1f))
    }
  }
}

@Composable
private fun Picture() {
  Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
    Text("▶  Big Buck Bunny", color = Color.White, fontSize = 20.sp)
  }
}

@Composable
private fun Controls(modifier: Modifier) {
  Column(
    modifier.fillMaxWidth().background(Color(0xFFECEFF1)).padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Text("00:42 / 09:56", style = MaterialTheme.typography.titleMedium)
    Box(Modifier.fillMaxWidth().height(6.dp).background(Color(0xFFB0BEC5))) {
      Box(Modifier.fillMaxWidth(0.07f).height(6.dp).background(Color(0xFF1E88E5)))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      Button(onClick = {}) { Text("⏮") }
      Button(onClick = {}) { Text("⏸ Pause") }
      Button(onClick = {}) { Text("⏭") }
    }
  }
}
