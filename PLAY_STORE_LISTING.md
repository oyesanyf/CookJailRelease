# Google Play Store Listing & Compliance Package

## App Identity
- **App Name:** Cook County Release Monitor
- **Application ID:** `org.chicago.cookjailrelease`
- **Category:** Tools / Lifestyle (Community Support)
- **Short Description (<= 80 chars):**
  Monitor Cook County Jail discharge queues, wait stats & booking release alerts.

## Full Description (Google Play Government Data Compliant)

Cook County Release Monitor is an independent community tool built for Chicago mutual-aid volunteers and families waiting outside Cook County Department of Corrections (2700 S. California Ave / Division 5).

Instead of manually refreshing paginated tables in a mobile browser all night, volunteers and loved ones get an instant, night-shift-ready view of the live Cook County discharge queue:

- **Live Queue Decision Banner:** Instantly see how many detainees are **Imminent (`Being Discharged`)**, **Actively Reviewing**, **Blocked / `NO GO` Holds** (separated so volunteers aren't misled into waiting all night for holds), or **Already Discharged (`YES`)**.
- **Instant Booking Number Lookup & Watchlist:** Search any booking number (such as `20260610163`), view its progress bar percentage, official stage, board page/row, and pin bookings (even before they appear on the board) for local Android status-change notifications.
- **Queue & Wait Time Statistics:** Mean, median (50th percentile), interquartile spread (IQR 25–75%), standard deviation, rolling 60-minute & 3-hour release throughput, queue clearance ETA, stage breakdown, and `YYYYMMDD` intake cohort age breakdown.
- **Empirical Shift Turnaround Tracking:** On-device 72-hour history measures real observed turnaround times (with 95% confidence intervals) and `Being Discharged -> Discharged` exit times during your shift.
- **Activity-Based Volunteer Break Advisor:** Detects discharge pauses and clear-queue periods from live shift activity, recommending safe break windows with a one-tap Guarded Break Timer that calls volunteers back early if imminent releases resume.
- **Optional Nearby Bluetooth Shift Chat (`Nearby` Tab):** Off-by-default peer-to-peer Bluetooth Low Energy mesh (Bitchat v2 compatible) for coordinating shift coverage and relaying public Cook County board counts to nearby phones when cell signal drops outside Division 5 — no accounts, phone numbers, or watchlist transmission.
- **Built for Overnight Shifts:** Night-Shift dark theme, safe 3-minute Shift Mode auto-refresh, optional Keep Screen Awake, full-height in-app Official Portal viewer, offline cache resilience, and one-tap **Shift Handoff Report** sharing to Signal, WhatsApp, or SMS.

**IMPORTANT DISCLAIMER (INDEPENDENT COMMUNITY APP):**
Cook County Release Monitor is an independent community support tool and is **NOT affiliated with, endorsed by, or representing the Cook County Sheriff's Office or any government entity**.

**Official Public Data Source:**
All live status information is sourced directly from the Cook County Sheriff's Office public Detainee Discharge Tracker:
- Official Discharge Tracker Portal: https://iic.ccsheriff.org/DetaineeDischarge
- Individual in Custody Locator: https://iic.ccsheriff.org/IndividualInCustodyLocator

Discharge processing times vary and may take up to 5 hours or longer depending on administrative review, property clearance, or holds. Wait estimates are informational only.

## Ready-to-Upload Store Graphics (`play-store-assets/`)
- **App Icon (512×512 PNG):** `play-store-assets/icon_512x512.png`
- **Feature Graphic (1024×500 PNG):** `play-store-assets/feature_graphic_1024x500.png`
- **Phone Screenshots (1080×2400 PNG):**
  1. `play-store-assets/screenshots/01_queue_night_shift_live_stats.png`
  2. `play-store-assets/screenshots/02_queue_daylight.png`
  3. `play-store-assets/screenshots/03_statistics_trend_and_wait.png`
  4. `play-store-assets/screenshots/04_shift_controls_and_watchlist.png`
- **Privacy Policy URL:** `https://github.com/oyesanyf/CookJailRelease/blob/main/PRIVACY_POLICY.md`

## Google Play Console Pre-Publish Checklist
1. **Government Apps Declaration (Play Console -> App Content):**
   - Select **No** ("Not an official government app").
   - Provide the official public source URL (`https://iic.ccsheriff.org/DetaineeDischarge`).
   - Confirm the clear non-affiliation disclaimer appears both in the Store Listing and inside the app (included on both the **Queue** footer and the **Shift & Info** screen).
2. **Data Safety Form:**
   - Does your app collect or share any of the required user data types? **No**.
   - Host `PRIVACY_POLICY.md` (e.g., GitHub Pages or raw GitHub URL) and enter its URL in Play Console.
3. **Generate Release Signing Key & Signed `.aab`:**
   ```powershell
   keytool -genkeypair -v -keystore cookjailrelease-upload.jks -keyalg RSA -keysize 2048 -validity 10000 -alias upload
   ```
   Configure signing in Android Studio (**Build -> Generate Signed App Bundle / APK -> Android App Bundle**) or via Gradle signing config, then upload `app/build/outputs/bundle/release/app-release.aab` to Play Console Internal Testing -> Production.
