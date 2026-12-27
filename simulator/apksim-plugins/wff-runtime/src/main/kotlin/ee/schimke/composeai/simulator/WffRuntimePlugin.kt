package ee.schimke.composeai.simulator

import android.app.Application
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.res.Resources
import android.os.IBinder
import androidx.wear.watchface.control.WatchFaceControlService
import dev.apksim.plugin.ApksimPlugin
import dev.apksim.plugin.PluginContext

/**
 * Puts the simulator's Watch Face Format runtime on apksim's watch, a package of its own as the
 * runtime on a real watch is. `watchface show FACE.apk` finds it by the category of its service.
 */
class WffRuntimePlugin : ApksimPlugin {
  private val created = mutableListOf<Service>()

  override fun onInstall(context: PluginContext) {
    val app = context.application()
    val info =
      PackageInfo().apply {
        packageName = PACKAGE
        applicationInfo =
          ApplicationInfo(app.applicationInfo).apply {
            packageName = PACKAGE
            processName = PACKAGE
            metaData = null
          }
      }
    context.addPackage(info, emptyList())
    val own = RuntimeApplication(app, info.applicationInfo!!)
    context.addService<WffRuntimeService>(own) {
      it.hasCategory(RUNTIME_CATEGORY) && (it.`package` ?: PACKAGE) == PACKAGE
    }
    context.addService<WatchFaceControlService>(own) {
      it.action == CONTROL_ACTION && it.`package` == PACKAGE
    }
  }

  private inline fun <reified T : Service> PluginContext.addService(
    own: Application,
    crossinline matches: (Intent) -> Boolean,
  ) {
    val name = ComponentName(PACKAGE, T::class.java.name)
    val service by lazy(LazyThreadSafetyMode.NONE) { create(T::class.java, own) }
    addBoundService(name, { it.component == name || matches(it) }, { service.onBind(it) })
  }

  /** As ActivityThread creates a service. */
  private fun create(type: Class<out Service>, own: Application): Service {
    val service = type.getDeclaredConstructor().newInstance()
    val thread = Class.forName("android.app.ActivityThread", false, Service::class.java.classLoader)
    Service::class
      .java
      .getMethod(
        "attach",
        Context::class.java,
        thread,
        String::class.java,
        IBinder::class.java,
        Application::class.java,
        Any::class.java,
      )
      .invoke(
        service,
        own,
        thread.getMethod("currentActivityThread").invoke(null),
        type.name,
        null,
        own,
        null,
      )
    service.onCreate()
    created += service
    return service
  }

  override fun close() {
    created.forEach { it.onDestroy() }
    created.clear()
  }

  /** The runtime's own identity and classes. */
  private class RuntimeApplication(app: Application, private val info: ApplicationInfo) :
    Application() {
    init {
      ContextWrapper::class
        .java
        .getDeclaredMethod("attachBaseContext", Context::class.java)
        .apply { isAccessible = true }
        .invoke(this, app.baseContext)
    }

    private val texts = RuntimeResources(app.resources)

    override fun getResources(): Resources = texts

    override fun getPackageName(): String = PACKAGE

    override fun getApplicationInfo() = info

    override fun getApplicationContext(): Context = this

    override fun getClassLoader(): ClassLoader = WffRuntimePlugin::class.java.classLoader!!
  }

  private companion object {
    const val PACKAGE = "ee.schimke.composeai.simulator.wff"
    const val RUNTIME_CATEGORY =
      "com.google.android.wearable.watchface.category.RUNTIME_WATCH_FACE_SERVICE"
    const val CONTROL_ACTION = "com.google.android.wearable.action.WATCH_FACE_CONTROL"
  }
}
