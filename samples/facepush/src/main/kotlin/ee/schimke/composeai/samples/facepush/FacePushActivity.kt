package ee.schimke.composeai.samples.facepush

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.Gravity
import android.widget.TextView
import androidx.wear.watchfacepush.WatchFacePushManager
import androidx.wear.watchfacepush.WatchFacePushManager.WatchFaceDetails
import androidx.wear.watchfacepush.WatchFacePushManagerFactory
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Does with Watch Face Push what `facepush:OP?apk=FILE&slot=ID&token=TOKEN&face=PACKAGE` asks, and
 * says how it went on the screen and in the log.
 */
class FacePushActivity : Activity() {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
  private val push by lazy { WatchFacePushManagerFactory.createWatchFacePushManager(this) }
  private lateinit var text: TextView

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    text = TextView(this).apply { gravity = Gravity.CENTER }
    setContentView(text)
    handle(intent)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    handle(intent)
  }

  override fun onDestroy() {
    scope.cancel()
    super.onDestroy()
  }

  private fun handle(intent: Intent) {
    val asked =
      intent.data?.takeIf { it.isOpaque }?.let { Uri.parse("ask://${it.schemeSpecificPart}") }
    val op = asked?.host ?: "list"
    scope.launch {
      val said =
        try {
          run(op) { asked?.getQueryParameter(it).orEmpty() }
        } catch (e: Exception) {
          "${e.javaClass.simpleName} ${code(e)}"
        }
      text.text = "$op: $said"
      Log.i("FacePush", "$op: $said")
    }
  }

  private suspend fun run(op: String, value: (String) -> String): String =
    when (op) {
      "list" ->
        push.listWatchFaces().let { all ->
          "${all.installedWatchFaceDetails.map(::told)}, ${all.remainingSlotCount} free"
        }
      "add" -> told(open(value("apk")).use { push.addWatchFace(it, value("token")) })
      "update" ->
        told(open(value("apk")).use { push.updateWatchFace(value("slot"), it, value("token")) })
      "remove" -> push.removeWatchFace(value("slot")).let { "done" }
      "activate" -> push.setWatchFaceAsActive(value("slot")).let { "done" }
      "active" -> "${push.isWatchFaceActive(value("face"))}"
      else -> "no such thing"
    }

  private fun told(face: WatchFaceDetails) =
    "${face.slotId} ${face.packageName} ${face.versionCode} " +
      face.getMetaData("ee.schimke.composeai.samples.COLOR")()

  private fun open(path: String) =
    ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY)

  private fun code(e: Exception) =
    when (e) {
      is WatchFacePushManager.AddWatchFaceException -> e.errorCode
      is WatchFacePushManager.UpdateWatchFaceException -> e.errorCode
      is WatchFacePushManager.RemoveWatchFaceException -> e.errorCode
      is WatchFacePushManager.SetWatchFaceAsActiveException -> e.errorCode
      is WatchFacePushManager.IsWatchFaceActiveException -> e.errorCode
      is WatchFacePushManager.ListWatchFacesException -> e.errorCode
      else -> e.message
    }
}
