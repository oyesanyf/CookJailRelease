import Foundation
import UserNotifications
import CookJailReleaseCore

@MainActor
final class ShiftAlertNotifier {
    private var canUseNotifications: Bool {
        Bundle.main.bundleIdentifier != nil && Bundle.main.bundleURL.pathExtension == "app"
    }

    func requestAuthorization() async -> Bool {
        guard canUseNotifications else { return false }
        do {
            return try await UNUserNotificationCenter.current()
                .requestAuthorization(options: [.alert, .sound, .badge])
        } catch {
            return false
        }
    }

    func authorizationStatus() async -> UNAuthorizationStatus {
        guard canUseNotifications else { return .notDetermined }
        let settings = await UNUserNotificationCenter.current().notificationSettings()
        return settings.authorizationStatus
    }

    func dispatchAlerts(
        previousSnapshot: QueueSnapshot?,
        currentSnapshot: QueueSnapshot,
        watchlist: [WatchlistEntry],
        prefs: AppPreferences
    ) async {
        let status = await authorizationStatus()
        guard status == .authorized || status == .provisional else { return }

        let watchedMap = Dictionary(
            watchlist.map { ($0.bookingNumber.trimmingCharacters(in: .whitespacesAndNewlines), $0) },
            uniquingKeysWith: { first, _ in first }
        )

        // 1. Watchlist transitions
        if prefs.notifyWatchlistChanges && !watchedMap.isEmpty {
            for transition in currentSnapshot.transitions {
                guard let entry = watchedMap[transition.bookingNumber] else { continue }
                await postWatchlistNotification(transition: transition, entry: entry)
            }
        }

        // 2. Newly imminent releases
        if prefs.notifyImminentReleases {
            let newlyImminent = currentSnapshot.transitions.filter {
                $0.newCategory == .imminent && $0.previousCategory != .imminent
            }
            if !newlyImminent.isEmpty {
                let body: String
                if newlyImminent.count == 1, let first = newlyImminent.first {
                    body = "Booking #\(first.bookingNumber) is now \(first.newStatus) (est. 5–30 min)."
                } else {
                    body = "\(newlyImminent.count) detainees just entered final discharge stage (est. 5–30 min)."
                }
                await postNotification(
                    id: "shift_imminent_\(currentSnapshot.fetchedAtMs)",
                    title: "Imminent Release at Division 5",
                    body: body
                )
            }
        }

        // 3. Queue cleared
        if prefs.notifyQueueCleared, let prev = previousSnapshot {
            let prevActive = prev.statistics.totalActivelyReleasingCount
            let currActive = currentSnapshot.statistics.totalActivelyReleasingCount
            if prevActive > 0 && currActive == 0 {
                let holds = currentSnapshot.statistics.noGoHoldCount
                let suffix = holds > 0 ? " (\(holds) NO GO hold(s) remain on board.)" : ""
                await postNotification(
                    id: "shift_clear_\(currentSnapshot.fetchedAtMs)",
                    title: "Active Release Queue Clear",
                    body: "0 active releases pending on the Cook County discharge board.\(suffix)"
                )
            }
        }
    }

    private func postWatchlistNotification(transition: BookingTransition, entry: WatchlistEntry) async {
        let title: String
        switch transition.newCategory {
        case .imminent: title = "Being Discharged: #\(transition.bookingNumber)"
        case .discharged: title = "Discharged: #\(transition.bookingNumber)"
        case .noGoHold: title = "NO GO / Hold: #\(transition.bookingNumber)"
        case .activeProcessing: title = "Board Update: #\(transition.bookingNumber)"
        }

        var parts = [transition.newStatus]
        if transition.progressPercent > 0 {
            parts.append("(\(transition.progressPercent)%)")
        }
        if transition.newCategory == .imminent {
            parts.append("— expect exit within ~5–30 min")
        } else if transition.newCategory == .discharged {
            parts.append("— check Division 5 exit area")
        }
        if !entry.note.isEmpty {
            parts.append("• \(entry.note)")
        }

        await postNotification(
            id: "watchlist_\(transition.bookingNumber)_\(Int(Date().timeIntervalSince1970))",
            title: title,
            body: parts.joined(separator: " ")
        )
    }

    func postBreakInterrupted(imminentCount: Int) async {
        let status = await authorizationStatus()
        guard status == .authorized || status == .provisional else { return }
        let body = imminentCount == 1
            ? "1 detainee just entered Being Discharged (est. 5–30 min). Wrap up your break and return to Division 5."
            : "\(imminentCount) detainees just entered Being Discharged (est. 5–30 min). Wrap up your break and return to Division 5."
        await postNotification(
            id: "break_return_\(Int(Date().timeIntervalSince1970))",
            title: "Return to Division 5 — Imminent Release",
            body: body
        )
    }

    func postBreakCompleted(durationMin: Int) async {
        let status = await authorizationStatus()
        guard status == .authorized || status == .provisional else { return }
        await postNotification(
            id: "break_done_\(Int(Date().timeIntervalSince1970))",
            title: "Break Timer Complete (\(durationMin) min)",
            body: "Time to check the Cook County discharge board at Division 5."
        )
    }

    private func postNotification(id: String, title: String, body: String) async {
        guard canUseNotifications else { return }
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        content.sound = .default

        let request = UNNotificationRequest(identifier: id, content: content, trigger: nil)
        try? await UNUserNotificationCenter.current().add(request)
    }
}
