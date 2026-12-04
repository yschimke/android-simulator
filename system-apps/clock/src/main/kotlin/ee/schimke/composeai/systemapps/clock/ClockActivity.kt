package ee.schimke.composeai.systemapps.clock

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.AlarmClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.format.TextStyle
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * The clock's screen: its alarms, each with a switch, and its running timers, counting down. It
 * opens from the launcher, for `SHOW_ALARMS` and `SHOW_TIMERS`, and after a change that asked for
 * the clock's UI ([HandleApiCalls]).
 */
class ClockActivity : ComponentActivity() {

  private var tab by mutableIntStateOf(TAB_ALARMS)

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    tab = tabFor(intent)
    ClockStore.ensureChannel(this)
    if (
      Build.VERSION.SDK_INT >= 33 &&
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
          PackageManager.PERMISSION_GRANTED
    ) {
      requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
    }
    val store = ClockStore(this)
    setContent { MaterialTheme { Clock(store, tab) { tab = it } } }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    tab = tabFor(intent)
  }

  private fun tabFor(intent: Intent?): Int =
    when {
      intent?.action == AlarmClock.ACTION_SHOW_TIMERS -> TAB_TIMERS
      intent?.hasExtra(EXTRA_TAB) == true -> intent.getIntExtra(EXTRA_TAB, TAB_ALARMS)
      else -> TAB_ALARMS
    }

  companion object {
    const val EXTRA_TAB = "tab"
    const val TAB_ALARMS = 0
    const val TAB_TIMERS = 1
  }
}

/** The clock's screen, kept in step with [store]. */
@Composable
private fun Clock(store: ClockStore, tab: Int, onTab: (Int) -> Unit) {
  var alarms by remember { mutableStateOf(store.alarms()) }
  var timers by remember { mutableStateOf(store.timers()) }
  DisposableEffect(store) {
    val handle = store.watch {
      alarms = store.alarms()
      timers = store.timers()
    }
    onDispose { store.stop(handle) }
  }
  var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
  // Ticks only while the timers count down on screen.
  LaunchedEffect(tab) {
    while (tab == ClockActivity.TAB_TIMERS) {
      now = System.currentTimeMillis()
      delay(TICK_MS)
    }
  }
  var adding by remember { mutableStateOf(false) }
  ClockScreen(
    tab = tab,
    alarms = alarms,
    timers = timers,
    now = now,
    actions =
      ClockActions(
        onTab = onTab,
        onAddAlarm = { adding = true },
        onDeleteAlarm = store::delete,
        onAlarmEnabled = store::setEnabled,
        onDismissTimer = { timer -> store.dismissTimers { it.id == timer.id } },
        onStartTimer = { store.startTimer(it, "") },
      ),
  )
  if (adding) {
    AddAlarm(
      onDone = { hour, minutes ->
        store.setAlarm(hour, minutes, "", emptySet())
        adding = false
      },
      onCancel = { adding = false },
    )
  }
}

/** What the clock's screen asks of the clock. */
internal class ClockActions(
  val onTab: (Int) -> Unit = {},
  val onAddAlarm: () -> Unit = {},
  val onDeleteAlarm: (Alarm) -> Unit = {},
  val onAlarmEnabled: (Alarm, Boolean) -> Unit = { _, _ -> },
  val onDismissTimer: (Timer) -> Unit = {},
  val onStartTimer: (Int) -> Unit = {},
)

/** The clock's screen: [tab]'s list of [alarms] or [timers], the timers counting down to [now]. */
@Composable
internal fun ClockScreen(
  tab: Int,
  alarms: List<Alarm>,
  timers: List<Timer>,
  now: Long,
  actions: ClockActions = ClockActions(),
) {
  Scaffold { padding ->
    Column(Modifier.padding(padding).fillMaxSize()) {
      TabRow(selectedTabIndex = tab) {
        Tab(
          selected = tab == ClockActivity.TAB_ALARMS,
          onClick = { actions.onTab(ClockActivity.TAB_ALARMS) },
        ) {
          Text("Alarms", Modifier.padding(16.dp))
        }
        Tab(
          selected = tab == ClockActivity.TAB_TIMERS,
          onClick = { actions.onTab(ClockActivity.TAB_TIMERS) },
        ) {
          Text("Timers", Modifier.padding(16.dp))
        }
      }
      if (tab == ClockActivity.TAB_ALARMS) Alarms(alarms, actions) else Timers(timers, now, actions)
    }
  }
}

@Composable
private fun Alarms(alarms: List<Alarm>, actions: ClockActions) {
  LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
    if (alarms.isEmpty()) item { Text("No alarms", Modifier.padding(vertical = 24.dp)) }
    items(alarms, key = { it.id }) { alarm ->
      Row(
        Modifier.fillMaxWidth().padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(Modifier.weight(1f)) {
          Text(alarm.time, style = MaterialTheme.typography.headlineMedium)
          Text(describe(alarm), style = MaterialTheme.typography.bodyMedium)
        }
        TextButton(onClick = { actions.onDeleteAlarm(alarm) }) { Text("Delete") }
        Switch(checked = alarm.enabled, onCheckedChange = { actions.onAlarmEnabled(alarm, it) })
      }
    }
    item { TextButton(onClick = actions.onAddAlarm) { Text("Add alarm") } }
  }
}

private fun describe(alarm: Alarm): String {
  val days =
    if (alarm.days.isEmpty()) "Once"
    else
      alarm.days.sorted().joinToString(" ") {
        it.getDisplayName(TextStyle.SHORT, Locale.getDefault())
      }
  val snoozed = if (alarm.snoozedUntil != null) " · snoozed" else ""
  return listOf(alarm.label, days).filter { it.isNotEmpty() }.joinToString(" · ") + snoozed
}

@Composable
private fun Timers(timers: List<Timer>, now: Long, actions: ClockActions) {
  LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
    if (timers.isEmpty()) item { Text("No timers", Modifier.padding(vertical = 24.dp)) }
    items(timers, key = { it.id }) { timer ->
      val left = ((timer.endsAt - now).coerceAtLeast(0) + 999) / 1000
      Row(
        Modifier.fillMaxWidth().padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(Modifier.weight(1f)) {
          Text(
            if (left == 0L) "Time's up"
            else "%d:%02d:%02d".format(left / 3600, left / 60 % 60, left % 60),
            style = MaterialTheme.typography.headlineMedium,
          )
          Text(timer.label.ifEmpty { "${timer.lengthSeconds} s timer" })
        }
        TextButton(onClick = { actions.onDismissTimer(timer) }) { Text("Dismiss") }
      }
    }
    item {
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((label, seconds) in listOf("1 min" to 60, "5 min" to 300, "10 min" to 600)) {
          TextButton(onClick = { actions.onStartTimer(seconds) }) { Text(label) }
        }
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AddAlarm(onDone: (Int, Int) -> Unit, onCancel: () -> Unit) {
  val state = rememberTimePickerState(initialHour = 7, initialMinute = 0, is24Hour = true)
  AlertDialog(
    onDismissRequest = onCancel,
    confirmButton = { TextButton(onClick = { onDone(state.hour, state.minute) }) { Text("Set") } },
    dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } },
    text = {
      Column {
        TimePicker(state = state)
        Spacer(Modifier.width(8.dp))
      }
    },
  )
}

private const val TICK_MS = 1000L
