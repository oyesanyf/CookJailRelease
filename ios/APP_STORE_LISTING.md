# Cook County Release Monitor — iOS / iPhone Build & App Store Guide

## 1. Quick Start on Mac (Xcode 15+ / iOS 16+)

This repository contains the complete native **Swift + SwiftUI** iPhone application under `ios/`:

- `ios/CookJailReleaseCore/` — Zero-dependency Swift Package (`Package.swift`) with the CCSO 4-column HTML parser, concurrent `URLSession` XHR scraper, longitudinal analytics engine, clean-room Bitchat v2 BLE packet codec, on-device persistence stores, shift report formatter, and full `XCTest` suite.
- `ios/CookJailReleaseApp/` — Native SwiftUI iPhone & iPad interface (`Queue`, `Stats` with Apple `Charts`, `Nearby` optional Bluetooth shift chat, and `Shift`), full-height in-app Official Portal `WKWebView` viewer, local `UNUserNotificationCenter` shift alerts, Night Shift & Daylight palettes, `Info.plist`, and `1024x1024` App Store icon.
- `ios/project.yml` — Declarative [XcodeGen](https://github.com/yonaskolb/XcodeGen) specification that generates `CookJailRelease.xcodeproj`.

### Run Unit & Integration Tests (macOS CLI)

```bash
cd ios/CookJailReleaseCore
swift test
```

### Install Prebuilt `.ipa` on iPhone (Windows or Mac — Free via Sideloadly / AltStore)

A prebuilt unsigned `arm64` `.ipa` (`CookCountyReleaseMonitor-v1.2.1-unsigned.ipa`) is built on macOS in `iOS CI` and published on the [GitHub Releases](https://github.com/oyesanyf/CookJailRelease/releases/latest) page:

1. Download `CookCountyReleaseMonitor-v1.2.1-unsigned.ipa` on your Windows PC or Mac.
2. Install [Sideloadly](https://sideloadly.io/) (or [AltStore](https://altstore.io/)).
3. Plug in your iPhone via USB, unlock it, and tap **Trust This Computer**.
4. Drop the `.ipa` into Sideloadly, sign in with your free Apple ID, and click **Start**.
5. On your iPhone, enable **Settings → Privacy & Security → Developer Mode** (if prompted, restart) and trust your Apple ID under **Settings → General → VPN & Device Management**.

### Generate Xcode Project & Run on Your iPhone (Mac + Free Personal Apple ID)

Apple does not allow installing unsigned `.ipa` files directly from a web browser link the way Android installs `.apk` files. However, anyone with a Mac can install **Cook County Release Monitor** onto their own iPhone for free with Xcode:

1. Install **Xcode** from the Mac App Store and install **XcodeGen**:
   ```bash
   brew install xcodegen
   ```
2. Generate and open the Xcode project:
   ```bash
   cd ios
   xcodegen generate
   open CookJailRelease.xcodeproj
   ```
3. In Xcode, select the **CookJailRelease** target → **Signing & Capabilities**:
   - Check **Automatically manage signing**.
   - Select your personal Apple ID under **Team** (no paid developer account required for personal device install).
   - If Xcode says the bundle identifier is already taken, change **Bundle Identifier** from `org.chicago.cookjailrelease` to something unique (for example `org.chicago.cookjailrelease.yourname`).
4. Plug in your iPhone via USB, unlock it, tap **Trust This Computer** if prompted, select your iPhone at the top of Xcode, and press **Run (`Cmd+R`)**.
5. On your iPhone (first time only):
   - If prompted for **Developer Mode** (iOS 16+), go to **Settings → Privacy & Security → Developer Mode**, toggle it **ON**, and restart your iPhone.
   - Go to **Settings → General → VPN & Device Management** → tap your Apple ID → **Trust**, then open **Cook Release**.
   - *(Optional)* Open the **Shift & Info** tab and tap **Enable iPhone Notifications** for watchlist and shift alerts.

> Note: Free personal Apple ID profiles expire every 7 days and can be refreshed by clicking **Run** again in Xcode. For permanent sharing with volunteers via **TestFlight** (up to 10,000 testers via a public link) or the **Apple App Store**, enroll in the Apple Developer Program (\$99/year).

---

## 2. Apple App Store Listing Metadata

- **App Name:** Cook County Release Monitor
- **Subtitle:** Cook County discharge queue tool
- **Bundle Identifier:** `org.chicago.cookjailrelease`
- **Primary Category:** Utilities (Secondary: Reference)
- **Age Rating:** 4+
- **Minimum iOS Version:** iOS 16.0
- **Pricing:** Free (No Ads, No In-App Purchases, No Subscriptions)
- **Export Compliance (`ITSAppUsesNonExemptEncryption`):** `NO` (uses standard Apple OS HTTPS/TLS only)

### Description

> Cook County Release Monitor is an independent, volunteer-built community support tool for Chicago families, loved ones, and overnight release volunteers waiting outside the Cook County Department of Corrections (Division 5, 2700 S. California Ave).
>
> **Important Disclaimer:** This app is an independent community support tool and is NOT affiliated with, endorsed by, or operated by the Cook County Sheriff's Office, Cook County, or any government entity. All live release status data is retrieved directly from the publicly accessible Cook County Sheriff's Office Detainee Discharge Tracker (`https://iic.ccsheriff.org/DetaineeDischarge`).
>
> **Key Features:**
> - **Live Multi-Page Release Board:** Syncs every page of the public discharge board concurrently and ranks active discharges (`Being Discharged` first) while clearly separating `NO GO` holds.
> - **Booking Search & Watchlist:** Search any booking number across all categories and pin a loved one's booking number to receive local iPhone notifications when they appear, advance, or are discharged.
> - **Live Queue Statistics & Sparkline:** Tracks active queue length over time with an interactive chart, remaining wait estimates (mean, median, IQR, standard deviation), rolling 60-minute and 3-hour release pace, estimated queue clearance time, and empirical 72-hour turnaround observations stored only on your device.
> - **Volunteer Break Window Advisor & Guarded Timer:** Uses live imminent counts, observed release pace, and board quiet duration to highlight genuine discharge pauses and run a guarded break timer that alerts you early if exits resume.
> - **Optional Nearby Bluetooth Chat (`Nearby` Tab):** Off-by-default peer-to-peer Bluetooth mesh (Bitchat v2 compatible) to coordinate shift coverage and relay public Cook County board counts to nearby phones when cell reception drops — ephemeral per-shift IDs, zero phone numbers, watchlists never transmitted.
> - **Built for Overnight Shifts:** Night-Shift dark theme, Keep Screen Awake toggle, full-height in-app Official Portal viewer, 3-minute Shift Mode auto-refresh, offline snapshot fallback, and one-tap Shift Handoff Report sharing to Messages, Signal, or WhatsApp.
> - **100% Private:** Zero accounts, zero analytics, zero third-party SDKs, and zero intermediate servers.

---

## 3. App Store Review Guidelines & Privacy Nutrition Label

### Guideline 5.2.1 / Public Government Data Compliance
- The app displays an explicit non-affiliation disclaimer banner on both the **Queue** tab and the **Shift & Info** tab, clearly linking to the official public Cook County Sheriff's Office source URLs:
  - `https://iic.ccsheriff.org/DetaineeDischarge`
  - `https://iic.ccsheriff.org/IndividualInCustodyLocator`
- The app does not use official government seals, badges, or impersonated branding.
- **Reviewer Notes Tip:** Mention explicitly in App Review Notes that this is an independent community volunteer utility reading the public, unauthenticated Cook County Sheriff's Office Detainee Discharge Tracker directly on-device, with prominent disclaimers and direct links to the official `.org` source.

### App Privacy Nutrition Label (App Store Connect)
- **Data Collection:** **Data Not Collected**
  - The app contains **zero** analytics, crash reporters, ad SDKs, or developer backend servers.
  - All requests go exclusively from the user's iPhone over HTTPS to `https://iic.ccsheriff.org/DetaineeDischarge` (and its embedded `*.ccsheriff.org` discharge frame).
  - Watchlist booking numbers, preferences, cached board snapshots, and 72-hour queue observations stay strictly in the app's local `Application Support` sandbox and are deleted when the app is uninstalled.
- **Privacy Policy URL:** `https://github.com/oyesanyf/CookJailRelease/blob/main/PRIVACY_POLICY.md`
