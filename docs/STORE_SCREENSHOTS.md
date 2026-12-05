# Play Store Screenshots: Fastlane & Gradle Play Publisher (AGPP)

`android-simulator store` captures deterministic, localized Google Play Store screenshots across
phones, tablets, Wear OS watches, Android TV, Android Automotive OS, and Android XR — writing
directly into **Fastlane `supply`** (`fastlane/metadata/android/...`) or **Gradle Play Publisher /
AGPP** (`<module>/src/<variant>/play/listings/...`) directory trees, pruning stale screenshots, and
validating every output image against Google Play Console's form-factor rules.

## Quick start

Scaffold a starter configuration and integration files in your Android project:

```sh
# Fastlane supply integration (creates store/screenshots.yaml + fastlane/actions/android_simulator_screenshots.rb)
android-simulator store init --layout fastlane --form-factors phone,tablet,wear .

# Gradle Play Publisher / AGPP integration (creates store/screenshots.yaml + store/play-screenshots.gradle.kts)
android-simulator store init --layout agpp --module app --variant main --form-factors phone,tablet,wear .
```

Then capture, prune stale files, and validate in one command:

```sh
android-simulator store update store/screenshots.yaml
```

Validate any existing Fastlane or AGPP directory in CI (auto-detects layout):

```sh
android-simulator store validate fastlane/metadata/android
android-simulator store validate app/src/main/play/listings --json
```

---

## Form factor requirements

Google Play Console rejects screenshots that violate format, dimension, aspect-ratio, or
surface-specific rules. `android-simulator` enforces these automatically during composition and
checks them in `android-simulator store validate`:

| Form factor | Fastlane dir (`<locale>/images/...`) | AGPP / GPP dir (`<locale>/graphics/...`) | Canvas / aspect | Format & framing rules | Count |
| --- | --- | --- | --- | --- | --- |
| **Phone** (`phone`) | `phoneScreenshots` | `phone-screenshots` | `1080×1920` (9:16, max 2:1) | 24-bit PNG (no alpha), ≤ 8 MB. Device frame & caption enabled by default (`frame: true`). | 2–8 (4+ ≥1080px for featuring) |
| **7-inch Tablet** (`tablet7` / `sevenInch`) | `sevenInchScreenshots` | `tablet-screenshots` | `1200×1920` (max 2:1) | 24-bit PNG (no alpha), ≤ 8 MB. Framed by default. | 0–8 |
| **10-inch Tablet / Chromebook** (`tablet` / `desktop`) | `tenInchScreenshots` | `large-tablet-screenshots` | `1600×2560` (max 2:1) | 24-bit PNG (no alpha), ≤ 8 MB. Framed by default. | 0–8 |
| **Wear OS** (`wear`) | `wearScreenshots` | `wear-screenshots` | `454×454` (**1:1 square**, ≥ 384×384) | **24-bit PNG (no alpha), circular crop over solid `#000000` black background.** UI-only: **no device frame, no captions, no transparency** (`frame` defaults to `false`). | 1–8 |
| **Android TV** (`tv`) | `tvScreenshots` | `tv-screenshots` | `1920×1080` (16:9) | 24-bit PNG (no alpha), UI-only (`frame` defaults to `false`). | 1–8 |
| **Android Automotive OS** (`auto` / `car`) | `autoScreenshots` | `auto-screenshots` | `1280×720` (16:9 / 4:3) | 24-bit PNG (no alpha), UI-only (`frame` defaults to `false`). | 1–8 |
| **Android XR** (`xr`) | `xrScreenshots` | `xr-screenshots` | `2048×1280` (8:5) | 24-bit PNG (no alpha), UI-only (`frame` defaults to `false`). | 4–8 |

### Why Wear OS needs special handling (WO-G5)

Google Play's Wear OS app quality guidelines (WO-G5) reject watch screenshots that:
- contain an alpha/transparency channel (32-bit RGBA PNG),
- include a watch bezel/frame, drop shadow, or marketing caption text,
- are non-square (anything other than 1:1) or smaller than 384×384 px, or
- leave transparent or non-black corners outside the circular watch display.

When capturing a `wear` target, `android-simulator` automatically:
1. Defaults `frame` to `false` and omits marketing captions.
2. Crops the watch UI to an inscribed circle on a **solid opaque `#000000` black** 1:1 square canvas (`454×454`, matching `wearos_large_round`, or preserving any native square size in `384..3840`).
3. Writes a **24-bit RGB PNG** (no alpha channel).
4. Verifies in `store validate` that the PNG has no alpha channel, is 1:1 ≥ 384px, and has `#000000` pixels at all four corners.

### 24-bit PNG (no alpha) everywhere

Google Play requires **24-bit PNG (no alpha)** or JPEG for all form factors. `StoreScreenshots.writePng` always flattens images onto `TYPE_INT_RGB` so every generated PNG has no alpha channel, whether framed or raw.

---

## Defining screenshots

### Single scenario (phone + tablets + locales)

A scenario YAML uses `matrix:` to sweep devices and locales, `store:` to configure layout and
captions, and `storeShot:` steps to capture each Play Store screen:

```yaml
name: store-phone-screenshots
matrix:
  device: [phone, tablet]
  locale: [en-US, de-DE, ja-JP]
store:
  layout: fastlane                  # fastlane | gpp | agpp
  out: ../fastlane/metadata/android # optional; overridden by --out / --project
  clean: true                       # prune stale files in updated dirs on pass
  frame: true                       # optional; defaults per form factor
  background: "#1A1C1E"
  captionColor: "#FFFFFF"
  demoState: true                   # 100% battery, Wi-Fi, frozen 12:00 clock
  captions:                         # inline map or path to captions.yaml / .json
    en-US:
      01_home: "Your tasks at a glance"
      02_detail: "Plan every step"
    de-DE:
      01_home: "Alle Aufgaben im Blick"
      02_detail: "Jeden Schritt planen"
    ja-JP:
      01_home: "タスクをひと目で管理"
      02_detail: "ステップごとに計画"
steps:
  - wait: { until: still, ms: 3000 }
  - storeShot: 01_home
  - tap: "Today"
  - wait: { until: still, ms: 2000 }
  - storeShot: 02_detail
```

Use zero-padded numeric prefixes (`01_`, `02_`, …) because both Fastlane `supply` and Gradle Play
Publisher upload screenshots in lexicographical filename order.

Per-step overrides are supported with object syntax:

```yaml
- storeShot:
    name: 03_tablet_raw
    caption: "Adaptive layout"
    frame: false
    device: sevenInch
```

### Multi-form-factor manifest (phone + tablet + Wear OS + TV/Auto/XR)

Apps with separate APKs per form factor (for example `:app` and `:wear`) can define one top-level
manifest `store/screenshots.yaml` with `targets:`:

```yaml
layout: agpp                        # or fastlane
out: ../app/src/main/play/listings  # or ../fastlane/metadata/android
clean: true
targets:
  - name: phone-and-tablet
    apk: ../app/build/outputs/apk/debug/app-debug.apk
    scenario: phone.yaml
  - name: wear
    apk: ../wear/build/outputs/apk/debug/wear-debug.apk
    formFactor: wear
    scenario: wear.yaml
```

And `store/wear.yaml`:

```yaml
name: store-wear-screenshots
matrix:
  locale: [en-US, de-DE, ja-JP]
store:
  demoState: true
steps:
  - wait: { until: still, ms: 3000 }
  - storeShot: 01_watch_home
  - swipe: left
  - wait: { until: still, ms: 2000 }
  - storeShot: 02_watch_tile
```

Running `android-simulator store update store/screenshots.yaml` runs every target into the same
Fastlane or AGPP tree, prunes stale files in updated directories (only when a target passes), and
validates the entire store directory at the end.

---

## Fastlane integration

### One-line setup (`import_from_git`)

No Ruby gem or local action copy is required. Add `import_from_git` to your `fastlane/Fastfile`:

```ruby
import_from_git(
  url: "https://github.com/yschimke/android-simulator",
  path: "fastlane/Fastfile"
)
```

This imports the `android_simulator_screenshots` action (with `auto_install: true` by default, so
it automatically installs `android-simulator` into `~/.local/bin` if not already on `PATH`) plus
two ready-to-run lanes:

```sh
fastlane android simulator_screenshots
fastlane android update_play_screenshots
```

### Local action (`store init`)

If you prefer a vendored action with no git import, run `android-simulator store init --layout fastlane`,
which writes `fastlane/actions/android_simulator_screenshots.rb`. Use it in `fastlane/Fastfile`:

```ruby
default_platform(:android)

platform :android do
  desc "Regenerate Play Store screenshots via android-simulator"
  lane :screenshots do
    gradle(task: "assembleDebug")
    android_simulator_screenshots(
      config: "store/screenshots.yaml",
      out: "fastlane/metadata/android",
      clean: true,
      validate: true
    )
  end

  desc "Regenerate and upload screenshots to Google Play"
  lane :update_play_screenshots do
    screenshots
    upload_to_play_store(
      skip_upload_apk: true,
      skip_upload_aab: true,
      skip_upload_metadata: true,
      skip_upload_changelogs: true
    )
  end
end
```

Run locally or in CI:

```sh
fastlane android screenshots
fastlane android update_play_screenshots
```

---

## AGPP (Gradle Play Publisher) integration

[Gradle Play Publisher](https://github.com/Triple-T/gradle-play-publisher) (`com.github.triplet.play`)
reads graphics from `<module>/src/<variant>/play/listings/<locale>/graphics/<type>/` using
`phone-screenshots`, `tablet-screenshots`, `large-tablet-screenshots`, `wear-screenshots`, and
`tv-screenshots`.

`android-simulator store init --layout agpp --module app --variant main` generates
`store/play-screenshots.gradle.kts`:

```kotlin
apply(from = rootProject.file("store/play-screenshots.gradle.kts"))
```

This registers two Gradle tasks:
- `./gradlew updatePlayScreenshots` — runs `android-simulator store update --layout agpp --project . --module app --variant main store/screenshots.yaml`
- `./gradlew validatePlayScreenshots` — runs `android-simulator store validate --layout agpp app/src/main/play/listings`

To refresh screenshots automatically before publishing listings with AGPP:

```kotlin
tasks.matching { it.name == "publishReleaseListing" }.configureEach {
  dependsOn("updatePlayScreenshots")
}
```

Then run:

```sh
./gradlew :app:assembleDebug :wear:assembleDebug updatePlayScreenshots
./gradlew :app:publishReleaseListing
```

---

## Automatic updates in CI (GitHub Actions)

Because `android-simulator` runs on the plain JVM without a hardware emulator or KVM, you can
regenerate and validate Play Store screenshots on standard `ubuntu-latest` runners:

```yaml
name: Update Play Store Screenshots
on:
  workflow_dispatch:
  push:
    branches: [main]
    paths:
      - "app/src/**"
      - "wear/src/**"
      - "store/**"

jobs:
  screenshots:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: 21
      - name: Install android-simulator
        run: curl -fsSL https://raw.githubusercontent.com/yschimke/android-simulator/main/scripts/install.sh | bash
      - name: Build debug APKs
        run: ./gradlew :app:assembleDebug :wear:assembleDebug
      - name: Capture and validate screenshots
        run: ~/.local/bin/android-simulator store update store/screenshots.yaml
      - name: Upload to Google Play (Fastlane or AGPP)
        if: github.ref == 'refs/heads/main'
        # Fastlane:
        # run: bundle exec fastlane android update_play_screenshots
        # AGPP:
        run: ./gradlew :app:publishReleaseListing
```

Alternatively, replace the upload step with `peter-evans/create-pull-request` to automatically open
a PR whenever UI changes cause Play Store screenshots to change, so reviewers can inspect the image
diff before publishing.
