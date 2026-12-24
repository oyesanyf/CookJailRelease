import SwiftUI
#if os(iOS)
import UIKit
#elseif os(macOS)
import AppKit
#endif
import CookJailReleaseCore

@MainActor
private final class KeepAwakeController {
    #if os(macOS)
    private var activityToken: NSObjectProtocol?
    #endif

    nonisolated init() {}

    func setKeepAwake(_ enabled: Bool) {
        #if os(iOS)
        UIApplication.shared.isIdleTimerDisabled = enabled
        #elseif os(macOS)
        if enabled {
            if activityToken == nil {
                activityToken = ProcessInfo.processInfo.beginActivity(
                    options: [.idleDisplaySleepDisabled, .userInitiatedAllowingIdleSystemSleep],
                    reason: "Keeping Cook County Release Monitor awake during shift"
                )
            }
        } else if let token = activityToken {
            ProcessInfo.processInfo.endActivity(token)
            activityToken = nil
        }
        #endif
    }
}

@main
struct CookJailReleaseApp: App {
    @StateObject private var viewModel = DischargeViewModel()
    @State private var selectedTab = 0
    @State private var showOfficialPortalSheet = false
    private let keepAwakeController = KeepAwakeController()

    var body: some Scene {
        WindowGroup {
            rootNavigationView
                .preferredColorScheme(preferredScheme)
                .onAppear {
                    keepAwakeController.setKeepAwake(viewModel.preferences.keepScreenAwake)
                }
                .onChange(of: viewModel.preferences.keepScreenAwake) { keepAwake in
                    keepAwakeController.setKeepAwake(keepAwake)
                }
                #if os(iOS)
                .fullScreenCover(isPresented: $showOfficialPortalSheet) {
                    OfficialPortalWebSheet(
                        urlString: DischargeRepository.officialPortalUrl,
                        title: "Official Discharge Portal"
                    )
                }
                #else
                .frame(minWidth: 680, minHeight: 720)
                .sheet(isPresented: $showOfficialPortalSheet) {
                    OfficialPortalWebSheet(
                        urlString: DischargeRepository.officialPortalUrl,
                        title: "Official Discharge Portal"
                    )
                    .frame(minWidth: 900, minHeight: 700)
                }
                #endif
        }
        #if os(macOS)
        .defaultSize(width: 820, height: 860)
        #endif
    }

    private var rootNavigationView: some View {
        NavigationStack {
            TabView(selection: $selectedTab) {
                QueueView(
                    viewModel: viewModel,
                    onOpenStatistics: { selectedTab = 1 },
                    onOpenOfficialPortal: { showOfficialPortalSheet = true }
                )
                .tabItem {
                    Label("Queue", systemImage: "list.bullet.rectangle.portrait")
                }
                .tag(0)

                StatisticsView(viewModel: viewModel)
                    .tabItem {
                        Label("Stats", systemImage: "chart.bar.fill")
                    }
                    .tag(1)

                ShiftMeshView(
                    viewModel: viewModel,
                    onSwitchToQueue: { selectedTab = 0 }
                )
                .tabItem {
                    Label(
                        "Nearby",
                        systemImage: viewModel.meshState.transportState == .active
                            ? "dot.radiowaves.left.and.right"
                            : "antenna.radiowaves.left.and.right"
                    )
                }
                #if os(iOS)
                .badge(
                    viewModel.meshState.transportState == .active
                        ? viewModel.meshState.peers.count
                        : 0
                )
                #endif
                .tag(2)

                ShiftAndInfoView(
                    viewModel: viewModel,
                    onOpenOfficialPortal: { showOfficialPortalSheet = true }
                )
                .tabItem {
                    Label("Shift", systemImage: "slider.horizontal.3")
                }
                .tag(3)
            }
            .navigationTitle("Cook Release Monitor")
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                #if os(iOS)
                ToolbarItem(placement: .navigationBarLeading) {
                    leadingToolbarStatus
                }
                ToolbarItemGroup(placement: .navigationBarTrailing) {
                    trailingToolbarButtons
                }
                #else
                ToolbarItem(placement: .navigation) {
                    leadingToolbarStatus
                }
                ToolbarItemGroup(placement: .primaryAction) {
                    trailingToolbarButtons
                }
                #endif
            }
        }
    }

    @ViewBuilder
    private var leadingToolbarStatus: some View {
        if let snap = viewModel.snapshot {
            let meshSuffix = viewModel.meshState.transportState == .active
                ? " • BLE \(viewModel.meshState.peers.count) peer\(viewModel.meshState.peers.count == 1 ? "" : "s")"
                : ""
            Text("Div 5 • \(snap.statistics.totalActivelyReleasingCount) active\(meshSuffix)")
                .font(.caption.weight(.semibold))
                .foregroundColor(.secondary)
        }
    }

    @ViewBuilder
    private var trailingToolbarButtons: some View {
        Button {
            viewModel.cycleThemePreference()
        } label: {
            Image(
                systemName: viewModel.preferences.themePreference == .daylight
                    ? "sun.max.fill"
                    : "moon.fill"
            )
        }
        .accessibilityLabel("Cycle Night and Daylight Theme")

        if viewModel.snapshot != nil {
            ShareLink(item: viewModel.buildShiftReportText()) {
                Image(systemName: "square.and.arrow.up")
            }
            .accessibilityLabel("Share Shift Handoff Report")
        }

        Button {
            Task { await viewModel.refreshQueue() }
        } label: {
            Image(systemName: "arrow.clockwise")
        }
        .disabled(viewModel.isLoading)
        .keyboardShortcut("r", modifiers: .command)
        .accessibilityLabel("Refresh Discharge Board")
    }

    private var preferredScheme: ColorScheme? {
        switch viewModel.preferences.themePreference {
        case .system: return nil
        case .nightShift: return .dark
        case .daylight: return .light
        }
    }
}
