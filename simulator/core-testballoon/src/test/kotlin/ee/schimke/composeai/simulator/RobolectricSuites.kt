package ee.schimke.composeai.simulator

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.integration.robolectric.robolectric
import de.infix.testBalloon.integration.robolectric.robolectricTestSuite
import ee.schimke.composeai.simulator.shadows.SimulatorShadowInsetsState
import ee.schimke.composeai.simulator.shadows.SimulatorShadowNotificationManager
import ee.schimke.composeai.simulator.shadows.SimulatorShadowStorageManager

// The suites are declared here, apart from their contents. The contents' classes load again inside
// Robolectric's sandbox; were a suite declared in the same file, using any of that file's top-level
// functions there would register the suite a second time, inside itself, which TestBalloon refuses.

/**
 * Every suite's shadows, given to each of them. With TestBalloon 1.2.2-Beta1 suites on the same SDK
 * can share one sandbox, whose shadows are set as the suites register: the last suite's shadows
 * then stay in place for all of them.
 */
private val simulatorShadows = TestConfig.robolectric {
  shadows +=
    listOf(
      SimulatorShadowInsetsState::class,
      SimulatorShadowNotificationManager::class,
      SimulatorShadowStorageManager::class,
    )
}

/**
 * The app's settings ([AppSettings]): each one read back through the call an app makes, the
 * broadcasts a device sends when one changes, and a restart's snapshot.
 */
val AppSettingsSuite by
  testSuite(testConfig = simulatorShadows) {
    robolectricTestSuite<AppSettingsTests>(
      "API 35",
      testConfig = TestConfig.robolectric { sdk = 35 },
    )
    // android:use_full_screen_intent is API 34, so on API 33 an app starts and its settings change
    // without it.
    robolectricTestSuite<AppSettingsWithoutNewerAppOpsTests>(
      "API 33",
      testConfig = TestConfig.robolectric { sdk = 33 },
    )
  }

/** The app's alarms ([Alarms]), over the one schedule Robolectric keeps for every context. */
val AlarmsSuite by
  testSuite(testConfig = simulatorShadows) {
    robolectricTestSuite<AlarmsTests>("API 35", testConfig = TestConfig.robolectric { sdk = 35 })
  }

/**
 * [DeviceStorage]: `StorageManager` answers as a device with one primary internal volume — the
 * platform's `getUuidForPath` on the `mount` service, and the volume list Robolectric shadows
 * answered from it.
 */
val DeviceStorageSuite by
  testSuite(testConfig = simulatorShadows) {
    robolectricTestSuite<DeviceStorageTests>(
      "API 34",
      testConfig = TestConfig.robolectric { sdk = 34 },
    )
  }

/**
 * The emulator's cutout overlays as [DisplayCutouts] builds them, and an app's window getting one
 * in its insets ([SimulatorShadowInsetsState]) with a status bar as tall as it.
 */
val DisplayCutoutsSuite by
  testSuite(
    testConfig = simulatorShadows.robolectric { qualifiers = "w411dp-h914dp-420dpi" },
  ) {
    robolectricTestSuite<DisplayCutoutsTests>(
      "API 35",
      testConfig = TestConfig.robolectric { sdk = 35 },
    )
    robolectricTestSuite<CutoutFixedSourceTypesTests>(
      "API 33",
      testConfig = TestConfig.robolectric { sdk = 33 },
    )
    robolectricTestSuite<CutoutBeforeEdgeToEdgeTests>(
      "API 34",
      testConfig = TestConfig.robolectric { sdk = 34 },
    )
  }
