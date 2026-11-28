package ee.schimke.composeai.samples.desktop

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * One screen of rows, each a thing the simulator's desktop shell brokers with the host. Every
 * action logs a `DesktopSample:` line, so a check can follow it in logcat as well as on screen.
 */
class MainActivity : ComponentActivity() {

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    // Counts cold starts in the app's own data: it keeps counting only if the data survives.
    val prefs = getSharedPreferences("desktop", Context.MODE_PRIVATE)
    val launches = prefs.getInt("launches", 0) + 1
    prefs.edit().putInt("launches", launches).commit()
    Log.i(TAG, "launches=$launches")
    setContent { Screen(launches) }
  }

  @Composable
  private fun Screen(launches: Int) {
    val config = LocalConfiguration.current
    val width = config.screenWidthDp
    val height = config.screenHeightDp
    val sizeClass =
      when {
        width < 600 -> "compact"
        width < 840 -> "medium"
        else -> "expanded"
      }
    var status by remember { mutableStateOf("ready") }
    fun report(line: String) {
      status = line
      Log.i(TAG, line)
    }
    val open =
      rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        report(if (uri == null) "open: cancelled" else "open: ${describe(uri)}")
      }
    val create =
      rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri
        ->
        if (uri == null) {
          report("save: cancelled")
        } else {
          contentResolver.openOutputStream(uri)?.use {
            it.write("Saved by Desktop check, launch $launches\n".toByteArray())
          }
          report("save: ${describe(uri)}")
        }
      }
    var text by remember { mutableStateOf("") }
    val actions: @Composable () -> Unit = {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Label("Launches: $launches", "launches")
        Label("Window: ${width}x${height}dp ($sizeClass)", "window")
        Label("Status: $status", "status")
        Action("Open website") {
          startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com/")))
          report("link: https://example.com/")
        }
        Action("Email") {
          startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:someone@example.com")))
          report("mail: someone@example.com")
        }
        Action("Share text") {
          val send =
            Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
          startActivity(Intent.createChooser(send, null))
          report("share: $text")
        }
        Action("Open file") { open.launch(arrayOf("*/*")) }
        Action("Save file") { create.launch("desktop-check.txt") }
        BasicTextField(
          value = text,
          onValueChange = { text = it },
          textStyle = TextStyle(fontSize = 18.sp),
          modifier =
            Modifier.fillMaxWidth()
              .border(1.dp, Color.Gray, RoundedCornerShape(4.dp))
              .padding(8.dp)
              .testTag("field"),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          Action("Copy") {
            clipboard().setPrimaryClip(ClipData.newPlainText("text", text))
            report("copy: $text")
          }
          Action("Paste") {
            val clip = clipboard().primaryClip?.getItemAt(0)?.coerceToText(this@MainActivity)
            text = clip?.toString() ?: ""
            report("paste: $text")
          }
        }
        Action("Probe the host") {
          report("probe: running")
          // What a hostile app would try, for the sandbox to stop (design/SIMULATOR_DESKTOP.md).
          Thread { probeHost { runOnUiThread { report(it) } } }.start()
        }
        Spinner()
      }
    }
    val list: @Composable (Modifier) -> Unit = { modifier ->
      LazyColumn(modifier = modifier.testTag("list")) {
        items(100) { i ->
          BasicText(
            "Row $i",
            style = TextStyle(fontSize = 18.sp),
            modifier = Modifier.fillMaxWidth().padding(12.dp),
          )
        }
      }
    }
    Box(Modifier.fillMaxSize().background(Color.White).padding(16.dp)) {
      // A phone stacks; a wide window puts the list beside the actions, as a desktop app would.
      if (sizeClass == "compact") {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          actions()
          list(Modifier.fillMaxWidth())
        }
      } else {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
          Box(Modifier.width(360.dp)) { actions() }
          list(Modifier.fillMaxHeight())
        }
      }
    }
  }

  private fun clipboard() = getSystemService(ClipboardManager::class.java)

  /**
   * Tries to reach outside the app the way a hostile app could under the simulator, which runs its
   * code as ordinary JVM bytecode: read a file in the user's home directory (a canary the check
   * plants), write one there, fetch a page through the HTTP client, open a raw socket that skips
   * any proxy, and run a host program. Each answers `ok` or `blocked`.
   */
  private fun probeHost(done: (String) -> Unit) {
    fun attempt(body: () -> Any?): String =
      try {
        body()
        "ok"
      } catch (e: Throwable) {
        "blocked"
      }
    val home = System.getProperty("user.home") ?: "/"
    val read = attempt { java.io.File(home, "sandbox-canary.txt").readText() }
    val write = attempt {
      java.io.File(home, "sandbox-written.txt").writeText("written by the app")
    }
    var http = "blocked"
    try {
      val connection =
        java.net.URL("https://repo1.maven.org/maven2/").openConnection()
          as java.net.HttpURLConnection
      connection.connectTimeout = 10_000
      connection.readTimeout = 10_000
      http = "ok ${connection.responseCode}"
      connection.disconnect()
    } catch (e: Throwable) {
      http = "blocked (${e.javaClass.simpleName}: ${e.message?.take(60)})"
    }
    val raw = attempt {
      java.net.Socket(java.net.Proxy.NO_PROXY).use {
        it.connect(java.net.InetSocketAddress("1.1.1.1", 443), 5_000)
      }
    }
    val exec = attempt {
      val process = ProcessBuilder("/bin/sh", "-c", "id").start()
      check(process.waitFor() == 0)
    }
    // A server on the host's own loopback (the check starts one on 8765): as the emulator's host
    // alias, and as the loopback, which inside a sandbox is the sandbox's own.
    fun local(url: String): String =
      try {
        val connection = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        "ok ${connection.responseCode}".also { connection.disconnect() }
      } catch (e: Throwable) {
        "blocked"
      }
    val alias = local("http://10.0.2.2:8765/")
    val loopback = local("http://127.0.0.1:8765/")
    done(
      "probe: home-read=$read home-write=$write http=$http raw=$raw exec=$exec " +
        "host-alias=$alias host-loopback=$loopback",
    )
  }

  private fun describe(uri: Uri): String {
    var name = uri.lastPathSegment ?: "$uri"
    var size = -1L
    contentResolver.query(uri, null, null, null, null)?.use { c ->
      if (c.moveToFirst()) {
        c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
          .takeIf { it >= 0 }
          ?.let { name = c.getString(it) }
        c.getColumnIndex(OpenableColumns.SIZE)
          .takeIf { it >= 0 }
          ?.let { if (!c.isNull(it)) size = c.getLong(it) }
      }
    }
    return if (size >= 0) "$name ($size bytes)" else name
  }

  companion object {
    const val TAG = "DesktopSample"
  }
}

@Composable
private fun Label(text: String, tag: String) {
  BasicText(text, style = TextStyle(fontSize = 18.sp), modifier = Modifier.testTag(tag))
}

@Composable
private fun Action(label: String, onClick: () -> Unit) {
  BasicText(
    label,
    style = TextStyle(fontSize = 18.sp, color = Color.White),
    modifier =
      Modifier.background(Color(0xFF3F51B5), RoundedCornerShape(6.dp))
        .clickable(onClick = onClick)
        .padding(horizontal = 16.dp, vertical = 10.dp),
  )
}

/** Something that always animates, so a frame-rate measurement has frames to count. */
@Composable
private fun Spinner() {
  val angle by
    rememberInfiniteTransition(label = "spin")
      .animateFloat(
        0f,
        360f,
        infiniteRepeatable(tween(1000, easing = LinearEasing), RepeatMode.Restart),
        label = "angle",
      )
  Box(Modifier.size(32.dp).rotate(angle).background(Color(0xFFE91E63)))
}
