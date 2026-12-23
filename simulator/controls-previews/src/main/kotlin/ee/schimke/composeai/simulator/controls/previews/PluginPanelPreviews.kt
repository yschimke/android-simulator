package ee.schimke.composeai.simulator.controls.previews

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import ee.schimke.composeai.simulator.controls.NativeControlPanelDocument
import ee.schimke.composeai.simulator.plugin.ControlPanelSpec

// Every plugin's control panel, from its `…ControlsSpec` (no Android needed), with the values a
// session demoing an app might show. Sizes are a generated document's: 360dp wide, 16dp + 64dp
// a control tall (`heightDp`, checked by `PanelPreviewsTest`).

/** Every plugin panel previewed here, for `PanelPreviewsTest`. */
internal val PLUGIN_PANELS: List<ControlPanelSpec> =
  listOf(
    ee.schimke.composeai.simulator.gms.location.GmsLocationControlsSpec.SPEC,
    ee.schimke.composeai.simulator.gms.auth.GmsAuthControlsSpec.SPEC,
    PHONE_WIDGETS_EXAMPLE,
    WATCH_FACE_EXAMPLE,
    ee.schimke.composeai.simulator.wear.complications.WearComplicationsControlsSpec.SPEC,
    WIDGETS_EXAMPLE,
    ee.schimke.composeai.simulator.play.billing.PlayBillingControlsSpec.SPEC,
    ee.schimke.composeai.simulator.gms.pay.GmsPayControlsSpec.SPEC,
    ee.schimke.composeai.simulator.gms.ads.GmsAdsControlsSpec.SPEC,
    ee.schimke.composeai.simulator.gms.cast.GmsCastControlsSpec.SPEC,
    ee.schimke.composeai.simulator.gms.home.GmsHomeControlsSpec.SPEC,
    ee.schimke.composeai.simulator.gms.nearby.GmsNearbyControlsSpec.SPEC,
    ee.schimke.composeai.simulator.gms.scanner.GmsScannerControlsSpec.SPEC,
    ee.schimke.composeai.simulator.genai.GenAiControlsSpec.SPEC,
    ee.schimke.composeai.simulator.gms.maps.GmsMapsControlsSpec.SPEC,
    ee.schimke.composeai.simulator.play.core.PlayCoreControlsSpec.SPEC,
    ee.schimke.composeai.simulator.healthconnect.HealthConnectControlsSpec.SPEC,
    ee.schimke.composeai.simulator.firebase.FirebaseControlsSpec.SPEC,
    ee.schimke.composeai.simulator.gms.utilities.BlockStoreControlsSpec.SPEC,
    ee.schimke.composeai.simulator.gms.utilities.RestoreCredentialControlsSpec.SPEC,
    ee.schimke.composeai.simulator.gms.utilities.InstallReferrerControlsSpec.SPEC,
    ee.schimke.composeai.simulator.glasses.GlassesControlsSpec.SPEC,
    ee.schimke.composeai.simulator.xr.XrControlsSpec.SPEC,
    ee.schimke.composeai.simulator.car.CarControlsSpec.SPEC,
  )

@Preview(name = "Fused location", widthDp = 360, heightDp = 464, showBackground = true)
@Composable
fun FusedLocationPanelPreview() {
  Played(
    builtIn(
      ee.schimke.composeai.simulator.gms.location.GmsLocationControlsSpec.SPEC,
      mapOf(
        "available" to true,
        "settingsEnabled" to true,
        "activity" to "WALKING",
        "confidence" to 85,
        "requests" to "2",
        "geofenceList" to "home (inside), work (outside)",
      ),
    ),
  )
}

@Preview(name = "Google sign-in", widthDp = 360, heightDp = 912, showBackground = true)
@Composable
fun GoogleSignInPanelPreview() {
  Played(
    builtIn(
      ee.schimke.composeai.simulator.gms.auth.GmsAuthControlsSpec.SPEC,
      mapOf(
        "signedIn" to true,
        "email" to "ada@example.com",
        "displayName" to "Ada Lovelace",
        "appSignedIn" to true,
        "authorized" to true,
        "picker" to "ask",
        "errorCode" to 0,
        "fidoAvailable" to true,
        "account" to "Ada Lovelace <ada@example.com>",
        "accounts" to "ada@example.com, bob@example.com",
        "sms" to "waiting for an SMS",
      ),
    ),
  )
}

@Preview(name = "Complications", widthDp = 360, heightDp = 208, showBackground = true)
@Composable
fun ComplicationsPanelPreview() {
  Played(
    builtIn(
      ee.schimke.composeai.simulator.wear.complications.WearComplicationsControlsSpec.SPEC,
      mapOf(
        "slots" to "2: 0 StepsService SHORT_TEXT, 1 HeartService RANGED_VALUE",
        "pushes" to "14 to 2 slots",
        "lastPush" to "slot 1 RANGED_VALUE from HeartService",
      ),
    ),
  )
}

@Preview(name = "Play Billing", widthDp = 360, heightDp = 400, showBackground = true)
@Composable
fun PlayBillingPanelPreview() {
  Played(
    builtIn(
      ee.schimke.composeai.simulator.play.billing.PlayBillingControlsSpec.SPEC,
      mapOf(
        "available" to true,
        "countryCode" to "GB",
        "outcome" to "ok",
        "products" to "2: premium, coins_100",
        "purchases" to "1 (0 pending, 1 acknowledged)",
      ),
    ),
  )
}

@Preview(name = "Google Pay", widthDp = 360, heightDp = 528, showBackground = true)
@Composable
fun GooglePayPanelPreview() {
  Played(
    builtIn(
      ee.schimke.composeai.simulator.gms.pay.GmsPayControlsSpec.SPEC,
      mapOf(
        "readyToPay" to true,
        "payApiAvailable" to true,
        "outcome" to "ok",
        "cardNetwork" to "VISA",
        "cardLast4" to "4242",
        "savePassesOutcome" to "ok",
        "passes" to "1",
      ),
    ),
  )
}

@Preview(name = "Ads", widthDp = 360, heightDp = 528, showBackground = true)
@Composable
fun AdsPanelPreview() {
  Played(
    builtIn(
      ee.schimke.composeai.simulator.gms.ads.GmsAdsControlsSpec.SPEC,
      mapOf(
        "adOutcome" to "ok",
        "errorCode" to 0,
        "placeholder" to true,
        "adId" to "38400000-8cf0-11bd-b23e-10b96e40000d",
        "limitAdTracking" to false,
        "banners" to "initialized, 3 loaded, 0 failed",
        "lastAd" to "ca-app-pub-3940256099942544/6300978111 (BANNER)",
      ),
    ),
  )
}

@Preview(name = "Cast", widthDp = 360, heightDp = 592, showBackground = true)
@Composable
fun CastPanelPreview() {
  Played(
    builtIn(
      ee.schimke.composeai.simulator.gms.cast.GmsCastControlsSpec.SPEC,
      mapOf(
        "session" to "CONNECTED to Living Room TV",
        "player" to "PLAYING 0:42 / 3:10: Big Buck Bunny",
        "volume" to 0.6,
        "mute" to false,
      ),
    ),
  )
}

@Preview(name = "Google Home", widthDp = 360, heightDp = 464, showBackground = true)
@Composable
fun GoogleHomePanelPreview() {
  Played(
    builtIn(
      ee.schimke.composeai.simulator.gms.home.GmsHomeControlsSpec.SPEC,
      mapOf(
        "commissionOutcome" to "ok",
        "devices" to "2: Kitchen light, Hall sensor",
        "shares" to "1",
        "thread" to "Home Thread (b0rd3r)",
      ),
    ),
  )
}

@Preview(name = "Nearby Connections", widthDp = 360, heightDp = 592, showBackground = true)
@Composable
fun NearbyConnectionsPanelPreview() {
  Played(
    builtIn(
      ee.schimke.composeai.simulator.gms.nearby.GmsNearbyControlsSpec.SPEC,
      mapOf(
        "advertising" to "On: com.example.chat",
        "discovering" to "Off",
        "discovered" to "None",
        "pending" to "1: Pixel 8",
        "connected" to "None",
      ),
    ),
  )
}

@Preview(name = "Code scanner", widthDp = 360, heightDp = 528, showBackground = true)
@Composable
fun CodeScannerPanelPreview() {
  Played(
    builtIn(
      ee.schimke.composeai.simulator.gms.scanner.GmsScannerControlsSpec.SPEC,
      mapOf(
        "barcodeValue" to "https://example.com/ticket/42",
        "barcodeFormat" to "QR_CODE",
        "barcodeOutcome" to "ok",
        "documentOutcome" to "ok",
        "documentPageCount" to 2,
        "queued" to "0",
        "scans" to "3",
      ),
    ),
  )
}

@Preview(name = "On-device model", widthDp = 360, heightDp = 480, showBackground = true)
@Composable
fun OnDeviceModelPanelPreview() {
  Played(
    builtIn(
      ee.schimke.composeai.simulator.genai.GenAiControlsSpec.SPEC,
      mapOf(
        "status" to "available",
        "tokensPerSecond" to 20,
        "answeredBy" to "agent",
        "pendingCount" to "1",
        "requestCount" to "4",
        "lastPrompt" to "Which talks cover Compose?",
      ),
    ),
  )
}

@Preview(name = "Google Maps", widthDp = 360, heightDp = 528, showBackground = true)
@Composable
fun GoogleMapsPanelPreview() {
  Played(
    builtIn(
      ee.schimke.composeai.simulator.gms.maps.GmsMapsControlsSpec.SPEC,
      mapOf(
        "lat" to 51.5007,
        "lng" to -0.1246,
        "zoom" to 15,
        "tilt" to 0,
        "bearing" to 0,
        "mapType" to "normal",
        "overlays" to "3 markers, 1 polylines, 0 circles",
      ),
    ),
  )
}

@Preview(name = "Play updates & review", widthDp = 360, heightDp = 784, showBackground = true)
@Composable
fun PlayUpdatesPanelPreview() {
  Played(
    builtIn(
      ee.schimke.composeai.simulator.play.core.PlayCoreControlsSpec.SPEC,
      mapOf(
        "updateAvailable" to true,
        "availableVersionCode" to 42,
        "stalenessDays" to 3,
        "priority" to 4,
        "allowFlexible" to true,
        "allowImmediate" to true,
        "installStatus" to "downloading",
        "updateFlowOutcome" to "ok",
        "download" to "12 MB / 30 MB (40%)",
        "reviewOutcome" to "ok",
        "reviews" to "1",
      ),
    ),
  )
}

@Preview(name = "Health Connect", widthDp = 360, heightDp = 400, showBackground = true)
@Composable
fun HealthConnectPanelPreview() {
  Played(
    builtIn(
      ee.schimke.composeai.simulator.healthconnect.HealthConnectControlsSpec.SPEC,
      mapOf(
        "sdkStatus" to "AVAILABLE",
        "permissions" to "2: READ_STEPS, READ_HEART_RATE",
        "records" to "128",
        "changes" to "4",
      ),
    ),
  )
}

@Preview(name = "Firebase", widthDp = 360, heightDp = 656, showBackground = true)
@Composable
fun FirebasePanelPreview() {
  Played(
    builtIn(
      ee.schimke.composeai.simulator.firebase.FirebaseControlsSpec.SPEC,
      mapOf(
        "project" to "demo-project",
        "emulators" to "auth, firestore",
        "authEmulator" to true,
        "fcmToken" to "sim-fcm-token:com.example:1...",
        "remoteConfig" to "3",
        "analyticsEvents" to "27",
        "crashes" to "0",
      ),
    ),
  )
}

@Preview(name = "Firebase, Auth emulator off", widthDp = 360, heightDp = 656, showBackground = true)
@Composable
fun FirebaseAuthEmulatorOffPanelPreview() {
  Played(
    builtIn(
      ee.schimke.composeai.simulator.firebase.FirebaseControlsSpec.SPEC,
      mapOf(
        "project" to "demo-project",
        "emulators" to "none",
        "authEmulator" to false,
        "fcmToken" to "sim-fcm-token:com.example:1...",
        "remoteConfig" to "3",
        "analyticsEvents" to "27",
        "crashes" to "0",
      ),
    ),
  )
}

@Preview(name = "Block Store", widthDp = 360, heightDp = 272, showBackground = true)
@Composable
fun BlockStorePanelPreview() {
  Played(
    builtIn(
      ee.schimke.composeai.simulator.gms.utilities.BlockStoreControlsSpec.SPEC,
      mapOf(
        "e2ee" to true,
        "entries" to "1",
        "packages" to "com.example (1)",
      ),
    ),
  )
}

@Preview(name = "Restore credentials", widthDp = 360, heightDp = 272, showBackground = true)
@Composable
fun RestoreCredentialsPanelPreview() {
  Played(
    builtIn(
      ee.schimke.composeai.simulator.gms.utilities.RestoreCredentialControlsSpec.SPEC,
      mapOf(
        "assetLinksMode" to "report",
        "credentials" to "1: example.com",
        "lastCall" to "create com.example: ok",
      ),
    ),
  )
}

@Preview(name = "Install referrer", widthDp = 360, heightDp = 400, showBackground = true)
@Composable
fun InstallReferrerPanelPreview() {
  Played(
    builtIn(
      ee.schimke.composeai.simulator.gms.utilities.InstallReferrerControlsSpec.SPEC,
      mapOf(
        "referrer" to "utm_source=google-play&utm_medium=organic",
        "clickTimestampSeconds" to 1764633600,
        "installBeginTimestampSeconds" to 1764633660,
        "instantParam" to false,
        "responseCode" to "ok",
      ),
    ),
  )
}

/** The watch face panel as a media app's session builds it: its source on an androidx face. */
internal val WATCH_FACE_EXAMPLE
  get() =
    ee.schimke.composeai.simulator.wear.surfaces.WearWatchFaceControlsSpec.spec(
      ee.schimke.composeai.simulator.wear.surfaces.WearWatchFaceControlsSpec.Model(
        listOf("Analog"),
        listOf("Slot 100", "Slot 101"),
        listOf("Media status", "Steps"),
        emptyList(),
        listOf(
          ee.schimke.composeai.simulator.wear.surfaces.WearWatchFaceControlsSpec.Style(
            "Color",
            false,
            listOf("Red", "Blue", "Green"),
          ),
          ee.schimke.composeai.simulator.wear.surfaces.WearWatchFaceControlsSpec.Style(
            "Show ticks",
            true,
            emptyList(),
          ),
        ),
      ),
    )

@Preview(name = "Watch face", widthDp = 360, heightDp = 464, showBackground = true)
@Composable
fun WatchFacePanelPreview() {
  Played(
    builtIn(
      WATCH_FACE_EXAMPLE,
      mapOf(
        "face" to "Analog",
        "summary" to "Analog, 1 of 2 complications",
        "slot0" to "Media status",
        "slot1" to "None",
        "style0" to "Blue",
        "style1" to true,
      ),
    ),
  )
}

@Preview(name = "AI glasses", widthDp = 360, heightDp = 1296, showBackground = true)
@Composable
fun GlassesPanelPreview() {
  Played(
    builtIn(
      ee.schimke.composeai.simulator.glasses.GlassesControlsSpec.SPEC,
      mapOf(
        "display" to "display 1, 450×394",
        "active" to true,
        "visualsOn" to true,
        "audioOn" to true,
        "batteryLevel" to 80,
        "charging" to false,
        "app" to "connected (battery 1, state 1, input 0, engagement 0)",
        "lastInput" to "swipe_forward",
      ),
    ),
  )
}

@Preview(name = "Android XR", widthDp = 360, heightDp = 656, showBackground = true)
@Composable
fun XrPanelPreview() {
  Played(
    builtIn(
      ee.schimke.composeai.simulator.xr.XrControlsSpec.SPEC,
      mapOf(
        "space" to "full",
        "passthroughOpacity" to 0.85,
        "roomGuides" to true,
        "yaw" to -12,
        "pitch" to -4,
        "distance" to 1.6,
        "session" to "Full Space active",
        "panels" to "3 visible panels",
        "perception" to "5 planes, 2 anchors (1 persisted)",
      ),
    ),
  )
}

/** The phone's widgets panel for an app with three widgets, two of them placed. */
internal val PHONE_WIDGETS_EXAMPLE
  get() =
    ee.schimke.composeai.simulator.WidgetControlsSpec.spec(
      listOf("Today", "Task list", "Progress"),
      listOf("Today", "Task list"),
      ee.schimke.composeai.simulator.WidgetControlsSpec.Selected(1, 4, 1, 6, true),
    )

@Preview(name = "Widgets, two placed", widthDp = 360, heightDp = 512, showBackground = true)
@Composable
fun PhoneWidgetsPanelPreview() {
  PlayedNative(
    builtIn(
      PHONE_WIDGETS_EXAMPLE,
      mapOf(
        "summary" to "2 widgets",
        "provider" to "Progress",
        "about" to "3×1: How much of today is done",
        "placed" to "Task list",
        "width" to 4,
        "height" to 2,
      ),
    ),
    NativeControlPanelDocument::capture,
  )
}

/** Before any widget is on the home screen: only what adds one. */
@Preview(name = "Widgets, none placed", widthDp = 360, heightDp = 296, showBackground = true)
@Composable
fun PhoneWidgetsEmptyPanelPreview() {
  PlayedNative(
    builtIn(
      ee.schimke.composeai.simulator.WidgetControlsSpec.spec(
        listOf("Today", "Task list", "Progress"),
        emptyList(),
        null,
      ),
      mapOf(
        "summary" to "No widgets",
        "provider" to "Task list",
        "about" to "4×2, set up when added: Your tasks",
      ),
    ),
    NativeControlPanelDocument::capture,
  )
}

/** The tiles and widgets panel as a media app's session builds it: a widget and a tile. */
internal val WIDGETS_EXAMPLE
  get() =
    ee.schimke.composeai.simulator.wear.surfaces.WearWidgetsControlsSpec.spec(
      listOf(
        ee.schimke.composeai.simulator.wear.surfaces.WearWidgetsControlsSpec.Item(
          "Media collections",
          "widget",
        ),
        ee.schimke.composeai.simulator.wear.surfaces.WearWidgetsControlsSpec.Item("Media", "tile"),
      ),
    )

@Preview(name = "Tiles & widgets", widthDp = 360, heightDp = 336, showBackground = true)
@Composable
fun WidgetsPanelPreview() {
  Played(
    builtIn(
      WIDGETS_EXAMPLE,
      mapOf("item0" to true, "item1" to false, "carousel" to "1 widget"),
    ),
  )
}

/** The car's panel, laid out like its rotary controller, on a touchscreen car. */
@Preview(
  name = "Car, touchscreen",
  widthDp = 360,
  heightDp = ee.schimke.composeai.simulator.controls.panels.CarPanel.HEIGHT_DP,
  showBackground = true,
)
@Composable
fun CarTouchscreenPanelPreview() {
  PlayedNative(
    builtIn(
      ee.schimke.composeai.simulator.car.CarControlsSpec.SPEC,
      mapOf(
        "touchscreen" to true,
        "input" to "touchscreen, in touch mode",
        "lastKey" to "none yet",
      ),
    ),
  ) {
    ee.schimke.composeai.simulator.controls.panels.CarPanel.capture()
  }
}

/** A rotary-only car, after the controller was turned to the next item. */
@Preview(
  name = "Car, rotary only",
  widthDp = 360,
  heightDp = ee.schimke.composeai.simulator.controls.panels.CarPanel.HEIGHT_DP,
  showBackground = true,
)
@Composable
fun CarRotaryPanelPreview() {
  PlayedNative(
    builtIn(
      ee.schimke.composeai.simulator.car.CarControlsSpec.SPEC,
      mapOf(
        "touchscreen" to false,
        "input" to "rotary only, first item focused",
        "lastKey" to "Turn right",
      ),
    ),
  ) {
    ee.schimke.composeai.simulator.controls.panels.CarPanel.capture()
  }
}
