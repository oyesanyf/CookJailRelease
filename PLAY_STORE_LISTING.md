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
- **Built for Overnight Shifts:** Night-Shift dark theme, safe 3-minute Shift Mode auto-refresh, optional Keep Screen Awake, offline cache resilience, and one-tap **Shift Handoff Report** sharing to Signal, WhatsApp, or SMS.

**IMPORTANT DISCLAIMER (INDEPENDENT COMMUNITY APP):**
Cook County Release Monitor is an independent community support tool and is **NOT affiliated with, endorsed by, or representing the Cook County Sheriff's Office or any government entity**.

**Official Public Data Source:**
All live status information is sourced directly from the Cook County Sheriff's Office public Detainee Discharge Tracker:
- Official Portal: https://iic.ccsheriff.org/DetaineeDischarge
- Direct Board: https://detaineedischargeex.ccsheriff.org/
- Individual in Custody Locator: https://iic.ccsheriff.org/IndividualInCustodyLocator

Discharge processing times vary and may take up to 5 hours or longer depending on administrative review, property clearance, or holds. Wait estimates are informational only.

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
