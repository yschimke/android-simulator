package ee.schimke.composeai.samples.inspected

import android.app.Activity
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.StrictMode
import android.widget.TextView
import com.android.tracker.Tracker
import java.io.File

/**
 * `inspected://fault?leak=1&strict=slow|context|unclosed|own&reads=1&send=1&data=1`. `leak` keeps
 * the activity in a static, so it is still held once it is closed. `slow` makes one slow call three
 * times and says so (`StrictMode.noteSlowCall`); `context` asks the application for the window
 * manager, which wants an activity; `unclosed` opens a file and a query and closes neither; `own`
 * sets policies of the app's own. `reads` has [Tracker] ask for personal data twice, and `send` has
 * it log the clipboard, keep the device's id hashed in a file, and send both to its host. `data`
 * keeps two databases open, holds a transaction on one for a second and a half with the main thread
 * free, and notes in the preferences `heard` what the listener of `settings` hears, and on which
 * thread.
 */
class FaultActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    if (intent.data?.getQueryParameter("leak") == "1") held += this
    when (intent.data?.getQueryParameter("strict")) {
      "slow" -> repeat(3) { slow() }
      "context" -> applicationContext.getSystemService(WINDOW_SERVICE)
      "unclosed" -> unclosed()
      "own" -> {
        StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.LAX)
        StrictMode.setVmPolicy(StrictMode.VmPolicy.LAX)
      }
    }
    if (intent.data?.getQueryParameter("reads") == "1") repeat(2) { Tracker.read(this) }
    if (intent.data?.getQueryParameter("send") == "1") Tracker.send(this)
    if (intent.data?.getQueryParameter("data") == "1") data()
    setContentView(TextView(this).apply { text = "Fault" })
  }

  private fun slow() {
    StrictMode.noteSlowCall("a slow call of the app")
  }

  private fun unclosed() {
    val file = File(cacheDir, "unclosed").apply { writeText("x") }
    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    openOrCreateDatabase("unclosed.db", MODE_PRIVATE, null).rawQuery("SELECT 1", null).moveToFirst()
  }

  private fun data() {
    databases += SQLiteDatabase.create(null).apply { execSQL("CREATE TABLE only (here TEXT)") }
    val live = openOrCreateDatabase("live.db", MODE_ENABLE_WRITE_AHEAD_LOGGING, null)
    databases += live
    live.execSQL("CREATE TABLE IF NOT EXISTS held (n INTEGER)")
    live.beginTransaction()
    live.execSQL("INSERT INTO held VALUES (1)")
    Handler(Looper.getMainLooper())
      .postDelayed(
        {
          live.setTransactionSuccessful()
          live.endTransaction()
        },
        1_500,
      )
    val heard = getSharedPreferences("heard", MODE_PRIVATE)
    listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
      heard.edit().putBoolean("$key", Looper.myLooper() == Looper.getMainLooper()).commit()
    }
    getSharedPreferences("settings", MODE_PRIVATE)
      .registerOnSharedPreferenceChangeListener(listener)
  }

  private companion object {
    val held = mutableListOf<Activity>()
    val databases = mutableListOf<SQLiteDatabase>()
    /** Preferences hold theirs weakly. */
    var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
  }
}
