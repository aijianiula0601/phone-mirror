import SwiftUI

/**
 连上之后的页面。
 功能：上面是状态和锁屏、断开按钮，中间是手机画面，下面是返回、主页、最近任务和中文输入框。
 注意：键盘对着手机画面时直接打字、按快捷键就行，文件拖到画面上就发到手机。底部输入框是备用的，适合先写好一整句再发。
 */
struct MirrorView: View {
    @ObservedObject var session: MirrorSession
    @State private var draft = ""

    var body: some View {
        VStack(spacing: 10) {
            topBar
            if !session.canControl {
                banner
            }
            ScreenCanvas(
                image: session.frame,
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
            .overlay(alignment: .top) { noticeBubble }
            bottomBar
        }
        .padding(.horizontal, 14)
        .padding(.bottom, 14)
        .animation(.easeOut(duration: 0.2), value: session.notice)
        .animation(.easeOut(duration: 0.2), value: session.canControl)
    }

    /** 顶部一行：连接状态，锁屏和断开。 */
    private var topBar: some View {
        HStack(spacing: 8) {
            Circle()
                .fill(Theme.accent)
                .frame(width: 8, height: 8)
            Text("已连上")
                .font(.system(size: 13, weight: .semibold))
                .foregroundStyle(Theme.text)
            Text("直接用键盘打字，文件拖进画面就能发")
                .font(.caption)
                .foregroundStyle(Theme.subtext)
                .lineLimit(1)
            Spacer()
            Button {
                session.press(Protocol.buttonLock)
            } label: {
                Label("锁屏", systemImage: "lock.fill")
            }
            .buttonStyle(PillButtonStyle())
            .help("让手机锁屏。锁屏后投屏会停，解锁手机点一次「开始投屏」就能接着用")
            Button("断开", action: session.disconnect)
                .buttonStyle(PillButtonStyle())
        }
    }

    /** 手机没允许操作时的橙色提醒。 */
    private var banner: some View {
        HStack(alignment: .top, spacing: 8) {
            Image(systemName: "hand.raised.fill")
            Text("现在只能看，不能点。打开手机上的「手镜」，按第 1 步「允许电脑操作」做完，这里马上就能点了。")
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

    /** 底部两行：手机的三个导航键，还有备用的输入框。 */
    private var bottomBar: some View {
        VStack(spacing: 10) {
            HStack(spacing: 10) {
                navButton("返回", "chevron.left", Protocol.buttonBack)
                navButton("主页", "circle", Protocol.buttonHome)
                navButton("最近任务", "square.on.square", Protocol.buttonRecents)
            }
            HStack(spacing: 8) {
                TextField("也可以先在这里写好一整句，回车发到手机的输入框", text: $draft)
                    .textFieldStyle(.plain)
                    .foregroundStyle(Theme.text)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 9)
                    .background(Theme.card, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                    .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous).stroke(Theme.line))
                    .onSubmit(sendDraft)
                Button("发送", action: sendDraft)
                    .buttonStyle(PillButtonStyle(filled: true))
                    .disabled(draft.isEmpty)
            }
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

    /** 把底部输入框的文字发给手机，然后清空。 */
    private func sendDraft() {
        let text = draft
        guard !text.isEmpty else { return }
        session.sendText(text)
        draft = ""
    }
}
