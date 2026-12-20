import SwiftUI

/**
 手镜的 Mac 窗口。
 功能：没连上时显示输入验证码的页面，连上后显示手机画面。
 注意：验证码和手动 IP 会记下来，下次打开直接自动连。
 */
struct ContentView: View {
    @ObservedObject private var session = MirrorSession.shared
    @AppStorage("code") private var code = ""
    @AppStorage("manualHost") private var manualHost = ""

    var body: some View {
        ZStack {
            Theme.background.ignoresSafeArea()
            if session.phase == .connected || session.phase == .recovering {
                MirrorView(session: session)
            } else {
                ConnectView(session: session, code: $code, manualHost: $manualHost, recentCodes: session.recentCodes, onConnect: connect)
            }
        }
        .frame(minWidth: 400, minHeight: 640)
        .preferredColorScheme(.dark)
        .onAppear {
            // 上次连过就直接连，不用每次再输一遍
            if code.count == 6 { connect() }
        }
    }

    /** 用当前验证码和手动 IP 去连。 */
    private func connect() {
        session.connect(code: code, manualHost: manualHost)
    }
}
