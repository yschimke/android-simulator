package ee.schimke.composeai.samples.inspected

import android.app.Application

/** Opens a database as it starts, on the main thread: one place, and many reads of the disk. */
class InspectedApp : Application() {
  override fun onCreate() {
    super.onCreate()
    openOrCreateDatabase("starts.db", MODE_PRIVATE, null).use {
      it.execSQL("CREATE TABLE IF NOT EXISTS starts (at INTEGER)")
      it.execSQL("INSERT INTO starts VALUES (1)")
    }
  }
}
