import SwiftUI
import CookJailReleaseCore

struct StatusPalette {
    let imminentBg: Color
    let imminentFg: Color
    let activeBg: Color
    let activeFg: Color
    let noGoBg: Color
    let noGoFg: Color
    let dischargedBg: Color
    let dischargedFg: Color
    let clearBannerBg: Color
    let clearBannerFg: Color
    let canvasBg: Color
    let cardBg: Color
    let cardAltBg: Color
    let border: Color
    let accentSky: Color
    let accentAmber: Color

    static let nightShift = StatusPalette(
        imminentBg: Color(hex: 0x0E3A2A),
        imminentFg: Color(hex: 0x4ADE80),
        activeBg: Color(hex: 0x132C47),
        activeFg: Color(hex: 0x7DD3FC),
        noGoBg: Color(hex: 0x43161B),
        noGoFg: Color(hex: 0xFCA5A5),
        dischargedBg: Color(hex: 0x16353A),
        dischargedFg: Color(hex: 0x5EEAD4),
        clearBannerBg: Color(hex: 0x1C2530),
        clearBannerFg: Color(hex: 0xE2E8F0),
        canvasBg: Color(hex: 0x0B1118),
        cardBg: Color(hex: 0x111923),
        cardAltBg: Color(hex: 0x1A2533),
        border: Color(hex: 0x324254),
        accentSky: Color(hex: 0x38BDF8),
        accentAmber: Color(hex: 0xF59E0B)
    )

    static let daylight = StatusPalette(
        imminentBg: Color(hex: 0xD1FAE5),
        imminentFg: Color(hex: 0x065F46),
        activeBg: Color(hex: 0xE0F2FE),
        activeFg: Color(hex: 0x075985),
        noGoBg: Color(hex: 0xFEE2E2),
        noGoFg: Color(hex: 0x991B1B),
        dischargedBg: Color(hex: 0xCCFBF1),
        dischargedFg: Color(hex: 0x115E59),
        clearBannerBg: Color(hex: 0xE2E8F0),
        clearBannerFg: Color(hex: 0x0F172A),
        canvasBg: Color(hex: 0xF4F7FA),
        cardBg: Color(hex: 0xFFFFFF),
        cardAltBg: Color(hex: 0xE6EEF6),
        border: Color(hex: 0xCBD5E1),
        accentSky: Color(hex: 0x0369A1),
        accentAmber: Color(hex: 0xB45309)
    )

    static func forColorScheme(_ colorScheme: ColorScheme) -> StatusPalette {
        colorScheme == .dark ? .nightShift : .daylight
    }

    func badgeColors(for category: DischargeCategory) -> (bg: Color, fg: Color, label: String) {
        switch category {
        case .imminent: return (imminentBg, imminentFg, "IMMINENT")
        case .activeProcessing: return (activeBg, activeFg, "REVIEWING")
        case .noGoHold: return (noGoBg, noGoFg, "NO GO / HOLD")
        case .discharged: return (dischargedBg, dischargedFg, "DISCHARGED")
        }
    }
}

extension Color {
    init(hex: UInt32, opacity: Double = 1.0) {
        let r = Double((hex >> 16) & 0xFF) / 255.0
        let g = Double((hex >> 8) & 0xFF) / 255.0
        let b = Double(hex & 0xFF) / 255.0
        self.init(.sRGB, red: r, green: g, blue: b, opacity: opacity)
    }
}
