package ee.schimke.composeai.simulator

import android.app.Activity
import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import de.infix.testBalloon.integration.robolectric.RobolectricTestSuiteContent
import kotlin.test.assertEquals
import org.json.JSONObject
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment

private fun Context.setAlarm(action: String, inMs: Long) {
  val operation = PendingIntent.getBroadcast(this, 0, Intent(action), PendingIntent.FLAG_IMMUTABLE)
  getSystemService(AlarmManager::class.java)
    .set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + inMs, operation)
}

internal class AlarmsTests :
  RobolectricTestSuiteContent({
    test("an alarm set through any context is listed once, the soonest first") {
      val app: Application = RuntimeEnvironment.getApplication()
      val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
      // Each context has an AlarmManager of its own.
      app.setAlarm("later", inMs = 60_000)
      activity.setAlarm("sooner", inMs = 30_000)

      val alarms = Alarms(app, Protocol.create(), null, null).command(JSONObject())
      val list = alarms.getJSONArray("alarms")
      assertEquals(
        listOf("sooner", "later"),
        (0 until list.length()).map {
          list.getJSONObject(it).getJSONObject("intent").getString("action")
        },
      )
    }
  })
