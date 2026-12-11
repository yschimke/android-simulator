package ee.schimke.composeai.samples.debugtools

import android.app.Application
import android.os.StrictMode
import android.util.Log
import com.chuckerteam.chucker.api.ChuckerCollector
import com.chuckerteam.chucker.api.ChuckerInterceptor
import com.chuckerteam.chucker.api.RetentionManager
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor

/**
 * Turns on StrictMode and builds the one OkHttp client, with Chucker's interceptor and OkHttp's
 * logging interceptor as application interceptors. LeakCanary installs itself (debug builds).
 */
class DebugToolsApp : Application() {
  lateinit var client: OkHttpClient
    private set

  override fun onCreate() {
    super.onCreate()
    StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectAll().penaltyLog().build())
    StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder().detectAll().penaltyLog().build())

    val collector =
      ChuckerCollector(
        context = this,
        showNotification = true,
        retentionPeriod = RetentionManager.Period.ONE_HOUR,
      )
    client =
      OkHttpClient.Builder()
        .addInterceptor(
          ChuckerInterceptor.Builder(this)
            .collector(collector)
            .redactHeaders("Authorization")
            .alwaysReadResponseBody(true)
            .build(),
        )
        .addInterceptor(
          HttpLoggingInterceptor { Log.i("OkHttp", it) }
            .apply {
              level = HttpLoggingInterceptor.Level.BODY
              redactHeader("Authorization")
            },
        )
        .build()
  }
}
