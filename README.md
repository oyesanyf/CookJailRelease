# Cook County Release Monitor (Android)

An independent, privacy-first Android application built for Chicago community support volunteers and family members waiting outside the Cook County Department of Corrections (Division 5, 2700 S. California Ave).

> **Disclaimer:** Independent community support tool — **not** affiliated with, endorsed by, or operated by the Cook County Sheriff's Office or any government entity. All live status data is read directly from the public [Cook County Sheriff's Office Detainee Discharge Tracker](https://iic.ccsheriff.org/DetaineeDischarge).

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

## Google Play Readiness

See [PLAY_STORE_LISTING.md](PLAY_STORE_LISTING.md) and [PRIVACY_POLICY.md](PRIVACY_POLICY.md) for the Google Play Misleading Claims compliance checklist, Data Safety answers, and release signing instructions.
