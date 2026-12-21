import SwiftUI

/// Reusable collapsible card used across Queue, Stats, Nearby, and Shift tabs so long
/// screens stay calm and scannable while keeping full details one tap away.
struct CollapsibleSectionCard<Content: View>: View {
    let title: String
    let summary: String?
    @Binding var isExpanded: Bool
    let backgroundColor: Color
    let borderColor: Color
    let badgeText: String?
    let badgeBg: Color?
    let badgeFg: Color?
    @ViewBuilder let content: () -> Content

    init(
        title: String,
        summary: String? = nil,
        isExpanded: Binding<Bool>,
        backgroundColor: Color,
        borderColor: Color,
        badgeText: String? = nil,
        badgeBg: Color? = nil,
        badgeFg: Color? = nil,
        @ViewBuilder content: @escaping () -> Content
    ) {
        self.title = title
        self.summary = summary
        self._isExpanded = isExpanded
        self.backgroundColor = backgroundColor
        self.borderColor = borderColor
        self.badgeText = badgeText
        self.badgeBg = badgeBg
        self.badgeFg = badgeFg
        self.content = content
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            Button {
                withAnimation(.easeInOut(duration: 0.2)) {
                    isExpanded.toggle()
                }
            } label: {
                HStack(spacing: 10) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(title)
                            .font(.subheadline.bold())
                            .foregroundColor(.primary)
                            .lineLimit(1)
                        if let summary, !summary.isEmpty {
                            Text(summary)
                                .font(.caption)
                                .foregroundColor(.secondary)
                                .lineLimit(2)
                                .multilineTextAlignment(.leading)
                        }
                    }
                    Spacer(minLength: 4)
                    if let badgeText, !badgeText.isEmpty {
                        Text(badgeText)
                            .font(.caption2.bold())
                            .padding(.horizontal, 8)
                            .padding(.vertical, 3)
                            .background(badgeBg ?? borderColor.opacity(0.2))
                            .foregroundColor(badgeFg ?? .primary)
                            .cornerRadius(8)
                    }
                    Image(systemName: "chevron.down")
                        .font(.caption.weight(.semibold))
                        .foregroundColor(.secondary)
                        .rotationEffect(.degrees(isExpanded ? 180 : 0))
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 14)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)

            if isExpanded {
                VStack(alignment: .leading, spacing: 10) {
                    Divider()
                    content()
                }
                .padding(.horizontal, 16)
                .padding(.bottom, 16)
            }
        }
        .background(backgroundColor)
        .overlay(
            RoundedRectangle(cornerRadius: 14)
                .stroke(borderColor.opacity(isExpanded ? 0.75 : 0.45), lineWidth: 1)
        )
        .cornerRadius(14)
    }
}

/// Compact header bar for collapsible detainee groups on the Queue tab.
struct CollapsibleGroupHeader: View {
    let title: String
    let count: Int
    let subtitle: String
    let badgeBg: Color
    let badgeFg: Color
    let cardBg: Color
    let borderColor: Color
    @Binding var isExpanded: Bool

    var body: some View {
        Button {
            withAnimation(.easeInOut(duration: 0.2)) {
                isExpanded.toggle()
            }
        } label: {
            HStack(spacing: 10) {
                Text("\(count)")
                    .font(.subheadline.bold())
                    .padding(.horizontal, 10)
                    .padding(.vertical, 4)
                    .background(badgeBg)
                    .foregroundColor(badgeFg)
                    .cornerRadius(8)

                VStack(alignment: .leading, spacing: 1) {
                    Text(title)
                        .font(.subheadline.bold())
                        .foregroundColor(.primary)
                        .lineLimit(1)
                    Text(subtitle)
                        .font(.caption2)
                        .foregroundColor(.secondary)
                        .lineLimit(1)
                }

                Spacer(minLength: 4)

                Text(isExpanded ? "Hide" : "Show")
                    .font(.caption.weight(.semibold))
                    .foregroundColor(badgeFg)

                Image(systemName: "chevron.down")
                    .font(.caption.weight(.semibold))
                    .foregroundColor(badgeFg)
                    .rotationEffect(.degrees(isExpanded ? 180 : 0))
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 12)
            .background(cardBg)
            .overlay(
                RoundedRectangle(cornerRadius: 12)
                    .stroke(isExpanded ? badgeFg.opacity(0.55) : borderColor.opacity(0.55), lineWidth: 1)
            )
            .cornerRadius(12)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}

struct ExpandCollapseAllRow: View {
    let label: String
    let anyCollapsed: Bool
    let onToggleAll: (Bool) -> Void

    var body: some View {
        HStack {
            Text(label)
                .font(.caption)
                .foregroundColor(.secondary)
            Spacer()
            Button(anyCollapsed ? "Expand All" : "Collapse All") {
                withAnimation(.easeInOut(duration: 0.2)) {
                    onToggleAll(anyCollapsed)
                }
            }
            .font(.caption.weight(.semibold))
        }
        .padding(.horizontal, 2)
    }
}
