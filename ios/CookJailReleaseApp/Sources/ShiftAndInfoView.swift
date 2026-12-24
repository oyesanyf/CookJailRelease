import SwiftUI
import CookJailReleaseCore

struct ShiftAndInfoView: View {
    @ObservedObject var viewModel: DischargeViewModel
    let onOpenOfficialPortal: () -> Void
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.openURL) private var openURL

    @State private var newBooking = ""
    @State private var newNote = ""
    @State private var expandControls = true
    @State private var expandAlerts = false
    @State private var expandWatchlist = false
    @State private var expandSources = false

    private var palette: StatusPalette { StatusPalette.forColorScheme(colorScheme) }
    private var anyCollapsed: Bool {
        !expandControls || !expandAlerts || !expandWatchlist || !expandSources
    }

    var body: some View {
        ScrollView {
            VStack(spacing: 12) {
                ExpandCollapseAllRow(
                    label: "Settings & Info • Tap any section to expand",
                    anyCollapsed: anyCollapsed
                ) { expandAll in
                    expandControls = expandAll
                    expandAlerts = expandAll
                    expandWatchlist = expandAll
                    expandSources = expandAll
                }
                shiftControlsCard
                alertsCard
                watchlistCard
                disclaimerAndSourcesCard
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 12)
        }
        .background(palette.canvasBg.ignoresSafeArea())
    }

    private var shiftControlsCard: some View {
        let syncLabel = viewModel.preferences.autoRefreshEnabled ? "3-min Sync ON" : "Manual Sync"
        return CollapsibleSectionCard(
            title: "Overnight Shift Controls",
            summary: "\(syncLabel) • \(viewModel.preferences.themePreference.displayName)",
            isExpanded: $expandControls,
            backgroundColor: palette.cardBg,
            borderColor: palette.border
        ) {
            Toggle(isOn: Binding(
                get: { viewModel.preferences.autoRefreshEnabled },
                set: { viewModel.setAutoRefresh($0) }
            )) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("Shift Mode (Auto-Refresh Every 3 Min)")
                        .font(.subheadline.weight(.semibold))
                    Text("Safe polling cadence that stays gentle on Cook County servers.")
                        .font(.caption)
                        .foregroundColor(.secondary)
                }
            }

            Toggle(isOn: Binding(
                get: { viewModel.preferences.keepScreenAwake },
                set: { viewModel.setKeepScreenAwake($0) }
            )) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("Keep Screen Awake")
                        .font(.subheadline.weight(.semibold))
                    Text("Prevents auto-lock while monitoring on a dashboard stand.")
                        .font(.caption)
                        .foregroundColor(.secondary)
                }
            }

            Divider()
            Text("Display Theme")
                .font(.subheadline.weight(.semibold))
            Picker("Display Theme", selection: Binding(
                get: { viewModel.preferences.themePreference },
                set: { viewModel.setThemePreference($0) }
            )) {
                ForEach(ThemePreference.allCases, id: \.self) { pref in
                    Text(pref.displayName).tag(pref)
                }
            }
            .pickerStyle(.segmented)
        }
    }

    private var alertsCard: some View {
        let enabledAlerts = [
            viewModel.preferences.notifyWatchlistChanges,
            viewModel.preferences.notifyImminentReleases,
            viewModel.preferences.notifyQueueCleared
        ].filter { $0 }.count
        let summary = viewModel.notificationsAuthorized
            ? "\(enabledAlerts)/3 local alerts enabled"
            : "Permission needed • \(enabledAlerts)/3 enabled"

        return CollapsibleSectionCard(
            title: "Local Notification Alerts",
            summary: summary,
            isExpanded: $expandAlerts,
            backgroundColor: palette.cardBg,
            borderColor: palette.border
        ) {
            if !viewModel.notificationsAuthorized {
                Button {
                    Task { await viewModel.requestNotificationPermission() }
                } label: {
                    #if os(macOS)
                    Label("Enable Mac Notifications", systemImage: "bell.badge")
                        .frame(maxWidth: .infinity)
                    #else
                    Label("Enable iPhone Notifications", systemImage: "bell.badge")
                        .frame(maxWidth: .infinity)
                    #endif
                }
                .buttonStyle(.borderedProminent)
            }

            Toggle(isOn: Binding(
                get: { viewModel.preferences.notifyWatchlistChanges },
                set: { viewModel.setNotifyWatchlistChanges($0) }
            )) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("Pinned Booking Status Changes")
                        .font(.subheadline.weight(.semibold))
                    Text("Alerts when a watched booking appears, enters Being Discharged, flips to Discharged, or hits NO GO.")
                        .font(.caption)
                        .foregroundColor(.secondary)
                }
            }

            Toggle(isOn: Binding(
                get: { viewModel.preferences.notifyImminentReleases },
                set: { viewModel.setNotifyImminentReleases($0) }
            )) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("Imminent Release Wave Alert")
                        .font(.subheadline.weight(.semibold))
                    Text("Alerts whenever any detainee enters Being Discharged (~5–30 min exit).")
                        .font(.caption)
                        .foregroundColor(.secondary)
                }
            }

            Toggle(isOn: Binding(
                get: { viewModel.preferences.notifyQueueCleared },
                set: { viewModel.setNotifyQueueCleared($0) }
            )) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("Queue Clear Alert")
                        .font(.subheadline.weight(.semibold))
                    Text("Alerts when active pending releases drop to 0 so shift leads know the wave is done.")
                        .font(.caption)
                        .foregroundColor(.secondary)
                }
            }
        }
    }

    private var watchlistCard: some View {
        let recordsByBooking = Dictionary(
            (viewModel.snapshot?.records ?? []).map { ($0.bookingNumber, $0) },
            uniquingKeysWith: { first, _ in first }
        )
        let watchSummary = viewModel.watchlist.isEmpty
            ? "Tap to pin a booking number for alerts"
            : "\(viewModel.watchlist.count) pinned • Tap to view or add"

        return CollapsibleSectionCard(
            title: "Pinned Booking Watchlist (\(viewModel.watchlist.count))",
            summary: watchSummary,
            isExpanded: $expandWatchlist,
            backgroundColor: palette.cardBg,
            borderColor: palette.border
        ) {
            Text("Add a booking number even before it appears on the discharge board.")
                .font(.caption)
                .foregroundColor(.secondary)

            TextField("Booking # (e.g. 20260610163)", text: $newBooking)
                #if os(iOS)
                .keyboardType(.numberPad)
                #endif
                .padding(10)
                .background(palette.cardAltBg)
                .cornerRadius(10)

            TextField("Optional Note (e.g. Family outside Div 5)", text: $newNote)
                .padding(10)
                .background(palette.cardAltBg)
                .cornerRadius(10)

            Button {
                let digits = newBooking.filter { $0.isNumber }
                guard digits.count >= 4 else { return }
                viewModel.addOrUpdateWatchBooking(digits, note: newNote)
                newBooking = ""
                newNote = ""
            } label: {
                Label("Pin Booking to Watchlist", systemImage: "plus.circle.fill")
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .disabled(newBooking.filter { $0.isNumber }.count < 4)

            if !viewModel.watchlist.isEmpty {
                Divider()
                ForEach(viewModel.watchlist) { entry in
                    HStack {
                        VStack(alignment: .leading, spacing: 2) {
                            Text("#\(entry.bookingNumber)")
                                .font(.subheadline.bold())
                            if let live = recordsByBooking[entry.bookingNumber] {
                                Text("\(live.dischargeStatus) (\(live.progressPercent)%) • Pg \(live.boardPage)")
                                    .font(.caption)
                                    .foregroundColor(palette.accentSky)
                            } else {
                                Text("Not currently listed on discharge board")
                                    .font(.caption)
                                    .foregroundColor(.secondary)
                            }
                            if !entry.note.isEmpty {
                                Text(entry.note)
                                    .font(.caption2)
                                    .foregroundColor(.secondary)
                            }
                        }
                        Spacer()
                        Button(role: .destructive) {
                            viewModel.removeWatchBooking(entry.bookingNumber)
                        } label: {
                            Image(systemName: "trash")
                        }
                    }
                    .padding(.vertical, 4)
                }
            }
        }
    }

    private var disclaimerAndSourcesCard: some View {
        CollapsibleSectionCard(
            title: "Official Sources & Government Disclaimer",
            summary: "Independent community tool — not affiliated with Cook County Sheriff's Office",
            isExpanded: $expandSources,
            backgroundColor: palette.cardAltBg,
            borderColor: palette.border
        ) {
            Text("Cook County Release Monitor is an independent community support tool built for volunteers and families waiting outside 2700 S. California Ave (Division 5). It is NOT affiliated with, endorsed by, or operated by the Cook County Sheriff's Office or any government entity.")
                .font(.caption)
            Text("All status data is read directly from the public Cook County Sheriff's Office Detainee Discharge Tracker. Zero personal data is collected; watchlists and observation history stay strictly on this device. Optional Nearby Bluetooth Chat (off by default) uses ephemeral shift IDs and never transmits watchlists.")
                .font(.caption)
                .foregroundColor(.secondary)
            Divider()

            Button("Official CCSO Discharge Portal (iic.ccsheriff.org/DetaineeDischarge)") {
                onOpenOfficialPortal()
            }
            .font(.footnote)
            .frame(maxWidth: .infinity, alignment: .leading)
            linkButton("Cook County Individual in Custody Locator", url: DischargeRepository.officialLocatorUrl)
            linkButton("Cook County Sheriff's Office Privacy Policy", url: DischargeRepository.officialPrivacyUrl)
            linkButton("App Privacy Policy & Source Code", url: DischargeRepository.projectPrivacyPolicyUrl)

            if let snap = viewModel.snapshot {
                Divider()
                Text("Diagnostics: \(snap.totalPagesFetched) pages synced in \(snap.syncDurationMs) ms • \(viewModel.trackedObservationsCount) observations cached locally (72h window).")
                    .font(.caption2)
                    .foregroundColor(.secondary)
            }
        }
    }

    private func linkButton(_ title: String, url: String) -> some View {
        Button(title) {
            if let target = URL(string: url) {
                openURL(target)
            }
        }
        .font(.footnote)
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}
