package ee.schimke.composeai.samples.inspected

import android.app.Application
import android.content.Context
import android.provider.Settings

/**
 * Reads the device's id before anything else, and opens a database as it starts, on the main thread:
 * one place, and many reads of the disk.
 */
class InspectedApp : Application() {
  override fun attachBaseContext(base: Context) {
    super.attachBaseContext(base)
    Settings.Secure.getString(base.contentResolver, Settings.Secure.ANDROID_ID)
  }

  override fun onCreate() {
    super.onCreate()
    openOrCreateDatabase("starts.db", MODE_PRIVATE, null).use {
      it.execSQL("CREATE TABLE IF NOT EXISTS starts (at INTEGER)")
      it.execSQL("INSERT INTO starts VALUES (1)")
    }
  }
}
