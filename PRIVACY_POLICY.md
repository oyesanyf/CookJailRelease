# Privacy Policy — Cook County Release Monitor

**Effective Date:** December 9, 2026  
**Application / Bundle ID:** `org.chicago.cookjailrelease`

## 1. Overview & Independent Community Status

**Cook County Release Monitor** is an independent, community-built Android & iOS application designed to help Chicago volunteer groups and family members monitor public detainee discharge progress at the Cook County Department of Corrections (2700 S. California Ave, Division 5).

This application is **not** affiliated with, endorsed by, sponsored by, or operated by the Cook County Sheriff's Office (CCSO) or any other government agency.

## 2. Data We Collect (None)

We do **not** collect, transmit, sell, rent, or share any personal information, analytics, crash telemetry, advertising identifiers, or location data.

- No user accounts or sign-ins are required.
- No third-party analytics, tracking SDKs, or ad networks are included in the app.

## 3. On-Device Local Storage

To calculate empirical shift turnaround statistics and deliver local status-change alerts, the app stores the following files **strictly on your Android device** inside private app storage:

- `observations.json`: Timestamps recording when public booking numbers were first observed on the Cook County discharge board and when their status changed (automatically pruned after 72 hours).
- `last_snapshot.json`: Most recent discharge board snapshot for offline resilience when cellular signal drops outside the facility.
- `watchlist.json`: Booking numbers and optional notes that you manually pin for status-change alerts.
- `preferences.json`: Your local display, shift auto-refresh, and alert toggle settings.

You can clear all locally stored data at any time through Android **Settings → Apps → Cook Release Monitor → Storage → Clear storage**, or by uninstalling the app.

## 4. Network Requests

The app communicates over HTTPS exclusively with the public Cook County Sheriff's Office Detainee Discharge Tracker:
- `https://iic.ccsheriff.org/DetaineeDischarge` (and its embedded `*.ccsheriff.org` discharge table frame)

When you explicitly tap official source links inside the app, your system web browser opens:
- `https://iic.ccsheriff.org/DetaineeDischarge`
- `https://iic.ccsheriff.org/IndividualInCustodyLocator`
- `https://cookcountysheriffil.gov/privacy-policy/`

Your use of Cook County Sheriff's Office websites is governed by the Cook County Sheriff's Office Privacy Policy.

## 5. Optional Nearby Bluetooth Chat (Local BLE Mesh)

The **Nearby** tab includes an optional, **off-by-default** peer-to-peer Bluetooth Low Energy (BLE) shift chat compatible with the public-domain Bitchat v2 BLE mesh protocol:

- **Strictly Opt-In:** Bluetooth scanning, advertising, and permission prompts never run unless you explicitly toggle **Nearby Bluetooth Chat** ON.
- **Ephemeral Per-Shift Identity:** Each session generates a random ephemeral handle (e.g., `Div5-A3F1`) without advertising your phone name, account, or phone number.
- **Zero Private Watchlist Transmission:** Your pinned Watchlist booking numbers, personal notes, and searches stay strictly on your phone and are **never** serialized or broadcast over Bluetooth.
- **Public Local Range & Offline Board Relay:** Messages sent in the Nearby tab and compact public Cook County board count summaries (`[CCRM-SNAP-v1]`) are readable by nearby devices within local Bluetooth range. Messages remain in ephemeral RAM only (capped at 80 messages) and can be cleared instantly with the **Clear** button; individual peers can be muted/blocked locally at any time.

## 6. Device Permissions

- **Network (`INTERNET`, `ACCESS_NETWORK_STATE`):** Required solely to fetch the public Cook County discharge board over HTTPS.
- **Notifications (`POST_NOTIFICATIONS` on Android 13+, `UNUserNotificationCenter` on iOS — optional):** Requested only if you opt into local watchlist, imminent release, or volunteer break timer alerts.
- **Bluetooth (optional, only when enabling Nearby Chat):**
  - Android 12+: `BLUETOOTH_SCAN` (declared with `neverForLocation`), `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT`.
  - Android 8–11: `ACCESS_FINE_LOCATION` (required by legacy Android OS Bluetooth scanning APIs; GPS location is never read, stored, or transmitted).
  - iOS 16+: `NSBluetoothAlwaysUsageDescription` (CoreBluetooth local peer-to-peer mesh only).

## 7. Contact

For questions, bug reports, or privacy inquiries regarding this independent open-source community tool, please open an issue at:
https://github.com/oyesanyf/CookJailRelease/issues
