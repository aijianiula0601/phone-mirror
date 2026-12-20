import AppKit
import SwiftUI

/**
 还没连上时的页面。
 功能：输入 6 位验证码去连接。正在找手机或重连时显示转圈和取消按钮。
 参数 session 是投屏会话，code 和 manualHost 是输入的验证码和手动 IP。recentCodes 是最近连过的码，onConnect 负责连接。
 */
struct ConnectView: View {
    @ObservedObject var session: MirrorSession
    @Binding var code: String
    @Binding var manualHost: String
    let recentCodes: [String]
    var onConnect: () -> Void

    @State private var showManual = false
    @State private var codeFocused = false
    @State private var historyOpen = false
    @State private var pointerInField = false
    @State private var pointerInEditor = false
    @State private var pointerInList = false
    @State private var highlighted: String?

    var body: some View {
        VStack(spacing: 0) {
            Spacer()
            Image(nsImage: NSApp.applicationIconImage)
                .resizable()
                .frame(width: 104, height: 104)
            Text("手镜")
                .font(.system(size: 28, weight: .bold))
                .foregroundStyle(Theme.text)
                .padding(.top, 6)
            if session.phase == .connecting {
                connecting
            } else {
                entry
            }
            Spacer()
            Text("手机和这台 Mac 要连同一个 Wi-Fi")
                .font(.caption)
                .foregroundStyle(Theme.subtext)
                .padding(.bottom, 18)
        }
        .padding(.horizontal, 36)
        .frame(maxWidth: 460)
        .overlayPreferenceValue(CodeFieldBounds.self) { anchor in
            if historyOpen, let anchor, !recentCodes.isEmpty {
                GeometryReader { geometry in
                    let field = geometry[anchor]
                    let room = max(0, geometry.size.height - field.maxY - 6)
                    let height = min(152, CGFloat(recentCodes.count) * 32 + 8, room)
                    historyList
                        .frame(width: field.width, height: height)
                        .position(x: field.midX, y: field.maxY + height / 2)
                }
            }
        }
        .task(id: pointerInField || pointerInEditor || pointerInList) {
            guard !pointerInField, !pointerInEditor, !pointerInList, historyOpen else { return }
            // 两个相邻视图分别收到移出和移入事件，留出跨过边界的时间。
            try? await Task.sleep(for: .milliseconds(180))
            if !Task.isCancelled { closeHistory() }
        }
        .onChange(of: session.phase) { _, _ in
            closeHistory()
            pointerInField = false
            pointerInEditor = false
        }
        .onReceive(NotificationCenter.default.publisher(for: NSWindow.didResignKeyNotification)) { _ in closeHistory() }
    }

    /** 输入验证码的那一块：验证码、连接按钮、手动 IP。 */
    private var entry: some View {
        VStack(spacing: 16) {
            Text("打开手机上的「手镜」，把那 6 位验证码填到这里")
                .font(.callout)
                .foregroundStyle(Theme.subtext)
                .multilineTextAlignment(.center)
                .padding(.top, 6)
            codeField
            if !session.status.isEmpty {
                Text(session.status)
                    .font(.callout)
                    .foregroundStyle(Theme.warn)
                    .multilineTextAlignment(.center)
                    .fixedSize(horizontal: false, vertical: true)
            }
            Button("连接", action: onConnect)
                .buttonStyle(PillButtonStyle(filled: true, wide: true))
                .disabled(code.count != 6)
            Button(showManual ? "收起" : "找不到手机？手动填 IP") {
                showManual.toggle()
            }
            .buttonStyle(.plain)
            .font(.callout)
            .foregroundStyle(Theme.accent)
            if showManual || !manualHost.isEmpty {
                VStack(alignment: .leading, spacing: 6) {
                    TextField("手机页面上显示的 IP，比如 192.168.1.8", text: $manualHost)
                        .textFieldStyle(.plain)
                        .onSubmit { if code.count == 6 { onConnect() } }
                        .font(.system(size: 14, design: .monospaced))
                        .foregroundStyle(Theme.text)
                        .padding(10)
                        .background(Theme.card, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                        .overlay(RoundedRectangle(cornerRadius: 10, style: .continuous).stroke(Theme.line))
                    Text("平时留空就行，会自动找。")
                        .font(.caption)
                        .foregroundStyle(Theme.subtext)
                }
            }
        }
    }

    /** 原生编辑框支持输入、粘贴和选择历史；列表锚定在下边缘，展开时页面不会移动。 */
    private var codeField: some View {
        ConnectionCodeEditor(
            code: Binding(get: { code }, set: { code = $0; closeHistory() }),
            onFocus: { focused in
                codeFocused = focused
                if !focused && !pointerInList { closeHistory() }
            },
            onHover: { inside in
                pointerInEditor = inside
                if inside { openHistory() }
            },
            onClick: openHistory,
            onCommand: handleCommand
        )
        .frame(height: 42)
        .padding(.horizontal, 36)
        .padding(.vertical, 12)
        .contentShape(Rectangle())
        .simultaneousGesture(TapGesture().onEnded { openHistory() })
        .background(Theme.card, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        .overlay {
            RoundedRectangle(cornerRadius: 14, style: .continuous)
                .stroke(codeFocused ? Theme.accent : Theme.line, lineWidth: codeFocused ? 2 : 1)
                .allowsHitTesting(false)
        }
        .overlay(alignment: .trailing) {
            if !recentCodes.isEmpty {
                Button(action: openHistory) {
                    Image(systemName: "chevron.down")
                        .font(.callout.weight(.semibold))
                        .foregroundStyle(Theme.subtext)
                        .padding(10)
                }
                .buttonStyle(.plain)
                .accessibilityLabel("历史连接码")
                .padding(.trailing, 4)
            }
        }
        .onHover { inside in
            pointerInField = inside
            if inside { openHistory() }
        }
        .anchorPreference(key: CodeFieldBounds.self, value: .bounds) { $0 }
    }

    /** 历史记录按传入顺序显示，鼠标点选或用上下键选定，回填后由用户决定何时连接。 */
    private var historyList: some View {
        ScrollViewReader { reader in
            ScrollView {
                LazyVStack(spacing: 0) {
                    ForEach(recentCodes, id: \.self) { item in
                        Button { select(item) } label: {
                            Text(item)
                                .font(.system(.body, design: .monospaced))
                                .foregroundStyle(Theme.text)
                                .frame(maxWidth: .infinity, minHeight: 32)
                                .background(highlighted == item ? Theme.accent.opacity(0.35) : .clear)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .focusable(false)
                        .id(item)
                    }
                }
                .padding(.vertical, 4)
            }
            .onChange(of: highlighted) { _, item in
                if let item { reader.scrollTo(item) }
            }
        }
        .background(Theme.card, in: RoundedRectangle(cornerRadius: 10))
        .clipShape(RoundedRectangle(cornerRadius: 10))
        .overlay(RoundedRectangle(cornerRadius: 10).stroke(Theme.line).allowsHitTesting(false))
        .shadow(radius: 5, y: 3)
        .onHover { pointerInList = $0 }
    }

    /** 有成功连接记录时展开；无参数、无返回值，悬停不会切换焦点。 */
    private func openHistory() {
        if !recentCodes.isEmpty { historyOpen = true }
    }

    /** 收起记录并清空临时选中项。无参数、无返回值，保留当前输入。 */
    private func closeHistory() {
        historyOpen = false
        pointerInList = false
        highlighted = nil
    }

    /** 把历史连接码 item 填到输入框。无返回值，不会发起连接。 */
    private func select(_ item: String) {
        code = item
        closeHistory()
    }

    /** 处理编辑器传来的 command。返回 true 时系统不再执行该按键，避免选码时同时触发连接按钮。 */
    private func handleCommand(_ command: Selector) -> Bool {
        switch command {
        case #selector(NSResponder.moveDown(_:)), #selector(NSResponder.moveUp(_:)):
            guard !recentCodes.isEmpty else { return false }
            openHistory()
            let down = command == #selector(NSResponder.moveDown(_:))
            let current = highlighted.flatMap { recentCodes.firstIndex(of: $0) }
            let last = recentCodes.count - 1
            let index = down ? min((current ?? -1) + 1, last) : max((current ?? recentCodes.count) - 1, 0)
            highlighted = recentCodes[index]
        case #selector(NSResponder.cancelOperation(_:)):
            guard historyOpen else { return false }
            closeHistory()
        case #selector(NSResponder.insertNewline(_:)):
            if historyOpen, let highlighted {
                select(highlighted)
            } else if code.count == 6 {
                closeHistory()
                onConnect()
            }
        default:
            return false
        }
        return true
    }

    /** 正在找手机或重连时的那一块：转圈、原因、取消按钮。 */
    private var connecting: some View {
        VStack(spacing: 14) {
            ProgressView()
                .controlSize(.regular)
                .padding(.top, 18)
            Text(session.status)
                .font(.headline)
                .foregroundStyle(Theme.text)
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
            Text("手机和 Mac 需要连同一个 Wi-Fi。可以取消后手动填手机页面上的 IP。")
                .font(.callout)
                .foregroundStyle(Theme.subtext)
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
            Button("取消", action: session.disconnect)
                .buttonStyle(PillButtonStyle())
                .padding(.top, 4)
        }
    }
}

/** 传递输入框在连接页内的位置；只用于放置浮层，窗口缩放后自动重新测量。 */
private struct CodeFieldBounds: PreferenceKey {
    static let defaultValue: Anchor<CGRect>? = nil

    /** 从当前子视图的 nextValue 取出编辑框位置并写入 value。无返回值。 */
    static func reduce(value: inout Anchor<CGRect>?, nextValue: () -> Anchor<CGRect>?) {
        value = nextValue() ?? value
    }
}
