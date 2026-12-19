import AppKit
import SwiftUI

/**
 还没连上时的页面。
 功能：输入 6 位验证码去连接。正在找手机或重连时显示转圈和取消按钮。
 参数 session 是投屏会话，code 和 manualHost 是记住的验证码和手动 IP，onConnect 是点连接时要做的事。
 */
struct ConnectView: View {
    @ObservedObject var session: MirrorSession
    @Binding var code: String
    @Binding var manualHost: String
    var onConnect: () -> Void

    @State private var showManual = false
    @FocusState private var codeFocused: Bool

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
        .onAppear { codeFocused = true }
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
                .keyboardShortcut(.defaultAction)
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

    /** 验证码输入框：大号等宽数字，居中。只留数字，最多 6 位，粘贴带空格的验证码也能用。 */
    private var codeField: some View {
        TextField("6 位验证码", text: $code)
            .textFieldStyle(.plain)
            .focused($codeFocused)
            .font(.system(size: 34, weight: .semibold, design: .monospaced))
            .foregroundStyle(Theme.text)
            .multilineTextAlignment(.center)
            .padding(.vertical, 12)
            .background(Theme.card, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .stroke(codeFocused ? Theme.accent : Theme.line, lineWidth: codeFocused ? 2 : 1)
            )
            .onChange(of: code) { _, newValue in
                let filtered = String(newValue.filter(\.isNumber).prefix(6))
                if filtered != code { code = filtered }
            }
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
            Text("会一直自动重试，不用再点。\n手机锁屏或停了投屏就会断开：解锁手机，点一次「开始投屏」，这里会自己连上，验证码不变。\n一直连不上就点取消，手动填手机页面上的 IP。")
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
