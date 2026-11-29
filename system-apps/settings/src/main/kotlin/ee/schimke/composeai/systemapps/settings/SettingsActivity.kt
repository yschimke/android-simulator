package ee.schimke.composeai.systemapps.settings

import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Settings' screens, one activity for every `Settings.ACTION_*` an app opens ([Screen.of]): the
 * home list, the installed apps, an app's details and its notification settings, the permission
 * requests an app makes of Settings, and any other screen by its title.
 *
 * A request's answer is its result code only: allowing one returns `RESULT_OK`, backing out
 * `RESULT_CANCELED`. The permission or setting it asks about is the asking app's simulator's, in
 * another process, which this app cannot change, as no app but the system can on a device.
 */
class SettingsActivity : ComponentActivity() {

  private var stack by mutableStateOf(listOf<Screen>())

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    stack = listOf(Screen.of(intent))
    setContent {
      MaterialTheme {
        // Back pops a screen this activity opened itself; on the first, it finishes as usual.
        BackHandler(enabled = stack.size > 1) { stack = stack.dropLast(1) }
        Settings(stack.last(), ::open, ::answer)
      }
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    stack = listOf(Screen.of(intent))
  }

  private fun open(screen: Screen) {
    stack = stack + screen
  }

  private fun answer(allowed: Boolean) {
    setResult(if (allowed) RESULT_OK else RESULT_CANCELED)
    finish()
  }
}

/** A screen of Settings, as the intent that opened it names it. */
sealed interface Screen {
  val title: String

  data object Home : Screen {
    override val title = "Settings"
  }

  data object Apps : Screen {
    override val title = "Apps"
  }

  data class AppInfo(val packageName: String) : Screen {
    override val title = "App info"
  }

  data class Notifications(val packageName: String?, val channel: String?) : Screen {
    override val title = if (channel != null) "Notification category" else "Notifications"
  }

  /** A screen that asks the user to allow something for an app, answered with a result code. */
  data class Request(override val title: String, val packageName: String?, val question: String) :
    Screen

  /** Any other screen: its title, and the intent's action, for whoever drives the device. */
  data class Named(override val title: String, val action: String) : Screen

  companion object {
    /** The screen [intent] opens. */
    fun of(intent: Intent?): Screen {
      val action = intent?.action ?: return Home
      val pkg =
        intent.data?.takeIf { it.scheme == "package" }?.schemeSpecificPart
          ?: intent.getStringExtra(Settings.EXTRA_APP_PACKAGE)
      return when (action) {
        Intent.ACTION_MAIN,
        Settings.ACTION_SETTINGS -> Home
        Settings.ACTION_APPLICATION_SETTINGS,
        Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS,
        Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS -> Apps
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS -> pkg?.let(::AppInfo) ?: Apps
        Settings.ACTION_APP_NOTIFICATION_SETTINGS -> Notifications(pkg, null)
        Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS ->
          Notifications(pkg, intent.getStringExtra(Settings.EXTRA_CHANNEL_ID))
        else ->
          REQUESTS[action]?.let { (title, question) -> Request(title, pkg, question) }
            ?: Named(TITLES[action] ?: action.substringAfterLast('.').humanized(), action)
      }
    }

    private val REQUESTS =
      mapOf(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS to
          ("Battery optimization" to "Let the app always run in the background?"),
        Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM to
          ("Alarms & reminders" to "Allow setting alarms and reminders?"),
        Settings.ACTION_MANAGE_OVERLAY_PERMISSION to
          ("Display over other apps" to "Allow display over other apps?"),
        Settings.ACTION_MANAGE_WRITE_SETTINGS to
          ("Modify system settings" to "Allow modifying system settings?"),
        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES to
          ("Install unknown apps" to "Allow installing apps from this source?"),
        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION to
          ("All files access" to "Allow access to manage all files?"),
        Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT to
          ("Full screen notifications" to "Allow full screen notifications?"),
        Settings.ACTION_REQUEST_MANAGE_MEDIA to
          ("Media management" to "Allow the app to manage media?"),
      )

    private val TITLES =
      mapOf(
        Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS to "Battery optimization",
        Settings.ACTION_BATTERY_SAVER_SETTINGS to "Battery Saver",
        Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS to "Notification read, reply & control",
        Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS to "Do Not Disturb access",
        Settings.ACTION_APP_NOTIFICATION_BUBBLE_SETTINGS to "Bubbles",
        Settings.ACTION_APP_LOCALE_SETTINGS to "App languages",
        Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS to "Open by default",
        Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION to "All files access",
        Settings.ACTION_USAGE_ACCESS_SETTINGS to "Usage access",
        Settings.ACTION_ACCESSIBILITY_SETTINGS to "Accessibility",
        Settings.ACTION_LOCATION_SOURCE_SETTINGS to "Location",
        Settings.ACTION_SECURITY_SETTINGS to "Security",
        Settings.ACTION_PRIVACY_SETTINGS to "Privacy",
        Settings.ACTION_BIOMETRIC_ENROLL to "Fingerprint & face unlock",
        Settings.ACTION_NFC_SETTINGS to "NFC",
        Settings.ACTION_VPN_SETTINGS to "VPN",
        Settings.ACTION_CAST_SETTINGS to "Cast",
        Settings.ACTION_DATE_SETTINGS to "Date & time",
        Settings.ACTION_LOCALE_SETTINGS to "Languages",
        Settings.ACTION_INPUT_METHOD_SETTINGS to "On-screen keyboard",
        Settings.ACTION_DISPLAY_SETTINGS to "Display",
        Settings.ACTION_SOUND_SETTINGS to "Sound & vibration",
        Settings.ACTION_INTERNAL_STORAGE_SETTINGS to "Storage",
        Settings.ACTION_CAPTIONING_SETTINGS to "Caption preferences",
        Settings.ACTION_ADD_ACCOUNT to "Add an account",
        Settings.ACTION_SYNC_SETTINGS to "Accounts",
        Settings.ACTION_DEVICE_INFO_SETTINGS to "About phone",
        Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS to "Developer options",
      )

    /** `NFC_PAYMENT_SETTINGS` as `Nfc payment settings`. */
    private fun String.humanized(): String =
      lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }
  }
}

@Composable
private fun Settings(screen: Screen, open: (Screen) -> Unit, answer: (Boolean) -> Unit) {
  Scaffold { padding ->
    Column(Modifier.padding(padding).fillMaxSize().padding(horizontal = 16.dp)) {
      Text(
        screen.title,
        style = MaterialTheme.typography.headlineMedium,
        modifier = Modifier.padding(vertical = 16.dp),
      )
      when (screen) {
        Screen.Home -> Home(open)
        Screen.Apps -> Apps(open)
        is Screen.AppInfo -> AppInfo(screen.packageName, open)
        is Screen.Notifications -> Notifications(screen)
        is Screen.Request -> Request(screen, answer)
        is Screen.Named -> Text("Opened with ${screen.action}.")
      }
    }
  }
}

@Composable
private fun Home(open: (Screen) -> Unit) {
  Column {
    Entry("Apps", "Installed apps and their details") { open(Screen.Apps) }
    Entry("Notifications", "App notifications") { open(Screen.Notifications(null, null)) }
    Entry("About phone", "Android simulator") {
      open(Screen.Named("About phone", Settings.ACTION_DEVICE_INFO_SETTINGS))
    }
  }
}

@Composable
private fun Apps(open: (Screen) -> Unit) {
  val context = androidx.compose.ui.platform.LocalContext.current
  val packages = context.packageManager.installedApps()
  LazyColumn {
    items(packages, key = { it.packageName }) { info ->
      Entry(info.label(context.packageManager), info.packageName) {
        open(Screen.AppInfo(info.packageName))
      }
    }
  }
}

@Composable
private fun AppInfo(packageName: String, open: (Screen) -> Unit) {
  val pm = androidx.compose.ui.platform.LocalContext.current.packageManager
  val info = runCatching {
    pm.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
  }
    .getOrNull()
  if (info == null) {
    Text("$packageName is not installed.")
    return
  }
  Column {
    Text(info.label(pm), style = MaterialTheme.typography.titleLarge)
    Text(packageName)
    Text("Version ${info.versionName ?: "?"}")
    Entry("Notifications", "Notification settings") {
      open(Screen.Notifications(packageName, null))
    }
    Text(
      "Permissions it asks for",
      style = MaterialTheme.typography.titleMedium,
      modifier = Modifier.padding(top = 16.dp),
    )
    val asked = info.requestedPermissions.orEmpty().map { it.removePrefix("android.permission.") }
    Text(if (asked.isEmpty()) "None" else asked.sorted().joinToString("\n"))
  }
}

@Composable
private fun Notifications(screen: Screen.Notifications) {
  val pm = androidx.compose.ui.platform.LocalContext.current.packageManager
  val name =
    screen.packageName?.let { pkg ->
      runCatching { pm.getPackageInfo(pkg, 0).label(pm) }.getOrDefault(pkg)
    }
  Column {
    Text(name?.let { "Notifications from $it" } ?: "Notifications from every app")
    screen.channel?.let { Text("Category: $it") }
  }
}

@Composable
private fun Request(screen: Screen.Request, answer: (Boolean) -> Unit) {
  val pm = androidx.compose.ui.platform.LocalContext.current.packageManager
  val name =
    screen.packageName?.let { pkg ->
      runCatching { pm.getPackageInfo(pkg, 0).label(pm) }.getOrDefault(pkg)
    }
  Column {
    name?.let { Text(it, style = MaterialTheme.typography.titleLarge) }
    Text(screen.question, modifier = Modifier.padding(vertical = 16.dp))
    Row {
      Button(onClick = { answer(true) }) { Text("Allow") }
      OutlinedButton(onClick = { answer(false) }, modifier = Modifier.padding(start = 8.dp)) {
        Text("Don't allow")
      }
    }
  }
}

@Composable
private fun Entry(title: String, summary: String, onClick: () -> Unit) {
  Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 12.dp)) {
    Text(title, style = MaterialTheme.typography.titleMedium)
    Text(summary, style = MaterialTheme.typography.bodyMedium)
  }
  HorizontalDivider()
}

private fun PackageManager.installedApps(): List<PackageInfo> =
  getInstalledPackages(0)
    .filter { getLaunchIntentForPackage(it.packageName) != null }
    .sortedBy { it.label(this).lowercase() }

private fun PackageInfo.label(pm: PackageManager): String =
  applicationInfo?.loadLabel(pm)?.toString() ?: packageName
