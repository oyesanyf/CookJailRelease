# Cook County Release Monitor (Android & iOS)

An independent, privacy-first **Android & iPhone (iOS)** application built for Chicago community support volunteers and family members waiting outside the Cook County Department of Corrections (Division 5, 2700 S. California Ave).

> **Disclaimer:** Independent community support tool — **not** affiliated with, endorsed by, or operated by the Cook County Sheriff's Office or any government entity. All live status data is read directly from the public [Cook County Sheriff's Office Detainee Discharge Tracker](https://iic.ccsheriff.org/DetaineeDischarge).

## Download & Install on Android (APK)

Works on any Android phone running **Android 8.0 or newer** (no Google Play Store required):

1. **Download the signed APK** on your Android phone:
   - **Direct Download (`v1.0.0`, 1.82 MB):** https://github.com/oyesanyf/CookJailRelease/releases/download/v1.0.0/CookCountyReleaseMonitor-v1.0.0.apk
   - **All Releases Page:** https://github.com/oyesanyf/CookJailRelease/releases/latest
2. **Open the downloaded file** (`CookCountyReleaseMonitor-v1.0.0.apk`) from your browser's download notification or your phone's **Files / Downloads** app.
3. **Allow installation from your browser / Files app** (first time only):
   - If Android shows *"For your security, your phone currently isn't allowed to install unknown apps from this source"*, tap **Settings** → toggle **Allow from this source** ON → tap **Back**.
4. **Confirm install:**
   - Tap **Install**.
   - If Google Play Protect shows *"Unrecognized app"* or *"Blocked by Play Protect"* (expected for direct APK installs signed with a community key prior to Play Store listing), tap **More details** → **Install anyway**.
5. **Open `Cook Release Monitor`:**
   - On launch, the app automatically syncs the live Cook County discharge board.
   - *(Optional)* To get local notifications for pinned booking numbers or shift alerts on Android 13+, open the **Shift & Info** tab and tap **Enable Android Notifications**.

### Verify APK Integrity (Optional)
- **Package ID:** `org.chicago.cookjailrelease`
- **APK SHA-256:** `f920dd4c7ebf78cd5c9b33f56cd315dfd0422536239e1b49f36b5682f1eae457`
- **Signing Cert SHA-256:** `5afc22f3b7ceecf6bbb8891caa57bc1f34c5c90703d1b4caedd4603a74a254a9`

## Key Features

- **Real-Time 4-Column CCSO MvcGrid Scraper**: Fetches Page 1 for the official CCSO server clock and total page count, then fetches remaining pages concurrently (`Semaphore(4)`) using lightweight `X-Requested-With: XMLHttpRequest` partial HTML requests (~4.8 KB per page).
- **Accurate Progress & Hold Separation**: Parses the actual Bootstrap progress bar `style="width: X%"` (ignoring CCSO's hardcoded `aria-valuenow="75"`), ranks active releases by priority (`Being Discharged` -> active review), and cleanly separates **`NO GO` holds** (`NO GO - Other Case`, etc.) so volunteers aren't misled into waiting overnight when only holds remain.
- **Cross-Sectional & Longitudinal Statistics**:
  - Mean, Median (P50), IQR (P25–P75), and Standard Deviation of remaining wait estimates across actively releasing detainees
  - On-device 72-hour empirical observation store tracking real first-seen -> `Discharged` turnaround (mean, median, min–max, 95% Student-$t$ CI) and `Being Discharged` -> exit duration
  - Rolling 60-minute & 3-hour release throughput + Queue Clearance ETA
  - Stage distribution & `YYYYMMDD` intake cohort age breakdown (Same-Day, 1–7d, >7d)
- **Overnight Shift & Family Ergonomics**:
  - Instant booking search & pinned **Watchlist** (works even before a booking appears on the board)
  - Local Android notifications for watched booking transitions, imminent releases, and queue-clear events
  - Night-Shift Dark Theme, Keep Screen Awake, safe 3-minute Shift Mode auto-refresh, 15-minute WorkManager background watch, offline snapshot cache, and one-tap **Shift Handoff Report** sharing (Signal/WhatsApp/SMS)

## Build & Test

Requires Android Studio (2026.2+ / bundled JDK 25) or JDK 17–25 and Android SDK API 37:

```powershell
# Run deterministic unit & MockWebServer integration tests
.\gradlew.bat testDebugUnitTest

# Run opt-in live integration smoke test against detaineedischargeex.ccsheriff.org
.\gradlew.bat testDebugUnitTest -DrunLiveCcsoTest=true

# Run Android Lint, build Debug APK and Play Store Release AAB
.\gradlew.bat lintDebug assembleDebug bundleRelease
```

## iPhone / iOS App (`ios/`)

A native **Swift + SwiftUI** iPhone & iPad app (iOS 16+, zero external dependencies) lives under [`ios/`](ios/) with full feature parity to the Android app:

- **Core Swift Package (`ios/CookJailReleaseCore/`):** 4-column CCSO `MvcGrid` HTML parser, bounded concurrent `URLSession` XHR scraper, cross-sectional & 72-hour longitudinal analytics engine, on-device JSON stores, Shift Handoff Report formatter, and deterministic `XCTest` + `URLProtocol` integration tests.
- **SwiftUI App (`ios/CookJailReleaseApp/`):** 3-tab interface (**Queue**, **Statistics** with Apple `Charts` queue-length sparkline, and **Shift & Info**), Night Shift & Daylight themes, Booking # search & pinned Watchlist, local `UNUserNotificationCenter` alerts, Keep Screen Awake, and one-tap Shift Handoff Report sharing.
- **Xcode Project Spec (`ios/project.yml`):** Generates `CookJailRelease.xcodeproj` cleanly via [XcodeGen](https://github.com/yonaskolb/XcodeGen).

### Build & Install on iPhone (Mac + Xcode 15+)

```bash
# 1. Run Swift unit & URLProtocol integration tests
cd ios/CookJailReleaseCore
swift test

# 2. Generate Xcode project and open in Xcode
brew install xcodegen
cd ..
xcodegen generate
open CookJailRelease.xcodeproj
```

Select your personal Apple ID under **Signing & Capabilities** in Xcode (free for installing directly to your own iPhone over USB) and press **Run (`Cmd+R`)**. See [`ios/APP_STORE_LISTING.md`](ios/APP_STORE_LISTING.md) for TestFlight, App Store submission, and Apple Guideline 5.2.1 compliance details.

## Google Play & App Store Readiness

See [PLAY_STORE_LISTING.md](PLAY_STORE_LISTING.md), [ios/APP_STORE_LISTING.md](ios/APP_STORE_LISTING.md), and [PRIVACY_POLICY.md](PRIVACY_POLICY.md) for store compliance checklists, privacy declarations, and release signing instructions.
