package ee.schimke.composeai.systemapps.settings

import android.provider.Settings as AndroidSettings
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview

// Settings' screens, as the simulator's phone shows them when an app opens them, with a few apps
// installed.

private object SampleApps : InstalledApps {
  private val apps =
    listOf(
      InstalledApp("Calendar", "com.example.calendar"),
      InstalledApp("Clock", "com.android.deskclock"),
      InstalledApp("Demo", "com.example.demo"),
      InstalledApp("Maps", "com.example.maps"),
      InstalledApp("Settings", "com.android.settings"),
    )

  override fun launchable() = apps

  override fun details(packageName: String): AppDetails? =
    apps
      .firstOrNull { it.packageName == packageName }
      ?.let {
        AppDetails(
          it.label,
          "2.4.1",
          listOf("INTERNET", "POST_NOTIFICATIONS", "ACCESS_FINE_LOCATION", "SCHEDULE_EXACT_ALARM"),
        )
      }
}

@Composable private fun Show(screen: Screen) = MaterialTheme { Settings(screen, SampleApps) }

@Preview(name = "Home", showBackground = true, widthDp = 360, heightDp = 640)
@Composable
private fun HomePreview() = Show(Screen.Home)

@Preview(name = "Apps", showBackground = true, widthDp = 360, heightDp = 640)
@Composable
private fun AppsPreview() = Show(Screen.Apps)

@Preview(name = "App info", showBackground = true, widthDp = 360, heightDp = 640)
@Composable
private fun AppInfoPreview() = Show(Screen.AppInfo("com.example.demo"))

@Preview(name = "App info, not installed", showBackground = true, widthDp = 360, heightDp = 640)
@Composable
private fun AppInfoMissingPreview() = Show(Screen.AppInfo("com.example.gone"))

@Preview(name = "App notifications", showBackground = true, widthDp = 360, heightDp = 640)
@Composable
private fun NotificationsPreview() = Show(Screen.Notifications("com.example.demo", null))

@Preview(name = "Notification category", showBackground = true, widthDp = 360, heightDp = 640)
@Composable
private fun ChannelPreview() = Show(Screen.Notifications("com.example.demo", "reminders"))

@Preview(name = "Request: exact alarms", showBackground = true, widthDp = 360, heightDp = 640)
@Composable
private fun RequestPreview() =
  Show(
    Screen.Request("Alarms & reminders", "com.example.demo", "Allow setting alarms and reminders?"),
  )

@Preview(name = "Other screen", showBackground = true, widthDp = 360, heightDp = 640)
@Composable
private fun NamedPreview() =
  Show(Screen.Named("Developer options", AndroidSettings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
