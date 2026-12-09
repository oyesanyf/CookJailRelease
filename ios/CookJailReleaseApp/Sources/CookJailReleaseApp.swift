import SwiftUI
import UIKit
import CookJailReleaseCore

@main
struct CookJailReleaseApp: App {
    @StateObject private var viewModel = DischargeViewModel()
    @State private var selectedTab = 0
    @State private var showOfficialPortalSheet = false

    var body: some Scene {
        WindowGroup {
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
                    .badge(
                        viewModel.meshState.transportState == .active
                            ? viewModel.meshState.peers.count
                            : 0
                    )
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
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .navigationBarLeading) {
                        if let snap = viewModel.snapshot {
                            Text("Div 5 • \(snap.statistics.totalActivelyReleasingCount) active")
                                .font(.caption.weight(.semibold))
                                .foregroundColor(.secondary)
                        }
                    }
                    ToolbarItemGroup(placement: .navigationBarTrailing) {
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
                        .accessibilityLabel("Refresh Discharge Board")
                    }
                }
            }
            .preferredColorScheme(preferredScheme)
            .onAppear {
                UIApplication.shared.isIdleTimerDisabled = viewModel.preferences.keepScreenAwake
            }
            .onChange(of: viewModel.preferences.keepScreenAwake) { keepAwake in
                UIApplication.shared.isIdleTimerDisabled = keepAwake
            }
            .fullScreenCover(isPresented: $showOfficialPortalSheet) {
                OfficialPortalWebSheet(
                    urlString: DischargeRepository.officialPortalUrl,
                    title: "Official Discharge Portal"
                )
            }
        }
    }

    private var preferredScheme: ColorScheme? {
        switch viewModel.preferences.themePreference {
        case .system: return nil
        case .nightShift: return .dark
        case .daylight: return .light
        }
    }
}
