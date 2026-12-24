import SwiftUI
import CookJailReleaseCore

struct QueueView: View {
    @ObservedObject var viewModel: DischargeViewModel
    let onOpenStatistics: () -> Void
    let onOpenOfficialPortal: () -> Void
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.openURL) private var openURL
    @FocusState private var searchFocused: Bool
    @State private var showStatsAndFilters = false
    @State private var expandImminent = true
    @State private var expandWatched = true
    @State private var expandReviewing = false
    @State private var expandNoGo = false
    @State private var expandDischarged = false

    private var palette: StatusPalette { StatusPalette.forColorScheme(colorScheme) }

    var body: some View {
        ScrollView {
            LazyVStack(spacing: 12) {
                if viewModel.isLoading {
                    ProgressView()
                        .progressViewStyle(.linear)
                        .tint(palette.accentSky)
                }

                if let error = viewModel.errorMessage {
                    HStack(spacing: 10) {
                        Image(systemName: "exclamationmark.triangle.fill")
                            .foregroundColor(palette.noGoFg)
                        Text(error)
                            .font(.footnote)
                            .foregroundColor(palette.noGoFg)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .padding(12)
                    .background(palette.noGoBg)
                    .cornerRadius(12)
                }

                if let snapshot = viewModel.snapshot {
                    shiftDecisionBanner(snapshot: snapshot)
                    kpiStrip(snapshot: snapshot)

                    let breakAdvisory = snapshot.statistics.breakAdvisory
                    let showBreakOnQueue = breakAdvisory.isPauseDetected ||
                        viewModel.activeBreakRemainingSec != nil ||
                        viewModel.breakInterruptedByImminent
                    if showBreakOnQueue {
                        let warningWatchBooking = snapshot.records.first(where: { rec in
                            viewModel.watchedBookingNumbers.contains(rec.bookingNumber) &&
                                rec.isActivelyReleasing &&
                                (rec.category == .imminent || rec.progressPercent >= 50)
                        })?.bookingNumber
                        VolunteerBreakCardView(
                            advisory: breakAdvisory,
                            watchlistWarningBooking: warningWatchBooking,
                            activeBreakRemainingSec: viewModel.activeBreakRemainingSec,
                            breakInterruptedByImminent: viewModel.breakInterruptedByImminent,
                            showDetailedMetrics: false,
                            isMeshActive: viewModel.meshState.transportState == .active,
                            breakPostedToMesh: viewModel.breakPostedToMesh,
                            activeBreakReturnTimeLabel: viewModel.activeBreakReturnTimeLabel,
                            palette: palette,
                            onStartBreak: { mins in viewModel.startVolunteerBreak(minutes: mins) },
                            onEndBreak: { viewModel.endVolunteerBreak() }
                        )
                    }
                } else if !viewModel.isLoading {
                    VStack(spacing: 10) {
                        Text("Unable to load discharge board yet.")
                            .font(.headline)
                        Button("Try Again") {
                            Task { await viewModel.refreshQueue() }
                        }
                        .buttonStyle(.borderedProminent)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(16)
                    .background(palette.cardBg)
                    .cornerRadius(14)
                }

                searchBarSection
                statsAndFiltersCollapsibleSection

                let records = viewModel.filteredRecords
                let useGroupedAccordion = viewModel.searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
                    viewModel.filterCategory == .all &&
                    !records.isEmpty

                if viewModel.snapshot != nil && records.isEmpty {
                    noMatchesCard
                } else if useGroupedAccordion {
                    groupedQueueAccordion(records: records)
                } else {
                    ForEach(records) { record in
                        DetaineeRowCard(
                            record: record,
                            isWatched: viewModel.watchedBookingNumbers.contains(record.bookingNumber),
                            palette: palette,
                            onToggleWatch: { viewModel.toggleWatchBooking(record.bookingNumber) }
                        )
                    }
                }

                complianceFooter
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 12)
        }
        .background(palette.canvasBg.ignoresSafeArea())
        .refreshable {
            await viewModel.refreshQueue()
        }
    }

    private func shiftDecisionBanner(snapshot: QueueSnapshot) -> some View {
        let st = snapshot.statistics
        let bg: Color
        let fg: Color
        let headline: String
        let guidance: String

        if st.imminentCount > 0 {
            bg = palette.imminentBg
            fg = palette.imminentFg
            headline = "\(st.imminentCount) Imminent Release\(st.imminentCount == 1 ? "" : "s") Now"
            var parts = ["\(st.imminentCount) marked Being Discharged / final stage (est. 5–30 min exit)."]
            if st.activeProcessingCount > 0 {
                parts.append("\(st.activeProcessingCount) more actively reviewing.")
            }
            if st.noGoHoldCount > 0 {
                parts.append("\(st.noGoHoldCount) NO GO hold(s) excluded.")
            }
            guidance = parts.joined(separator: " ")
        } else if st.totalActivelyReleasingCount > 0 {
            bg = palette.activeBg
            fg = palette.activeFg
            headline = "\(st.totalActivelyReleasingCount) Actively in Release Queue"
            var parts = [
                "Mean est. wait ~\(Int(st.meanEstimatedWaitMin)) min (median \(Int(st.medianEstimatedWaitMin)) min)."
            ]
            if st.noGoHoldCount > 0 {
                parts.append("\(st.noGoHoldCount) NO GO hold(s) separated below.")
            } else {
                parts.append("No imminent exits posted yet.")
            }
            guidance = parts.joined(separator: " ")
        } else {
            bg = palette.clearBannerBg
            fg = palette.clearBannerFg
            headline = "Active Release Queue Clear (0 Pending)"
            if st.noGoHoldCount > 0 {
                guidance = "No active discharges are pending. Only \(st.noGoHoldCount) NO GO hold(s) and \(st.dischargedOnBoardCount) already discharged record(s) remain."
            } else {
                guidance = "No active discharges are pending on the Cook County board right now."
            }
        }

        return VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text(headline)
                    .font(.title3.bold())
                    .foregroundColor(fg)
                Spacer()
                if viewModel.isSnapshotFromMeshRelay {
                    Text("VIA MESH")
                        .font(.caption2.bold())
                        .padding(.horizontal, 6)
                        .padding(.vertical, 2)
                        .background(palette.dischargedBg)
                        .foregroundColor(palette.dischargedFg)
                        .cornerRadius(6)
                } else if snapshot.isFromOfflineCache {
                    Text("CACHED")
                        .font(.caption2.bold())
                        .padding(.horizontal, 6)
                        .padding(.vertical, 2)
                        .background(palette.noGoBg)
                        .foregroundColor(palette.noGoFg)
                        .cornerRadius(6)
                }
            }
            Text(guidance)
                .font(.subheadline)
                .foregroundColor(fg.opacity(0.92))
            Divider().overlay(fg.opacity(0.25))
            HStack {
                Text(
                    snapshot.officialBoardTimestamp
                        ?? "Synced \(ShiftReportFormatter.formatLocalSyncTime(epochMs: snapshot.fetchedAtMs))"
                )
                .font(.caption)
                .foregroundColor(fg.opacity(0.85))
                .lineLimit(1)
                Spacer()
                if let sec = viewModel.nextAutoRefreshInSec {
                    Text(String(format: "Shift sync %d:%02d", sec / 60, sec % 60))
                        .font(.caption.bold())
                        .foregroundColor(fg)
                }
            }
        }
        .padding(16)
        .background(bg)
        .overlay(
            RoundedRectangle(cornerRadius: 14)
                .stroke(fg.opacity(0.35), lineWidth: 1)
        )
        .cornerRadius(14)
    }

    private func kpiStrip(snapshot: QueueSnapshot) -> some View {
        let st = snapshot.statistics
        return HStack(spacing: 8) {
            kpiTile(label: "Imminent", value: st.imminentCount, bg: palette.imminentBg, fg: palette.imminentFg, filter: .imminent)
            kpiTile(label: "Reviewing", value: st.activeProcessingCount, bg: palette.activeBg, fg: palette.activeFg, filter: .activeProcessing)
            kpiTile(label: "No Go", value: st.noGoHoldCount, bg: palette.noGoBg, fg: palette.noGoFg, filter: .noGoHold)
            kpiTile(label: "Released", value: st.dischargedOnBoardCount, bg: palette.dischargedBg, fg: palette.dischargedFg, filter: .discharged)
        }
    }

    private func kpiTile(label: String, value: Int, bg: Color, fg: Color, filter: FilterCategory) -> some View {
        let selected = viewModel.filterCategory == filter
        return Button {
            viewModel.filterCategory = selected ? .all : filter
        } label: {
            VStack(spacing: 2) {
                Text("\(value)")
                    .font(.title2.bold())
                    .foregroundColor(fg)
                Text(label)
                    .font(.caption2.weight(.semibold))
                    .foregroundColor(fg.opacity(0.9))
                    .lineLimit(1)
            }
            .frame(maxWidth: .infinity)
            .padding(.vertical, 10)
            .background(bg)
            .overlay(
                RoundedRectangle(cornerRadius: 12)
                    .stroke(selected ? fg : fg.opacity(0.25), lineWidth: selected ? 2 : 1)
            )
            .cornerRadius(12)
        }
        .buttonStyle(.plain)
    }

    private func liveStatsLineCard(snapshot: QueueSnapshot) -> some View {
        let st = snapshot.statistics
        let ql = st.queueLengthStats
        return Button(action: onOpenStatistics) {
            VStack(spacing: 8) {
                HStack {
                    HStack(spacing: 6) {
                        Text("LIVE STATS")
                            .font(.caption.bold())
                            .foregroundColor(palette.accentSky)
                        if let delta = ql.deltaFromPrevious {
                            let (cBg, cFg, cTxt): (Color, Color, String) = delta < 0
                                ? (palette.imminentBg, palette.imminentFg, "↓ \(delta)")
                                : (delta > 0 ? (palette.noGoBg, palette.noGoFg, "↑ +\(delta)") : (palette.cardAltBg, .secondary, "Steady"))
                            Text(cTxt)
                                .font(.caption2.bold())
                                .padding(.horizontal, 6)
                                .padding(.vertical, 2)
                                .background(cBg)
                                .foregroundColor(cFg)
                                .cornerRadius(6)
                        }
                    }
                    Spacer()
                    Text("Charts & Details →")
                        .font(.caption.weight(.semibold))
                        .foregroundColor(palette.accentSky)
                }

                HStack(spacing: 6) {
                    quickStatCell(
                        label: "Avg Queue",
                        value: ql.sampleCount >= 2 ? String(format: "%.1f", ql.meanLength) : "\(ql.currentLength)",
                        sub: ql.sampleCount >= 2 ? "Now \(ql.currentLength) • Pk \(ql.maxLength)" : "Active queue"
                    )
                    quickStatCell(
                        label: "Mean Wait",
                        value: "\(Int(st.meanEstimatedWaitMin))m",
                        sub: String(format: "%.1f hrs avg", st.meanEstimatedWaitMin / 60.0)
                    )
                    quickStatCell(
                        label: "Median",
                        value: "\(Int(st.medianEstimatedWaitMin))m",
                        sub: "IQR \(st.iqrLowMin)–\(st.iqrHighMin)"
                    )
                    quickStatCell(
                        label: "Pace",
                        value: "\(st.releasesLastHour)/hr",
                        sub: st.totalActivelyReleasingCount == 0
                            ? "Clear"
                            : (st.estimatedClearanceHours.map { String(format: "~%.1fh ETA", $0) } ?? "Paused")
                    )
                }
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 12)
            .background(palette.cardBg)
            .overlay(
                RoundedRectangle(cornerRadius: 14)
                    .stroke(palette.border.opacity(0.6), lineWidth: 1)
            )
            .cornerRadius(14)
        }
        .buttonStyle(.plain)
    }

    private func quickStatCell(label: String, value: String, sub: String) -> some View {
        VStack(spacing: 2) {
            Text(label)
                .font(.caption2)
                .foregroundColor(.secondary)
                .lineLimit(1)
            Text(value)
                .font(.headline.bold())
                .foregroundColor(.primary)
                .lineLimit(1)
            Text(sub)
                .font(.caption2)
                .foregroundColor(.secondary)
                .lineLimit(1)
                .minimumScaleFactor(0.8)
        }
        .frame(maxWidth: .infinity)
    }

    private var searchBarSection: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 8) {
                Image(systemName: "magnifyingglass")
                    .foregroundColor(.secondary)
                TextField("Search Booking # (e.g. 20260610163)", text: $viewModel.searchQuery)
                    #if os(iOS)
                    .keyboardType(.numbersAndPunctuation)
                    #endif
                    .submitLabel(.search)
                    .focused($searchFocused)
                    .onSubmit { searchFocused = false }
                if !viewModel.searchQuery.isEmpty {
                    Button {
                        viewModel.searchQuery = ""
                    } label: {
                        Image(systemName: "xmark.circle.fill")
                            .foregroundColor(.secondary)
                    }
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 11)
            .background(palette.cardBg)
            .overlay(
                RoundedRectangle(cornerRadius: 12)
                    .stroke(palette.border.opacity(0.75), lineWidth: 1)
            )
            .cornerRadius(12)

            if !viewModel.searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
               let snap = viewModel.snapshot {
                let c = viewModel.filteredRecords.count
                Text("\(c) matching record\(c == 1 ? "" : "s") across all \(snap.totalPagesFetched) board pages")
                    .font(.caption)
                    .foregroundColor(.secondary)
                    .padding(.horizontal, 4)
            }
        }
    }

    private var statsAndFiltersCollapsibleSection: some View {
        let summaryText: String
        if let snap = viewModel.snapshot {
            let st = snap.statistics
            summaryText = "Mean \(Int(st.meanEstimatedWaitMin))m • \(st.releasesLastHour)/hr • Filter: \(viewModel.filterCategory.rawValue)"
        } else {
            summaryText = "Tap to filter or sort the board"
        }

        return CollapsibleSectionCard(
            title: "Live Stats, Filters & Sort",
            summary: summaryText,
            isExpanded: $showStatsAndFilters,
            backgroundColor: palette.cardBg,
            borderColor: palette.border
        ) {
            if let snap = viewModel.snapshot {
                liveStatsLineCard(snapshot: snap)
            }
            filterAndSortSection
        }
    }

    @ViewBuilder
    private func groupedQueueAccordion(records: [DetaineeRecord]) -> some View {
        let watched = viewModel.watchedBookingNumbers
        let imminentList = records.filter { $0.category == .imminent }
        let watchedOtherList = records.filter { watched.contains($0.bookingNumber) && $0.category != .imminent }
        let watchedOtherIds = Set(watchedOtherList.map { $0.bookingNumber })
        let reviewingList = records.filter { $0.category == .activeProcessing && !watchedOtherIds.contains($0.bookingNumber) }
        let noGoList = records.filter { $0.category == .noGoHold && !watchedOtherIds.contains($0.bookingNumber) }
        let dischargedList = records.filter { $0.category == .discharged && !watchedOtherIds.contains($0.bookingNumber) }

        let anyCollapsed = (!imminentList.isEmpty && !expandImminent) ||
            (!watchedOtherList.isEmpty && !expandWatched) ||
            (!reviewingList.isEmpty && !expandReviewing) ||
            (!noGoList.isEmpty && !expandNoGo) ||
            (!dischargedList.isEmpty && !expandDischarged)

        ExpandCollapseAllRow(
            label: "\(records.count) total • Tap any group to expand",
            anyCollapsed: anyCollapsed
        ) { expandAll in
            expandImminent = expandAll
            expandWatched = expandAll
            expandReviewing = expandAll
            expandNoGo = expandAll
            expandDischarged = expandAll
        }

        if !imminentList.isEmpty {
            CollapsibleGroupHeader(
                title: "Imminent Exits (Being Discharged)",
                count: imminentList.count,
                subtitle: "Est. 5–30 min exit at Division 5",
                badgeBg: palette.imminentBg,
                badgeFg: palette.imminentFg,
                cardBg: palette.cardBg,
                borderColor: palette.border,
                isExpanded: $expandImminent
            )
            if expandImminent {
                ForEach(imminentList) { record in
                    DetaineeRowCard(
                        record: record,
                        isWatched: watched.contains(record.bookingNumber),
                        palette: palette,
                        onToggleWatch: { viewModel.toggleWatchBooking(record.bookingNumber) }
                    )
                }
            }
        }

        if !watchedOtherList.isEmpty {
            CollapsibleGroupHeader(
                title: "Pinned Watchlist",
                count: watchedOtherList.count,
                subtitle: "Your saved bookings on the board",
                badgeBg: palette.accentAmber.opacity(0.22),
                badgeFg: palette.accentAmber,
                cardBg: palette.cardBg,
                borderColor: palette.border,
                isExpanded: $expandWatched
            )
            if expandWatched {
                ForEach(watchedOtherList) { record in
                    DetaineeRowCard(
                        record: record,
                        isWatched: true,
                        palette: palette,
                        onToggleWatch: { viewModel.toggleWatchBooking(record.bookingNumber) }
                    )
                }
            }
        }

        if !reviewingList.isEmpty {
            let medianWait = Int(viewModel.snapshot?.statistics.medianEstimatedWaitMin ?? 0)
            CollapsibleGroupHeader(
                title: "Actively Reviewing",
                count: reviewingList.count,
                subtitle: medianWait > 0 ? "Median est. wait ~\(medianWait)m • Tap to view list" : "Tap to view full list",
                badgeBg: palette.activeBg,
                badgeFg: palette.activeFg,
                cardBg: palette.cardBg,
                borderColor: palette.border,
                isExpanded: $expandReviewing
            )
            if expandReviewing {
                ForEach(reviewingList) { record in
                    DetaineeRowCard(
                        record: record,
                        isWatched: false,
                        palette: palette,
                        onToggleWatch: { viewModel.toggleWatchBooking(record.bookingNumber) }
                    )
                }
            }
        }

        if !noGoList.isEmpty {
            CollapsibleGroupHeader(
                title: "NO GO / Holds",
                count: noGoList.count,
                subtitle: "Blocked by hold — excluded from active wait ETA",
                badgeBg: palette.noGoBg,
                badgeFg: palette.noGoFg,
                cardBg: palette.cardBg,
                borderColor: palette.border,
                isExpanded: $expandNoGo
            )
            if expandNoGo {
                ForEach(noGoList) { record in
                    DetaineeRowCard(
                        record: record,
                        isWatched: false,
                        palette: palette,
                        onToggleWatch: { viewModel.toggleWatchBooking(record.bookingNumber) }
                    )
                }
            }
        }

        if !dischargedList.isEmpty {
            CollapsibleGroupHeader(
                title: "Already Discharged (YES)",
                count: dischargedList.count,
                subtitle: "Check Division 5 exit area",
                badgeBg: palette.dischargedBg,
                badgeFg: palette.dischargedFg,
                cardBg: palette.cardBg,
                borderColor: palette.border,
                isExpanded: $expandDischarged
            )
            if expandDischarged {
                ForEach(dischargedList) { record in
                    DetaineeRowCard(
                        record: record,
                        isWatched: false,
                        palette: palette,
                        onToggleWatch: { viewModel.toggleWatchBooking(record.bookingNumber) }
                    )
                }
            }
        }
    }

    private var filterAndSortSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(FilterCategory.allCases, id: \.self) { cat in
                        let title = cat == .watched ? "Watched (\(viewModel.watchlist.count))" : cat.rawValue
                        let selected = viewModel.filterCategory == cat
                        Button(title) {
                            viewModel.filterCategory = cat
                        }
                        .font(.caption.weight(.semibold))
                        .padding(.horizontal, 12)
                        .padding(.vertical, 7)
                        .background(selected ? palette.accentSky.opacity(0.22) : palette.cardBg)
                        .foregroundColor(selected ? palette.accentSky : .primary)
                        .overlay(
                            RoundedRectangle(cornerRadius: 10)
                                .stroke(selected ? palette.accentSky : palette.border.opacity(0.6), lineWidth: 1)
                        )
                        .cornerRadius(10)
                    }
                }
            }

            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    Text("Sort:")
                        .font(.caption)
                        .foregroundColor(.secondary)
                    ForEach(QueueSortOrder.allCases, id: \.self) { order in
                        let selected = viewModel.sortOrder == order
                        Button(order.rawValue) {
                            viewModel.sortOrder = order
                        }
                        .font(.caption.weight(.medium))
                        .padding(.horizontal, 10)
                        .padding(.vertical, 6)
                        .background(selected ? palette.dischargedBg : palette.cardBg)
                        .foregroundColor(selected ? palette.dischargedFg : .secondary)
                        .overlay(
                            RoundedRectangle(cornerRadius: 8)
                                .stroke(selected ? palette.dischargedFg.opacity(0.6) : palette.border.opacity(0.5), lineWidth: 1)
                        )
                        .cornerRadius(8)
                    }
                }
            }
        }
    }

    private var noMatchesCard: some View {
        let clean = viewModel.normalizedBookingQuery
        let displayQuery = clean.isEmpty ? viewModel.searchQuery.trimmingCharacters(in: .whitespacesAndNewlines) : clean
        let isDigitBooking = clean.count >= 6 && viewModel.isNumericSearch
        let alreadyWatched = viewModel.watchedBookingNumbers.contains(clean)

        return VStack(alignment: .leading, spacing: 10) {
            Text(
                displayQuery.isEmpty
                    ? "No detainees match this filter right now."
                    : "Booking #\(displayQuery) is not currently listed on the active discharge board."
            )
            .font(.subheadline.weight(.medium))

            if isDigitBooking {
                Text("Detainees only appear on the board after discharge paperwork begins. Pin this booking number for alerts or check the Cook County Inmate Locator.")
                    .font(.caption)
                    .foregroundColor(.secondary)
                HStack(spacing: 8) {
                    Button {
                        viewModel.toggleWatchBooking(clean)
                    } label: {
                        Label(alreadyWatched ? "Watching" : "Watch #\(clean)", systemImage: alreadyWatched ? "bookmark.fill" : "bookmark")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)

                    Button("Inmate Locator") {
                        if let url = URL(string: DischargeRepository.officialLocatorUrl) {
                            openURL(url)
                        }
                    }
                    .buttonStyle(.bordered)
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(16)
        .background(palette.cardAltBg)
        .cornerRadius(14)
    }

    private var complianceFooter: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("Independent community support tool — not affiliated with or endorsed by the Cook County Sheriff's Office. Discharge processing can take up to 5 hours or longer depending on holds.")
                .font(.caption)
                .foregroundColor(.secondary)
            Button("Open Official Cook County Discharge Portal") {
                onOpenOfficialPortal()
            }
            .buttonStyle(.bordered)
            .font(.footnote)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.vertical, 8)
    }
}

private struct DetaineeRowCard: View {
    let record: DetaineeRecord
    let isWatched: Bool
    let palette: StatusPalette
    let onToggleWatch: () -> Void

    var body: some View {
        let badge = palette.badgeColors(for: record.category)

        VStack(alignment: .leading, spacing: 8) {
            HStack(alignment: .top) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("Booking #\(record.bookingNumber)")
                        .font(.headline.bold())
                    Text(metaSubtitle)
                        .font(.caption)
                        .foregroundColor(.secondary)
                }
                Spacer()
                HStack(spacing: 6) {
                    Text(badge.label)
                        .font(.caption2.bold())
                        .padding(.horizontal, 8)
                        .padding(.vertical, 4)
                        .background(badge.bg)
                        .foregroundColor(badge.fg)
                        .cornerRadius(8)

                    Button(action: onToggleWatch) {
                        Image(systemName: isWatched ? "bookmark.fill" : "bookmark")
                            .foregroundColor(isWatched ? palette.accentAmber : .secondary)
                            .padding(4)
                    }
                }
            }

            HStack {
                Text(record.dischargeStatus)
                    .font(.subheadline.weight(.semibold))
                Spacer()
                Text("\(record.progressPercent)%")
                    .font(.caption.bold())
                    .foregroundColor(badge.fg)
            }

            ProgressView(value: Double(record.progressPercent), total: 100.0)
                .tint(badge.fg)

            Text(waitSummary)
                .font(.caption)
                .foregroundColor(.secondary)
        }
        .padding(14)
        .background(palette.cardBg)
        .overlay(
            RoundedRectangle(cornerRadius: 14)
                .stroke(
                    record.category == .imminent
                        ? badge.fg.opacity(0.65)
                        : (isWatched ? palette.accentAmber.opacity(0.7) : palette.border.opacity(0.45)),
                    lineWidth: (record.category == .imminent || isWatched) ? 1.5 : 1
                )
        )
        .cornerRadius(14)
    }

    private var metaSubtitle: String {
        var parts = ["Board Pg \(record.boardPage), Row \(record.boardRowOnPage)"]
        if let rank = record.priorityRank {
            parts.append("Priority #\(rank)")
        }
        if let age = record.intakeAgeDays {
            switch age {
            case 0: parts.append("Same-day intake")
            case 1: parts.append("1 day ago")
            default: parts.append("\(age) days ago")
            }
        }
        return parts.joined(separator: " • ")
    }

    private var waitSummary: String {
        switch record.category {
        case .discharged:
            return "Discharged (YES) — check Division 5 exit area"
        case .noGoHold:
            return "Blocked by hold — excluded from active release ETA"
        case .imminent:
            return "Est. Remaining: \(record.estimatedMinutesRemaining.minMinutes)–\(record.estimatedMinutesRemaining.maxMinutes) min (imminent exit)"
        case .activeProcessing:
            return "Est. Remaining: \(record.estimatedMinutesRemaining.minMinutes)–\(record.estimatedMinutesRemaining.maxMinutes) min (up to 5 hrs total)"
        }
    }
}
