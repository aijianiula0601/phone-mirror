import SwiftUI

/** 整个应用共用的颜色，和手机端的深绿色保持一致。 */
enum Theme {
    static let background = Color(red: 0.063, green: 0.078, blue: 0.071)
    static let card = Color(red: 0.102, green: 0.129, blue: 0.118)
    static let line = Color.white.opacity(0.08)
    static let accent = Color(red: 0.169, green: 0.659, blue: 0.533)
    static let warn = Color(red: 0.96, green: 0.65, blue: 0.25)
    static let text = Color(red: 0.957, green: 0.969, blue: 0.961)
    static let subtext = Color.white.opacity(0.55)
}

/**
 应用里的按钮样式。
 参数 filled 为 true 是绿色实心的主按钮，false 是深色的次要按钮。wide 为 true 时撑满一行。
 */
struct PillButtonStyle: ButtonStyle {
    var filled = false
    var wide = false
    @Environment(\.isEnabled) private var enabled

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.system(size: wide ? 15 : 13, weight: .semibold))
            .foregroundStyle(filled ? Color.white : Theme.text)
            .padding(.horizontal, 14)
            .padding(.vertical, wide ? 12 : 8)
            .frame(maxWidth: wide ? .infinity : nil)
            .background(filled ? Theme.accent : Theme.card, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous).stroke(Theme.line))
            .opacity(enabled ? (configuration.isPressed ? 0.7 : 1) : 0.4)
            .contentShape(Rectangle())
    }
}
