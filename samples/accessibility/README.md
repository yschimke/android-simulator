# Accessibility test app

An app whose `androidTest` suite runs in the simulator (`--instrument`) and checks its
accessibility surface: the tree an accessibility service reads, UiAutomator over it, the events
views send, and Google's [Accessibility Test Framework][atf] (ATF). Three screens:

| Activity | What it has |
| --- | --- |
| `ViewsActivity` | an order form in plain views: a heading, an `EditText` with a hint, a `CheckBox`, labelled `ImageButton`s, a live region, buttons |
| `ComposeActivity` | the same in Compose: a heading, a `Switch`, `IconButton`s, a `stateDescription`, test tags as resource ids |
| `ListActivity` | forty rows in a `ScrollView`, for UiAutomator's `scroll`, `scrollUntil` and `fling` |

Launched with the `faulty` extra, the views and Compose screens break what ATF checks: an icon
button without a label, one below 48dp (views only: Compose widens a clickable's touch bounds, and
the bounds it reports, to 48dp, so ATF rightly lets the 20dp box pass), and text in low contrast.

| Test | Covers |
| --- | --- |
| `NodeTreeTest` | `UiAutomation.getRootInActiveWindow`: class names, labels, hints, headings, checkable state, live regions, Compose semantics and `stateDescription`; `ACTION_CLICK` and `ACTION_SET_TEXT` on nodes; `AccessibilityManager.isEnabled()` once UiAutomation is connected |
| `UiAutomatorTest` | `By.res`/`text`/`desc`/`clazz`/`checkable`, `Until` waits, typing, Compose test tags with `testTagsAsResourceId`, `dumpWindowHierarchy` |
| `AccessibilityEventsTest` | `TYPE_VIEW_CLICKED` and a live region's `TYPE_WINDOW_CONTENT_CHANGED` through `executeAndWaitForEvent`; `clickAndWait(Until.newWindow())`; `scroll`, `scrollUntil` and `fling` reporting the end of a list |
| `EspressoAtfTest` | ATF's `AccessibilityValidator` on the views screen, and Espresso's `AccessibilityChecks.enable()` failing a `click()` on the faulty one |
| `ComposeAtfTest` | Compose's `enableAccessibilityChecks()` and `tryPerformAccessibilityChecks()` |
| `NodeInfoAtfTest` | ATF run as Accessibility Scanner runs it: an `AccessibilityHierarchyAndroid` built from UiAutomation's nodes, with a screenshot for the contrast checks |

Build and run it:

```sh
./gradlew :simulator-cli:installDist :samples:accessibility:assembleDebug :samples:accessibility:assembleDebugAndroidTest
simulator/cli/build/install/android-simulator/bin/android-simulator \
  samples/accessibility/build/outputs/apk/debug/accessibility-debug.apk \
  --instrument samples/accessibility/build/outputs/apk/androidTest/debug/accessibility-debug-androidTest.apk \
  --sdk 36 --test-json build/accessibility-tests.json
```

All 20 pass, in about 35 s from warm caches on four cores (of which `scrollReportsTheEnd` is 13 s:
UiAutomator waits up to a second after each swipe that does not reach the end, as on a device).

ATF needs nothing from the simulator beyond what a device gives it: its contrast checks read real
pixels (the views screen's first draft failed `ImageContrastCheck` on the platform's green
`ic_input_add`, which is why its icons are tinted), and a scan takes 200–300 ms. ATF exposes
Guava types in its API, so the test APK depends on Guava itself.

## Assistive-tech flows

`scenarios/order-form.yaml` and `scenarios/compose-settings.yaml` are plain label-based flows that
can be rerun unchanged across input modes (`--input-mode screen-reader`, `--input-mode keyboard`,
`--input-mode switch`):

```sh
simulator/cli/build/install/android-simulator/bin/android-simulator \
  samples/accessibility/build/outputs/apk/debug/accessibility-debug.apk \
  --scenario samples/accessibility/scenarios/order-form.yaml \
  --input-mode screen-reader --findings a11y --report-dir build/a11y-report
```

On the fixed screens the flow passes and `report.json` includes `accessibility.transcript`; on the
faulty screens (`--es faulty true`) the screen-reader run fails because the unlabelled icon button
is unreachable by label and flagged in `accessibility.unlabelled`.

[atf]: https://github.com/google/Accessibility-Test-Framework-for-Android
