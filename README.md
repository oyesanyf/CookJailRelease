# Cook County Release Monitor (Android, iPhone, Windows & macOS)

> [!IMPORTANT]
> ## Install Here — Current Release
> Only **one current install package per platform** is published in this repository so you always get the latest version. Click **Install Here** for your device below:
>
> | Platform | Current Version | Click to Install | Notes |
> | :--- | :--- | :--- | :--- |
> | **Android** (8.0+) | **`v1.3.6`** (Signed APK) | **[Install Here — Android (`.apk`)](https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/CookCountyReleaseMonitor-v1.3.6.apk)** | Cryptographically signed; installs or updates in place (keeps watchlist) |
> | **iPhone / iPad** (iOS 16+) | **`v1.3.6`** (`arm64` IPA) | **[Install Here — iPhone (`.ipa`)](https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/CookCountyReleaseMonitor-v1.3.6-unsigned.ipa)** | Install free via [Sideloadly](https://sideloadly.io/) or [AltStore](https://altstore.io/) |
> | **Windows** (10 / 11 x64) | **`v1.3.6`** (MSI + Service) | **[Install Here — Windows (`.msi`)](https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/CookCountyReleaseMonitor-v1.3.6-windows-x64.msi)** | Native Rust service + 2-way Bluetooth chat + fast install; unsigned (*More info -> Run anyway*) |
> | **macOS** (13+ Apple Silicon & Intel) | **`v1.3.6`** (Universal DMG) | **[Install Here — macOS (`.dmg`)](https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/CookCountyReleaseMonitor-v1.3.6-macOS.dmg)** | Native SwiftUI + 2-way Bluetooth chat; unsigned (*Right-click -> Open*) |
>
> **Current Release Page:** [https://github.com/oyesanyf/CookJailRelease/releases/latest](https://github.com/oyesanyf/CookJailRelease/releases/latest)
>
> **No uninstall needed when updating** — installing the current version updates in place and keeps your saved watchlist, settings, and 72-hour history intact.

An independent, privacy-first **Android, iPhone (iOS), Windows, and macOS** application built for Chicago community support volunteers and family members waiting outside the Cook County Department of Corrections (Division 5, 2700 S. California Ave).

> **Disclaimer:** Independent community support tool — **not** affiliated with, endorsed by, or operated by the Cook County Sheriff's Office or any government entity. All live status data is read directly from the public [Cook County Sheriff's Office Detainee Discharge Tracker](https://iic.ccsheriff.org/DetaineeDischarge).

---

## Download & Install on Android (Signed APK — `v1.3.6`)

Works on any Android phone running **Android 8.0 or newer** (no Google Play Store required). The APK is **cryptographically signed** with our release key (`SHA-256: 5afc22f3...a9`), so it installs directly and updates smoothly over older versions.

1. **Tap to download:** **[Install Here — Android (`CookCountyReleaseMonitor-v1.3.6.apk`)](https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/CookCountyReleaseMonitor-v1.3.6.apk)**
2. **Open the downloaded file** from your browser's download notification or your phone's **Files / Downloads** app.
3. **Allow installation from your browser / Files app** (first time only):
   - If Android shows *"For your security, your phone currently isn't allowed to install unknown apps from this source"*, tap **Settings** → toggle **Allow from this source** ON → tap **Back**.
4. **Confirm install (or update):**
   - Tap **Install** (or **Update** if you already installed an earlier version — your saved watchlist, shift settings, and history stay intact).
   - If Google Play Protect shows *"Unrecognized app"* or *"Blocked by Play Protect"* (normal for direct APK installs before Google Play Store listing), tap **More details** → **Install anyway**.
5. **Open `Cook Release Monitor`:**
   - Automatically syncs the live Cook County discharge board via `https://iic.ccsheriff.org/DetaineeDischarge`.
   - *(Optional)* Open the **Nearby** tab and toggle **Nearby Bluetooth Chat** ON to chat with nearby Android, iPhone, Windows, and Mac volunteers over Bluetooth without cell signal.
   - *(Optional)* Open the **Shift** tab and tap **Enable Android Notifications** for pinned booking, imminent release, and break return alerts.

---

## Download & Install on iPhone (iOS `.ipa` — `v1.3.6`)

Works on any iPhone or iPad running **iOS 16.0 or newer**.

- **Direct Download:** **[Install Here — iPhone (`CookCountyReleaseMonitor-v1.3.6-unsigned.ipa`)](https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/CookCountyReleaseMonitor-v1.3.6-unsigned.ipa)**

> **Signing Note for iPhone:** Unlike Android `.apk` files, iOS does not allow installing a `.ipa` directly from Safari until published on Apple TestFlight / App Store. You can install it for free from any **Windows PC or Mac** using your free Apple ID below.

### Option 1 (Easiest — Windows or Mac): Install with Sideloadly (Free)

1. Download **[CookCountyReleaseMonitor-v1.3.6-unsigned.ipa](https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/CookCountyReleaseMonitor-v1.3.6-unsigned.ipa)** onto your Windows PC or Mac.
2. Install **[Sideloadly](https://sideloadly.io/)** (free for Windows & macOS) — or **[AltStore](https://altstore.io/)** for automatic Wi-Fi refresh.
   - *(On Windows, install Apple's non-Microsoft-Store iTunes & iCloud installers linked on the Sideloadly page if not already installed.)*
3. Plug your iPhone into your computer via USB, unlock it, and tap **Trust This Computer**.
4. Drag `CookCountyReleaseMonitor-v1.3.6-unsigned.ipa` into Sideloadly, enter your free **Apple ID**, and click **Start**.
5. **First time only on your iPhone:**
   - Enable **Developer Mode** (*Settings → Privacy & Security → Developer Mode* → ON → restart).
   - Trust your Apple ID (*Settings → General → VPN & Device Management* → tap your Apple ID → **Trust**).
6. Open **Cook Release** on your iPhone. *(Free Apple ID signatures renew every 7 days via Sideloadly/AltStore; your watchlist and history stay saved.)*

### Option 2: Build & Install From Source on Mac (Free with Xcode)

```bash
git clone https://github.com/oyesanyf/CookJailRelease.git
cd CookJailRelease/ios
brew install xcodegen
xcodegen generate
open CookJailRelease.xcodeproj
```

Select the **CookJailRelease** target → **Signing & Capabilities** → **Automatically manage signing** → pick your personal Apple ID under **Team**, plug in your iPhone, and press **Run (`Cmd+R`)**.

---

## Download & Install on Windows (`.msi` Installer + Windows Service — `v1.3.6`)

Works on **Windows 10 and Windows 11 (64-bit / x64)** with **zero runtime dependencies** (built natively in Rust — no .NET, Java, or Python required).

- **Direct Download:** **[Install Here — Windows (`CookCountyReleaseMonitor-v1.3.6-windows-x64.msi`)](https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/CookCountyReleaseMonitor-v1.3.6-windows-x64.msi)**

### Step-by-Step Windows Install

1. Click **[Install Here — Windows (`.msi`)](https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/CookCountyReleaseMonitor-v1.3.6-windows-x64.msi)** to download.
2. Double-click the `.msi` file and approve the Windows Installer prompt.
   - **Unsigned-app caution:** Because this is a free, open-source community release without a paid commercial Authenticode certificate yet, Windows Defender SmartScreen may warn *"Windows protected your PC"*. It is **not** a virus — click **More info** → **Run anyway**. *(Note: Windows 11 PCs with **Smart App Control** set to **On** block unsigned apps until signed with a commercial cert.)*
3. **Automatic Windows Service Setup:** Installs `cook-jail-release-windows.exe` to `C:\Program Files\Cook County Release Monitor\`, registers and starts **`CookJailReleaseService`** (`Startup: Automatic`, loopback-only `http://127.0.0.1:47390`, never modifies `PATH`), and creates **Desktop** and **Start Menu** shortcuts.
4. Click **Cook County Release Monitor** on your Desktop or Start Menu to open the 4-tab dashboard (**Queue**, **Stats & Break**, **Nearby** 2-way Bluetooth chat, and **Shift & Service**).

```powershell
# Manage the Windows Service (PowerShell as Administrator)
Get-Service CookJailReleaseService
Restart-Service CookJailReleaseService
Stop-Service CookJailReleaseService
```

---

## Download & Install on macOS (Universal `.dmg` — `v1.3.6`)

Works natively on **macOS 13 (Ventura) or newer** on both **Apple Silicon (M1/M2/M3/M4)** and **Intel Macs** (Universal binary) with native **CoreBluetooth 2-Way Nearby Shift Chat**, Apple `Charts`, full-height `WKWebView` Official Portal viewer, and local Mac notifications.

- **Direct Download:** **[Install Here — macOS (`CookCountyReleaseMonitor-v1.3.6-macOS.dmg`)](https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/CookCountyReleaseMonitor-v1.3.6-macOS.dmg)**

### Step-by-Step macOS Install

1. Click **[Install Here — macOS (`.dmg`)](https://github.com/oyesanyf/CookJailRelease/releases/download/v1.3.0/CookCountyReleaseMonitor-v1.3.6-macOS.dmg)** to download.
2. Double-click `CookCountyReleaseMonitor-v1.3.6-macOS.dmg` and drag **Cook County Release Monitor** into the **Applications** folder.
3. **First launch (unsigned Gatekeeper note):** Because this free community release is not notarized with a paid Apple Developer ID yet, macOS may say it *"cannot be opened because the developer cannot be verified"* — it is **not** a virus:
   - Open your **Applications** folder, **Right-click (or Control-click)** **Cook County Release Monitor**, and choose **Open** → click **Open** (or go to **System Settings → Privacy & Security → Open Anyway**).
4. **Enable Nearby Bluetooth Chat (Optional):** Open the **Nearby** tab, toggle **Nearby Bluetooth Chat** ON, and click **Allow** when macOS asks for Bluetooth access to chat with nearby Android, iPhone, Windows, and Mac volunteers.

---

## Key Features (Across All 4 Platforms)

- **Two-Way Nearby Bluetooth Chat (`Nearby` Tab — Bitchat v2 BLE Mesh):** Opt-in, off-by-default peer-to-peer Bluetooth Low Energy mesh for volunteers and waiting families outside Division 5 — no phone numbers, accounts, or cell signal needed. Interoperates across **Android ↔ iPhone ↔ Windows ↔ macOS** over the public-domain Bitchat v2 BLE service UUID (`F47B5E2D-4A9E-4C5A-9B3F-8E1D2C3A4B5C`), with serialized GATT MTU negotiation, live `2-Way BLE (out / sub)` connection telemetry, one-tap volunteer check-ins, automatic break start/return/interruption announcements, offline Cook County board relay (`VIA MESH`), ephemeral shift IDs, Mute/Block Peer, Clear History, and strict privacy isolation (private Watchlists are never broadcast).
- **Portal-First CCSO `MvcGrid` Scraper & Fixed In-App Portal Viewer:** Starts from `https://iic.ccsheriff.org/DetaineeDischarge`, validates its embedded `https://*.ccsheriff.org` board frame fail-closed, reads Page 1 for the official server clock and total page count, and fetches remaining pages concurrently (`Semaphore(4)`). Includes a full-height in-app Official Portal viewer that fixes Cook County's `.ratio.ratio-16x9` mobile iframe cropping bug.
- **Cleaner Collapsible Pages & Hold Separation:** Decluttered **Queue**, **Stats**, **Nearby**, and **Shift** screens with one-tap **Expand All / Collapse All** controls. Parses real Bootstrap progress widths (`style="width: X%"`), prioritizes `Being Discharged` exits, and cleanly separates `NO GO` holds.
- **Activity-Based Volunteer Break Window Advisor & Guarded Timer:** Tracks shift monitoring span, time since last discharge, board quiet duration, and earliest active exit estimate; recommends safe break windows with a one-tap Guarded Break Timer that calls volunteers back immediately if an imminent release appears and auto-posts break updates to Nearby Bluetooth Chat.
- **Cross-Sectional & 72-Hour Longitudinal Statistics:** Mean, Median (P50), IQR (P25–P75), SD, 72-hour empirical turnaround with 95% Student-$t$ CI, rolling 60-min / 3-hour pace, Queue Clearance ETA, stage distribution, and `YYYYMMDD` intake cohort breakdown.

---

## Build & Test From Source

### Android (`app/`)
```powershell
.\gradlew.bat testDebugUnitTest lintDebug assembleDebug bundleRelease
```

### iOS & macOS Core + Apps (`ios/`, `macos/`)
```bash
# Run Swift unit, scraper, analytics, and 2-way Bitchat chat tests
cd ios/CookJailReleaseCore && swift test --parallel

# Build Universal macOS app via XcodeGen
cd ../../macos && xcodegen generate && open CookJailReleaseMac.xcodeproj
```

### Windows Rust Service, Desktop App & WiX v5 MSI (`windows/`)
```powershell
powershell -ExecutionPolicy Bypass -File windows\build_and_verify.ps1
```

## Store Compliance & Privacy

See [PLAY_STORE_LISTING.md](PLAY_STORE_LISTING.md), [ios/APP_STORE_LISTING.md](ios/APP_STORE_LISTING.md), and [PRIVACY_POLICY.md](PRIVACY_POLICY.md) for store compliance checklists, privacy declarations, and release signing instructions (`Package ID: org.chicago.cookjailrelease`, Android Signing Cert SHA-256: `5afc22f3b7ceecf6bbb8891caa57bc1f34c5c90703d1b4caedd4603a74a254a9`).
