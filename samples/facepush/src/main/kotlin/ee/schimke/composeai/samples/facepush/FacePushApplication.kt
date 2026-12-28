package ee.schimke.composeai.samples.facepush

import android.app.Application
import android.util.Log
import androidx.wear.watchfacepush.WatchFacePushManagerFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Asks as the app starts whether its face is the watch's, as an app that keeps one up to date. */
class FacePushApplication : Application() {
  override fun onCreate() {
    super.onCreate()
    CoroutineScope(Dispatchers.Default).launch {
      val push = WatchFacePushManagerFactory.createWatchFacePushManager(this@FacePushApplication)
      val said = runCatching { push.isWatchFaceActive("$packageName.watchfacepush.dot") }
      Log.i("FacePush", "start: ${said.getOrElse { it.toString() }}")
    }
  }
}
