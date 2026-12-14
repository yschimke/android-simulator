package ee.schimke.composeai.samples.redraw

import android.os.Bundle
import android.os.SystemClock
import android.os.Trace
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "RedrawSample"

/**
 * Two screens: a list of conferences, and a conference's sessions under a "Bookmarked Sessions"
 * header. The header first draws as plain text; a design for it loads in the background (real file
 * I/O, about a second, in a `redraw:load-design` trace section), then replaces it, taller, so the
 * sessions below jump. While it loads a spinner turns and every other frame is slow. The load races
 * `withTimeoutOrNull(1_000)` on the main dispatcher, and logs which won with both clocks' elapsed
 * time.
 */
class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContent {
      MaterialTheme {
        var open by remember { mutableStateOf<String?>(null) }
        val conference = open
        if (conference == null) Conferences { open = it } else Sessions(conference)
      }
    }
  }
}

@Composable
private fun Conferences(onOpen: (String) -> Unit) {
  LazyColumn(Modifier.fillMaxSize()) {
    items(listOf("droidcon London 2026", "KotlinConf 2026", "Android Makers 2026")) { name ->
      Text(
        name,
        Modifier.fillMaxWidth().clickable { onOpen(name) }.padding(16.dp),
        style = MaterialTheme.typography.titleMedium,
      )
    }
  }
}

@Composable
private fun Sessions(conference: String) {
  var designed by remember { mutableStateOf(false) }
  LaunchedEffect(conference) {
    val wall = System.nanoTime()
    val uptime = SystemClock.uptimeMillis()
    // On the main dispatcher, as a ViewModel's scope runs it: its timeout is a Handler message,
    // on the main looper's clock. (Compose's own dispatcher times a delay on the wall clock.)
    val loaded =
      withContext(Dispatchers.Main) {
        withTimeoutOrNull(1_000) { withContext(Dispatchers.IO) { loadDesign() } }
      }
    val wallMs = (System.nanoTime() - wall) / 1_000_000
    val uptimeMs = SystemClock.uptimeMillis() - uptime
    Log.i(
      TAG,
      "design ${if (loaded == null) "timed out" else "loaded"} after ${wallMs}ms wall, " +
        "${uptimeMs}ms uptime",
    )
    // The design arrives either way, as a server-driven one would from its cache.
    designed = true
  }
  if (!designed) {
    // A heavy first screen: every other frame takes 40 ms of the main thread, as a large
    // composition does, while the design loads.
    LaunchedEffect(Unit) {
      var frame = 0
      while (isActive) {
        withFrameNanos {}
        if (frame++ % 2 == 0) {
          val until = System.nanoTime() + 40_000_000
          while (System.nanoTime() < until) {}
        }
      }
    }
  }
  SessionList(conference, designed)
}

/** A conference's sessions under the header: plain text and a spinner, or the loaded design. */
@Composable
private fun SessionList(conference: String, designed: Boolean) {
  LazyColumn(Modifier.fillMaxSize()) {
    item {
      if (designed) {
        Column(
          Modifier.fillMaxWidth()
            .height(160.dp)
            .background(Color(0xFF3949AB))
            .padding(16.dp)
            .testTag("livery:section:bookmarks"),
        ) {
          Text("Bookmarked", color = Color.White, style = MaterialTheme.typography.headlineSmall)
        }
      } else {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
          Text("Bookmarked Sessions", style = MaterialTheme.typography.titleMedium)
          CircularProgressIndicator()
        }
      }
    }
    items((1..12).map { "$conference session $it" }) { session ->
      Text(session, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp))
    }
  }
}

@Preview(name = "Conferences", widthDp = 360, heightDp = 640, showBackground = true)
@Composable
private fun ConferencesPreview() {
  MaterialTheme { Conferences {} }
}

@Preview(name = "Sessions, design loading", widthDp = 360, heightDp = 640, showBackground = true)
@Composable
private fun SessionsLoadingPreview() {
  MaterialTheme { SessionList("droidcon London 2026", designed = false) }
}

@Preview(name = "Sessions, design loaded", widthDp = 360, heightDp = 640, showBackground = true)
@Composable
private fun SessionsDesignedPreview() {
  MaterialTheme { SessionList("droidcon London 2026", designed = true) }
}

/** About a second of real work: writes and reads back a file, then sleeps out the rest. */
private fun loadDesign(): String {
  Trace.beginSection("redraw:load-design")
  try {
    val start = System.nanoTime()
    val file = File.createTempFile("design", ".json")
    file.writeText("{\"section\":\"bookmarks\"}".repeat(10_000))
    val text = file.readText()
    file.delete()
    val left = 900 - (System.nanoTime() - start) / 1_000_000
    if (left > 0) Thread.sleep(left)
    return text.take(24)
  } finally {
    Trace.endSection()
  }
}
