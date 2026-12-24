import SwiftUI

/**
 连上之后的页面。
 功能：上面是状态和亮度、锁屏、断开按钮，中间是手机画面，下面是返回、主页、最近任务。
 注意：键盘对着手机画面时直接打字、按快捷键就行，文件拖到画面上就发到手机。
 */
struct MirrorView: View {
    @ObservedObject var session: MirrorSession
    @State private var showBrightness = false

    var body: some View {
        VStack(spacing: 10) {
            topBar
            if session.phase == .recovering {
                banner(session.status)
            } else if let message = session.displayMessage {
                banner(message)
            } else if !session.canControl {
                banner("现在只能看，不能点。请在手机上的「手镜」打开「允许电脑操作」。")
            }
            ScreenCanvas(
                frames: session.frames,
                onTouch: session.supportsLiveTouch ? session.sendTouch : nil,
                onTap: { x, y in session.tap(x: x, y: y) },
                onSwipe: { x1, y1, x2, y2, duration in
                    session.swipe(x1: x1, y1: y1, x2: x2, y2: y2, durationMs: duration)
                },
                onBack: { session.press(Protocol.buttonBack) },
                onHome: { session.press(Protocol.buttonHome) },
                onText: { session.sendText($0) },
                onKey: { session.sendKey($0, modifiers: $1) },
                onFiles: { session.sendFiles($0) }
            )
            .shadow(color: .black.opacity(0.45), radius: 14, y: 6)
            .allowsHitTesting(session.phase == .connected && session.canControl && session.displayMessage == nil)
            .overlay(alignment: .top) { noticeBubble }
            bottomBar
                .disabled(session.phase != .connected || session.displayMessage != nil)
        }
        .padding(.horizontal, 14)
        .padding(.bottom, 14)
        .onAppear { session.setMirrorVisible(true) }
        .onDisappear { session.setMirrorVisible(false) }
        .animation(.easeOut(duration: 0.2), value: session.notice)
        .animation(.easeOut(duration: 0.2), value: session.canControl)
    }

    /** 顶部一行：连接状态，亮度、锁屏和断开。 */
    private var topBar: some View {
        HStack(spacing: 8) {
            Circle()
                .fill(session.phase == .recovering ? Theme.warn : Theme.accent)
                .frame(width: 8, height: 8)
            Text(session.phase == .recovering ? "恢复中" : "已连上")
                .font(.system(size: 13, weight: .semibold))
                .foregroundStyle(Theme.text)
            if session.receivingAudio {
                audioButton
            } else {
                Text("直接用键盘打字，文件拖进画面就能发")
                    .font(.caption)
                    .foregroundStyle(Theme.subtext)
                    .lineLimit(1)
                    .layoutPriority(-1)
            }
            Spacer()
            Button {
                showBrightness.toggle()
            } label: {
                Label("亮度", systemImage: "sun.max.fill")
            }
            .buttonStyle(PillButtonStyle())
            .disabled(session.phase != .connected || session.displayMessage != nil)
            .help("调手机屏幕的亮度。调暗了这里照样能看能操作")
            .popover(isPresented: $showBrightness, arrowEdge: .bottom) { BrightnessPanel(session: session) }
            Button {
                session.press(Protocol.buttonLock)
            } label: {
                Label("锁屏", systemImage: "lock.fill")
            }
            .buttonStyle(PillButtonStyle())
            .disabled(session.phase != .connected || session.displayMessage != nil)
            .help("锁定手机并断开，按手机设置的重连时限等待再连")
            Button("断开", action: session.disconnect)
                .buttonStyle(PillButtonStyle())
        }
    }

    /** 仅在接收手机播放声时显示本地静音按钮，不改变手机的共享开关。 */
    private var audioButton: some View {
        let action = session.audioMuted ? "恢复播放" : "本地静音"
        return Button(action: session.toggleAudioMute) {
            Image(systemName: session.audioMuted ? "speaker.slash.fill" : "speaker.wave.2.fill")
                .font(.system(size: 13))
                .foregroundStyle(session.audioMuted ? Theme.subtext : Theme.accent)
                .padding(6)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("\(action)，正在接收手机播放声")
        .help("正在接收手机播放声，点按\(action)。停止共享请在手机上关闭「共享声音」。")
    }

    /** 用横幅持续显示参数 message 中的手机状态，状态解除时由上层收起。返回一行可换行的提醒。 */
    private func banner(_ message: String) -> some View {
        HStack(alignment: .top, spacing: 8) {
            Image(systemName: "hand.raised.fill")
            Text(message)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
        }
        .font(.callout)
        .foregroundStyle(Theme.warn)
        .padding(10)
        .background(Theme.warn.opacity(0.12), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
    }

    /** 手机发来的一句提示，浮在画面上方，过几秒自己消失。 */
    @ViewBuilder
    private var noticeBubble: some View {
        if let notice = session.notice {
            Text(notice)
                .font(.callout)
                .foregroundStyle(Theme.text)
                .multilineTextAlignment(.center)
                .padding(.horizontal, 14)
                .padding(.vertical, 8)
                .background(.black.opacity(0.78), in: Capsule())
                .padding(12)
                .transition(.opacity)
        }
    }

    /** 底部一行：返回、主页、最近任务。 */
    private var bottomBar: some View {
        HStack(spacing: 10) {
            navButton("返回", "chevron.left", Protocol.buttonBack)
            navButton("主页", "circle", Protocol.buttonHome)
            navButton("最近任务", "square.on.square", Protocol.buttonRecents)
        }
    }

    /**
     一个导航键。
     参数 title 是文字，icon 是 SF Symbols 图标名，button 是 Protocol.buttonXxx。
     */
    private func navButton(_ title: String, _ icon: String, _ button: UInt8) -> some View {
        Button {
            session.press(button)
        } label: {
            Label(title, systemImage: icon)
                .frame(maxWidth: .infinity)
        }
        .buttonStyle(PillButtonStyle())
    }
}
