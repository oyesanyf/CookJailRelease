import SwiftUI
import CookJailReleaseCore

struct ShiftMeshView: View {
    @ObservedObject var viewModel: DischargeViewModel
    let onSwitchToQueue: () -> Void
    @Environment(\.colorScheme) private var colorScheme
    @State private var draft = ""
    @State private var expandPrivacy = false
    @FocusState private var composerFocused: Bool

    private var palette: StatusPalette { StatusPalette.forColorScheme(colorScheme) }
    private var mesh: MeshUiSnapshot { viewModel.meshState }
    private var isActive: Bool { mesh.transportState == .active }
    private var hasLiveBoardToShare: Bool {
        if let snap = viewModel.snapshot {
            return !snap.isFromOfflineCache
        }
        return false
    }

    var body: some View {
        VStack(spacing: 0) {
            ScrollView {
                LazyVStack(spacing: 12) {
                    welcomeHeaderCard

                    if let relayed = mesh.latestRelayedSummary {
                        relayedBoardCard(relayed)
                    }

                    if isActive {
                        quickBeaconsSection
                        messagesHeaderRow

                        if mesh.messages.isEmpty {
                            emptyListeningCard
                        } else {
                            ForEach(mesh.messages) { msg in
                                messageBubble(msg)
                            }
                        }
                    }

                    privacyReminderCard
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 12)
            }
            .background(palette.canvasBg.ignoresSafeArea())

            if isActive {
                Divider()
                HStack(spacing: 8) {
                    TextField("Message nearby volunteers...", text: $draft)
                        .textFieldStyle(.roundedBorder)
                        .submitLabel(.send)
                        .focused($composerFocused)
                        .onChange(of: draft) { newValue in
                            if newValue.count > BitchatWireSpec.maxUserMessageChars {
                                draft = String(newValue.prefix(BitchatWireSpec.maxUserMessageChars))
                            }
                        }
                        .onSubmit {
                            submitDraft()
                        }

                    Button {
                        submitDraft()
                    } label: {
                        Image(systemName: "paperplane.fill")
                            .font(.headline)
                            .padding(8)
                    }
                    .disabled(draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    .accessibilityLabel("Send nearby message")
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
                .background(palette.cardBg)
            }
        }
    }

    private func submitDraft() {
        let trimmed = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        viewModel.sendMeshMessage(trimmed)
        draft = ""
        composerFocused = false
    }

    private var welcomeHeaderCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .center, spacing: 10) {
                Image(systemName: isActive ? "dot.radiowaves.left.and.right" : "antenna.radiowaves.left.and.right")
                    .font(.title2)
                    .foregroundColor(isActive ? palette.activeFg : palette.accentSky)

                VStack(alignment: .leading, spacing: 2) {
                    Text("Division 5 Nearby Chat")
                        .font(.headline.bold())
                        .foregroundColor(isActive ? palette.activeFg : .primary)
                    Text(
                        isActive
                            ? "\(mesh.peers.count) nearby • 2-Way BLE (\(mesh.centralLinks) out / \(mesh.peripheralSubscribers) sub) • You: \(mesh.localHandle)"
                            : "Off by default • Bitchat Bluetooth mesh"
                    )
                    .font(.caption)
                    .foregroundColor(isActive ? palette.activeFg.opacity(0.85) : .secondary)
                }

                Spacer()

                Toggle("", isOn: Binding(
                    get: { isActive },
                    set: { viewModel.setMeshEnabled($0) }
                ))
                .labelsHidden()
            }

            Text("Coordinate with nearby volunteers and waiting families outside Division 5 over Bluetooth — no phone numbers, accounts, or cell data required.")
                .font(.footnote)
                .foregroundColor(isActive ? palette.activeFg.opacity(0.92) : .secondary)

            if let note = mesh.statusNote {
                Text(note)
                    .font(.caption.weight(.medium))
                    .foregroundColor(isActive ? palette.activeFg : palette.noGoFg)
            }

            if !isActive {
                Button {
                    viewModel.setMeshEnabled(true)
                } label: {
                    Label("Turn On Nearby Bluetooth Chat", systemImage: "dot.radiowaves.left.and.right")
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
            } else if hasLiveBoardToShare {
                Button {
                    viewModel.shareCurrentBoardToMesh()
                } label: {
                    Label("Relay Live Board Summary to Nearby Devices", systemImage: "square.and.arrow.up")
                        .font(.footnote.weight(.semibold))
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(.bordered)
                .tint(palette.activeFg)
            }
        }
        .padding(16)
        .background(isActive ? palette.activeBg : palette.cardBg)
        .overlay(
            RoundedRectangle(cornerRadius: 14)
                .stroke(
                    isActive ? palette.activeFg.opacity(0.5) : palette.border.opacity(0.6),
                    lineWidth: isActive ? 1.5 : 1
                )
        )
        .cornerRadius(14)
    }

    private func relayedBoardCard(_ relayed: MeshQueueSummary) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("Board Update Received via Local Bluetooth Mesh")
                .font(.subheadline.bold())
                .foregroundColor(palette.dischargedFg)
            Text("\(relayed.imminentCount) imminent • \(relayed.activeProcessingCount) reviewing • \(relayed.noGoHoldCount) NO GO • \(relayed.dischargedOnBoardCount) released")
                .font(.footnote)
                .foregroundColor(palette.dischargedFg)
            let sender = relayed.relayedByHandle.isEmpty ? "nearby volunteer" : relayed.relayedByHandle
            let boardClock = relayed.officialBoardTimestamp
                ?? ShiftReportFormatter.formatLocalSyncTime(epochMs: relayed.fetchedAtMs)
            Text("From \(sender) • \(boardClock)")
                .font(.caption)
                .foregroundColor(palette.dischargedFg.opacity(0.85))
            Button("View on Queue Tab") {
                viewModel.applyLatestRelayedBoard()
                onSwitchToQueue()
            }
            .buttonStyle(.bordered)
            .tint(palette.dischargedFg)
            .font(.footnote.weight(.semibold))
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(14)
        .background(palette.dischargedBg)
        .overlay(
            RoundedRectangle(cornerRadius: 14)
                .stroke(palette.dischargedFg.opacity(0.45), lineWidth: 1)
        )
        .cornerRadius(14)
    }

    private var quickBeaconsSection: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("Quick Volunteer Check-Ins")
                .font(.caption.weight(.semibold))
                .foregroundColor(.secondary)

            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(VolunteerShiftBeacon.allCases) { beacon in
                        Button(beacon.rawValue) {
                            viewModel.sendMeshBeacon(beacon)
                        }
                        .font(.caption.weight(.semibold))
                        .padding(.horizontal, 12)
                        .padding(.vertical, 8)
                        .background(palette.cardBg)
                        .foregroundColor(.primary)
                        .overlay(
                            RoundedRectangle(cornerRadius: 10)
                                .stroke(palette.border.opacity(0.75), lineWidth: 1)
                        )
                        .cornerRadius(10)
                    }
                }
            }
        }
    }

    private var messagesHeaderRow: some View {
        HStack {
            Text("Nearby Messages (\(mesh.messages.count))")
                .font(.subheadline.bold())
            Spacer()
            if !mesh.messages.isEmpty {
                Button(role: .destructive) {
                    viewModel.clearMeshHistory()
                } label: {
                    Label("Clear", systemImage: "trash")
                        .font(.caption)
                }
            }
        }
    }

    private var emptyListeningCard: some View {
        Text("Listening for nearby Cook Release Monitor and Bitchat devices — Android, iPhone, Windows, and Mac (~30–100m via BLE mesh). Tap a quick check-in above or say hi below.")
            .font(.footnote)
            .foregroundColor(.secondary)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(14)
            .background(palette.cardAltBg)
            .cornerRadius(12)
    }

    private func messageBubble(_ msg: MeshShiftMessage) -> some View {
        let bubbleBg = msg.isFromSelf ? palette.activeBg : palette.cardBg
        let accent = msg.isFromSelf ? palette.activeFg : palette.accentSky
        let senderLabel = msg.isFromSelf
            ? "You (\(msg.senderHandle))"
            : "\(msg.senderHandle) • \(msg.hopCount) hop\(msg.hopCount == 1 ? "" : "s")"

        return VStack(alignment: .leading, spacing: 4) {
            HStack {
                Text(senderLabel)
                    .font(.caption.bold())
                    .foregroundColor(accent)
                Spacer()
                Text(ShiftReportFormatter.formatLocalSyncTime(epochMs: msg.timestampMs))
                    .font(.caption2)
                    .foregroundColor(.secondary)
                if !msg.isFromSelf {
                    Button {
                        viewModel.toggleMuteMeshPeer(msg.senderIdHex)
                    } label: {
                        Image(systemName: "nosign")
                            .font(.caption)
                            .foregroundColor(.secondary)
                    }
                    .accessibilityLabel("Mute \(msg.senderHandle)")
                }
            }
            Text(msg.text)
                .font(.subheadline)
                .foregroundColor(msg.isFromSelf ? palette.activeFg : .primary)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.horizontal, 12)
        .padding(.vertical, 10)
        .background(bubbleBg)
        .overlay(
            RoundedRectangle(cornerRadius: 14)
                .stroke(accent.opacity(0.32), lineWidth: 1)
        )
        .cornerRadius(14)
    }

    private var privacyReminderCard: some View {
        CollapsibleSectionCard(
            title: "Privacy Reminder",
            summary: "Public Bluetooth range • Watchlists are never sent",
            isExpanded: $expandPrivacy,
            backgroundColor: palette.cardAltBg,
            borderColor: palette.border
        ) {
            Text("Nearby Bluetooth messages are public to anyone within Bluetooth range. Never share private names or case details here. Your pinned Watchlist and notes stay strictly on this device and are never broadcast.")
                .font(.caption)
                .foregroundColor(.secondary)
        }
    }
}
