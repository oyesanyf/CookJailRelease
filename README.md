# Cook County Release Monitor (Android, iOS & Windows)

> [!IMPORTANT]
> **New Version Available — Update to `v1.3.0`!**
> If you are using an older version (`v1.0.0`, `v1.1.0`, `v1.2.0`, or `v1.2.1`), please update to **`v1.3.0`** for cleaner, collapsible pages across every tab (Queue, Stats, Nearby, and Shift), automatic volunteer break announcements in Nearby Bluetooth Chat, the fixed full-height Official Portal viewer, the Volunteer Break Window Advisor, and the new native **Windows Desktop App & Windows Service (`.msi`)**.
>
> **No uninstall needed** — installing `v1.3.0` updates in place and keeps your saved watchlist, settings, and shift history intact.
>
> - **Android Update (Signed APK, 1.90 MB):** https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/CookCountyReleaseMonitor-v1.3.0.apk
> - **iPhone Update (`.ipa`, 910 KB via Sideloadly / AltStore):** https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/CookCountyReleaseMonitor-v1.3.0-unsigned.ipa
> - **Windows Desktop & Service Installer (`.msi`, x64):** https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/CookCountyReleaseMonitor-v1.3.2-windows-x64.msi
> - **All `v1.3.0` Packages & Release Notes (APK, Play Store AAB, IPA, Windows MSI/EXE, SHA256SUMS):** https://github.com/oyesanyf/CookJailRelease/releases/tag/v1.3.0

An independent, privacy-first **Android, iPhone (iOS), and Windows** application built for Chicago community support volunteers and family members waiting outside the Cook County Department of Corrections (Division 5, 2700 S. California Ave).

> **Disclaimer:** Independent community support tool — **not** affiliated with, endorsed by, or operated by the Cook County Sheriff's Office or any government entity. All live status data is read directly from the public [Cook County Sheriff's Office Detainee Discharge Tracker](https://iic.ccsheriff.org/DetaineeDischarge).

## Download & Install on Android (Signed APK)

Works on any Android phone running **Android 8.0 or newer** (no Google Play Store required). The APK is **cryptographically signed** with our release key (`SHA-256: 5afc22f3...a9`), so it installs directly on your phone and updates smoothly over older versions.

1. **Download the signed `v1.3.0` APK** on your Android phone:
   - **Direct Download (`v1.3.0`, 1.90 MB):** https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/CookCountyReleaseMonitor-v1.3.0.apk
   - **Latest Releases Page:** https://github.com/oyesanyf/CookJailRelease/releases/latest
2. **Open the downloaded file** (`CookCountyReleaseMonitor-v1.3.0.apk`) from your browser's download notification or your phone's **Files / Downloads** app.
3. **Allow installation from your browser / Files app** (first time only):
   - If Android shows *"For your security, your phone currently isn't allowed to install unknown apps from this source"*, tap **Settings** → toggle **Allow from this source** ON → tap **Back**.
4. **Confirm install (or update):**
   - Tap **Install** (or **Update** if you already installed an earlier version — your saved watchlist, shift settings, and history stay intact).
   - If Google Play Protect shows *"Unrecognized app"* or *"Blocked by Play Protect"* (normal for direct APK installs before Google Play Store listing), tap **More details** → **Install anyway**.
5. **Open `Cook Release Monitor`:**
   - On launch, the app automatically syncs the live Cook County discharge board via `https://iic.ccsheriff.org/DetaineeDischarge`.
   - *(Optional)* To coordinate with nearby volunteers over Bluetooth without cell signal, open the **Nearby** tab and toggle **Nearby Bluetooth Chat** ON.
   - *(Optional)* To receive local alerts for pinned booking numbers, imminent releases, or break timer return warnings on Android 13+, open the **Shift** tab and tap **Enable Android Notifications**.

### Verify APK Integrity & Other Release Packages (Optional)
- **Package ID:** `org.chicago.cookjailrelease`
- **Signing Status:** Signed release APK & Play Store AAB (RSA-2048 upload key)
- **APK SHA-256 (`v1.3.0`):** `8f23993805e2058c3c80e795b0e56c89667e7eb245c4c56ebd164dd8ecdb4284`
- **Play Store AAB (`v1.3.0`):** https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/CookCountyReleaseMonitor-v1.3.0.aab (`SHA-256: 07877ddbf198adc2600fd9536772ca5f3051be94a19f164d629624cae2f0a38e`)
- **Debug APK (`v1.3.0`):** https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/CookCountyReleaseMonitor-v1.3.0-debug.apk
- **iOS Simulator Bundle (`v1.3.0`):** https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/CookCountyReleaseMonitor-v1.3.0-iOS-Simulator.app.zip
- **Checksum Manifest (`SHA256SUMS.txt`):** https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/SHA256SUMS.txt
- **Signing Cert SHA-256:** `5afc22f3b7ceecf6bbb8891caa57bc1f34c5c90703d1b4caedd4603a74a254a9`

## Download & Install on iPhone (iOS `.ipa`)

Works on any iPhone or iPad running **iOS 16.0 or newer**.

- **Direct `.ipa` Download (`v1.3.0`, unsigned `arm64`):** https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/CookCountyReleaseMonitor-v1.3.0-unsigned.ipa
- **Latest Releases Page (includes live `.ipa` SHA-256):** https://github.com/oyesanyf/CookJailRelease/releases/latest

> **Signing Note for iPhone:** Unlike Android `.apk` files, iOS does not allow self-signed apps or tapping a `.ipa` link directly in Safari. Until the app is published on Apple **TestFlight / App Store** (which requires an Apple Developer Program account), install the `.ipa` for free using your own Apple ID via a Windows PC or Mac below.

### Option 1 (Easiest — Works on Windows or Mac): Install the `.ipa` with Sideloadly (Free)

1. **Download the `v1.3.0` `.ipa` file** onto your Windows PC or Mac:
   - https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/CookCountyReleaseMonitor-v1.3.0-unsigned.ipa
2. **Install [Sideloadly](https://sideloadly.io/)** (free for Windows & macOS) — or [AltStore](https://altstore.io/) if you prefer automatic Wi-Fi refresh.
   - *(On Windows, install iTunes & iCloud from Apple's non-Microsoft-Store installer links listed on the Sideloadly page if you haven't already.)*
3. **Plug your iPhone into your computer** with a USB cable, unlock your iPhone, and tap **Trust This Computer** if prompted.
4. **Open Sideloadly:**
   - Drag and drop `CookCountyReleaseMonitor-v1.3.0-unsigned.ipa` into the **IPA** box.
   - Enter your free **Apple ID** email and click **Start** (enter your Apple ID password / 2FA code when asked — Sideloadly signs the app locally with Apple's servers for your phone).
   - *(Updating from an earlier version? Use the same Apple ID — Sideloadly updates the app in place and preserves your saved watchlist and history.)*
5. **Trust the app on your iPhone (first time only):**
   - If prompted for **Developer Mode** (iOS 16+), go to **Settings → Privacy & Security → Developer Mode** → toggle **ON** and restart your iPhone.
   - Go to **Settings → General → VPN & Device Management** → tap your Apple ID under *Developer App* → tap **Trust**.
6. **Open `Cook Release` on your iPhone:**
   - The app automatically syncs the live Cook County discharge board via `https://iic.ccsheriff.org/DetaineeDischarge`.
   - *(Optional)* Open the **Nearby** tab to enable local Bluetooth mesh chat with nearby volunteers.
   - *(Optional)* To receive local iPhone alerts for pinned booking numbers, imminent releases, or break timer return warnings, open the **Shift** tab and tap **Enable iPhone Notifications**.

> **7-Day Free Apple ID Refresh:** Free personal Apple ID signatures expire every 7 days. Re-run Sideloadly (or let AltStore / Sideloadly auto-refresh over Wi-Fi) to renew — your watchlist and shift history stay saved.

### Option 2: Build & Install From Source on Mac (Free with Xcode)

1. Install **Xcode** from the Mac App Store (free) and open it once to finish setup.
2. Open **Terminal** and generate the Xcode project:
   ```bash
   git clone https://github.com/oyesanyf/CookJailRelease.git
   cd CookJailRelease/ios
   brew install xcodegen
   xcodegen generate
   open CookJailRelease.xcodeproj
   ```
3. In Xcode, select the **CookJailRelease** target → **Signing & Capabilities** → check **Automatically manage signing** → pick your personal Apple ID under **Team** (change Bundle ID if prompted).
4. Plug in your iPhone, select it at the top of Xcode, press **Run (`Cmd+R`)**, then enable **Developer Mode** and **Trust** your Apple ID in iPhone Settings (Step 5 above).

### Option 3: Share With Volunteers & Families via TestFlight or App Store

To let anyone on iPhone install with a simple link (no computer, no 7-day limit):
1. Enroll in the [Apple Developer Program](https://developer.apple.com/programs/) (\$99/year).
2. Open `ios/CookJailRelease.xcodeproj` in Xcode, select your paid Developer Team under **Signing & Capabilities**, choose **Product → Archive**, and upload to **App Store Connect**.
3. Create a **TestFlight Public Link** (up to 10,000 iPhone testers) or submit for **Apple App Store** review using the compliance checklist in [`ios/APP_STORE_LISTING.md`](ios/APP_STORE_LISTING.md).

## Download & Install on Windows (`.msi` Installer + Windows Service)

Works on **Windows 10 and Windows 11 (64-bit / x64)** with **zero runtime dependencies** (built natively in Rust — no .NET, Java, or Python required).

- **Windows Installer + Background Service (`v1.3.2` `.msi`):** https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/CookCountyReleaseMonitor-v1.3.2-windows-x64.msi
- **Portable No-Install Executable (`v1.3.2` `.exe`):** https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/CookCountyReleaseMonitor-v1.3.2-windows-x64.exe
- **Windows SHA-256 Checksums:** https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/SHA256SUMS-windows.txt

### Step-by-Step Windows Install

1. **Download `CookCountyReleaseMonitor-v1.3.2-windows-x64.msi`** from the link above.
2. **Double-click the `.msi` file** and approve the Windows Installer prompt.
   - *(Because this is an independent, community-built open-source release without a paid commercial Authenticode certificate yet, Windows Defender SmartScreen may show "Windows protected your PC" — click **More info** → **Run anyway**. Note: Windows 11 PCs with **Smart App Control** turned **On** block all unsigned executables unless built/signed with a trusted code-signing certificate.)*
3. **Automatic Windows Service Setup:** The installer automatically:
   - Installs `cook-jail-release-windows.exe` to `C:\Program Files\Cook County Release Monitor\` (never modifies your system or user `PATH`).
   - Registers and starts the **`CookJailReleaseService`** Windows Service (`Startup type: Automatic`), which continuously monitors `https://iic.ccsheriff.org/DetaineeDischarge` every 3 minutes and stores 72-hour turnaround history strictly locally under `%ProgramData%\CookCountyReleaseMonitor\`.
   - Creates **Start Menu** and **Desktop** shortcuts named **Cook County Release Monitor**.
4. **Open the Dashboard:** Click the **Cook County Release Monitor** Desktop or Start Menu shortcut (or visit `http://127.0.0.1:47390/` in any browser). The local dashboard binds strictly to loopback (`127.0.0.1:47390`) and is never exposed to the network.

### Managing the Windows Service & CLI Modes

```powershell
# Check Windows Service status
Get-Service CookJailReleaseService

# Restart or stop the background service (Run PowerShell as Administrator)
Restart-Service CookJailReleaseService
Stop-Service CookJailReleaseService

# CLI modes supported by cook-jail-release-windows.exe
cook-jail-release-windows.exe              # Launch standalone desktop dashboard window
cook-jail-release-windows.exe --service    # Run under Windows Service Control Manager (SCM)
cook-jail-release-windows.exe --server     # Run foreground local server on http://127.0.0.1:47390
cook-jail-release-windows.exe --check-once # One-shot live check against CCSO discharge board
cook-jail-release-windows.exe --port 48000 # Override default loopback port (47390)
```

## Key Features

- **Portal-First CCSO `MvcGrid` Scraper & Fixed In-App Portal Viewer**: Starts from the official Cook County Sheriff's Office Discharge Tracker (`https://iic.ccsheriff.org/DetaineeDischarge`), dynamically resolves and validates its embedded `https://*.ccsheriff.org` board frame, reads Page 1 for the official server clock and total page count, and fetches remaining pages concurrently (`Semaphore(4)`) using lightweight `X-Requested-With: XMLHttpRequest` partial HTML requests (~4.8 KB per page). Tapping **Open Official Cook County Discharge Portal** opens a full-height in-app viewer that fixes Cook County's Bootstrap `.ratio.ratio-16x9` mobile iframe cropping bug so the full table displays cleanly on phones.
- **Friendly Nearby Bluetooth Chat (`Nearby` Tab — Bitchat v2 BLE Mesh Compatible)**: Opt-in, off-by-default peer-to-peer Bluetooth Low Energy mesh for volunteers and waiting families outside Division 5 — no phone numbers, accounts, or cell signal needed. Supports Android ↔ iOS interoperability over the public-domain Bitchat v2 BLE service UUID, one-tap volunteer shift check-ins, automatic offline Cook County board snapshot relay (`VIA MESH` badge), ephemeral per-shift random IDs, Mute/Block Peer, Clear History, and strict privacy isolation (private Watchlists and notes are never broadcast).
- **Accurate Progress & Hold Separation**: Parses the actual Bootstrap progress bar `style="width: X%"` (ignoring CCSO's hardcoded `aria-valuenow="75"`), ranks active releases by priority (`Being Discharged` -> active review), and cleanly separates **`NO GO` holds** (`NO GO - Other Case`, etc.) so volunteers aren't misled into waiting overnight when only holds remain.
- **Activity-Based Volunteer Break Window Advisor**: Continuously tracks shift monitoring span, time since the last observed discharge, board quiet duration (no status/progress movement), and elapsed-time-adjusted minimum exit estimates across active detainees. Whenever discharges pause or the queue clears, surfaces a dedicated **Volunteer Break Window** card with a conservative recommended break window and a one-tap **Guarded Break Timer** that keeps 3-minute Shift Mode polling and Imminent Release alerts active to call volunteers back immediately if releases resume early — and when **Nearby Bluetooth Chat** is active, automatically posts break start (with estimated return time), return, completion, and early-interruption updates to nearby teammates.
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

# Run opt-in live integration smoke test against https://iic.ccsheriff.org/DetaineeDischarge
.\gradlew.bat testDebugUnitTest -DrunLiveCcsoTest=true

# Run Android Lint, build Debug APK and Play Store Release AAB
.\gradlew.bat lintDebug assembleDebug bundleRelease
```

## iPhone / iOS App (`ios/`)

A native **Swift + SwiftUI** iPhone & iPad app (iOS 16+, zero external dependencies) lives under [`ios/`](ios/) with full feature parity to the Android app:

- **Core Swift Package (`ios/CookJailReleaseCore/`):** 4-column CCSO `MvcGrid` HTML parser, bounded concurrent `URLSession` XHR scraper, cross-sectional & 72-hour longitudinal analytics engine, clean-room Bitchat v2 BLE packet codec & offline board summary serializer, on-device JSON stores, Shift Handoff Report formatter, and deterministic `XCTest` + `URLProtocol` integration tests.
- **SwiftUI App (`ios/CookJailReleaseApp/`):** 4-tab interface (**Queue**, **Stats** with Apple `Charts` queue-length sparkline, **Nearby** Bluetooth shift mesh chat, and **Shift**), full-height in-app Official Portal `WKWebView` viewer, Night Shift & Daylight themes, Booking # search & pinned Watchlist, local `UNUserNotificationCenter` alerts, Keep Screen Awake, and one-tap Shift Handoff Report sharing.
- **Xcode Project Spec (`ios/project.yml`):** Generates `CookJailRelease.xcodeproj` cleanly via [XcodeGen](https://github.com/yonaskolb/XcodeGen).

### Run iOS Unit & Integration Tests (macOS CLI)

```bash
cd ios/CookJailReleaseCore
swift test
```

See the **Download & Install on iPhone (iOS `.ipa`)** section above for step-by-step Sideloadly / AltStore / Xcode install instructions and [`ios/APP_STORE_LISTING.md`](ios/APP_STORE_LISTING.md) for TestFlight, App Store submission, and Apple Guideline 5.2.1 compliance details.

## Windows Desktop App & Service (`windows/`)

A native **Rust** Windows Service + Desktop App + WiX v5 `.msi` installer lives under [`windows/`](windows/) with full feature parity to the mobile apps:

- **Core Rust Service, Scraper & Native WinRT BLE Mesh (`windows/src/`):** Semaphore-bounded (`Semaphore(4)`) concurrent `reqwest` (`rustls-tls`) + `scraper` CCSO `MvcGrid` parser with fail-closed `https://*.ccsheriff.org` iframe validation, cross-sectional & 72-hour longitudinal analytics (mean/median/IQR/SD, 95% Student-$t$ CI, Volunteer Break Window Advisor & Guarded Break Timer), clean-room **Bitchat v2 BLE Mesh** (`mesh.rs` + native WinRT `ble_windows.rs` Central & Peripheral transport for Android ↔ iPhone ↔ Windows shift chat, automatic break announcements, and offline board relay), atomic local JSON persistence, Shift Handoff Report generator, and native `windows-service` SCM integration (`CookJailReleaseService`).
- **Loopback Web Dashboard (`windows/ui/`):** Single-binary embedded 4-tab UI (**Queue**, **Stats & Break**, **Nearby**, **Shift & Service**) served strictly on `127.0.0.1:47390` with embedded `/favicon.ico`, `/icon-32.png`, `/icon-192.png`, and `/manifest.webmanifest` (for native Edge/Chrome `--app=` window titlebar & taskbar icons), Modern Web Guidance collapsible `<details>` accordions, `light-dark()` + `prefers-color-scheme` dark mode, zero `innerHTML` DOM construction, strict CSP, and Fetch Metadata (`Sec-Fetch-Site`) CSRF protection.
- **WiX v5 MSI Installer (`windows/installer/CookCountyReleaseMonitor.wxs`):** Per-machine installer configuring `ServiceInstall`/`ServiceControl` for `CookJailReleaseService`, Start Menu & Desktop shortcuts, and CI-verified zero `<Environment>` / `PATH` mutations.

```powershell
# Build, run Rust tests, package WiX v5 .msi, verify MSI tables, and run live CCSO smoke check
powershell -ExecutionPolicy Bypass -File windows\build_and_verify.ps1
```

## Google Play & App Store Readiness

See [PLAY_STORE_LISTING.md](PLAY_STORE_LISTING.md), [ios/APP_STORE_LISTING.md](ios/APP_STORE_LISTING.md), and [PRIVACY_POLICY.md](PRIVACY_POLICY.md) for store compliance checklists, privacy declarations, and release signing instructions.
