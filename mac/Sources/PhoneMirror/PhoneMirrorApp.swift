import AppKit
import Darwin
import SwiftUI
import os

/**
 手镜 Mac 应用入口。
 功能：打开一个深色窗口去连手机。忽略 SIGPIPE，避免手机突然断开时整个应用被系统杀掉。
 关掉窗口后进程还在，再点图标要把窗口重新打开。
 */
@main
struct PhoneMirrorApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate
    @Environment(\.openWindow) private var openWindow

    init() {
        signal(SIGPIPE, SIG_IGN)
    }

    var body: some Scene {
        Window("手镜", id: "main") {
            ContentView()
                .onAppear { appDelegate.openMainWindow = { openWindow(id: "main") } }
        }
        .windowStyle(.hiddenTitleBar)
        .defaultSize(width: 460, height: 880)
        .commands {
            CommandGroup(replacing: .newItem) {}
        }
    }
}

/**
 处理点图标、关窗口之后的重新显示。
 功能：窗口关掉或缩到程序坞后，再点图标要把主窗口拉回屏幕上。
 */
final class AppDelegate: NSObject, NSApplicationDelegate {
    /** 窗口已经关掉时，用这个重新打开主窗口。窗口还在时由界面在出现时登记。 */
    var openMainWindow: (() -> Void)?

    private let log = Logger(subsystem: "app.phonemirror.mac", category: "window")

    /**
     用户退出应用时结束本次投屏。参数 sender 是正在退出的应用，返回是否要等断开通知发完。
     网络线程最多等半秒发送最后一包，主线程照常处理事件，以及系统自己的退出流程。
     */
    func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
        guard MirrorSession.shared.phase != .idle else { return .terminateNow }
        MirrorSession.shared.disconnect()
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.6) {
            sender.reply(toApplicationShouldTerminate: true)
        }
        return .terminateLater
    }

    /**
     点程序坞、启动台或访达里的图标时调用。
     参数 sender 是当前应用，flag 为 true 表示已经有看得见的窗口。
     返回 true，让系统继续把应用激活到前台。
     */
    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
        log.info("------------- 点了图标，当前有可见窗口 \(flag) -------------")
        showMainWindow(sender, hasVisibleWindows: flag)
        return true
    }

    /**
     把主窗口显示到屏幕上。
     参数 app 是当前应用，hasVisibleWindows 表示现在有没有看得见的窗口。
     注意：窗口还在就拉到前面；已经关掉就重新开一个。窗口如果跑到所有屏幕外面，就移回主屏幕。
     */
    private func showMainWindow(_ app: NSApplication, hasVisibleWindows: Bool) {
        app.unhide(nil)
        app.activate(ignoringOtherApps: true)
        if hasVisibleWindows {
            if let window = mainWindow(in: app, visibleOnly: true) {
                bringFront(window)
            }
            return
        }
        // 窗口只是最小化或被藏起来时，系统里往往还留着，直接拉回来
        if let window = mainWindow(in: app, visibleOnly: false) {
            log.info("找到还在的主窗口，重新显示")
            bringFront(window)
            return
        }
        log.info("主窗口已经关掉，重新打开")
        openMainWindow?()
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            app.activate(ignoringOtherApps: true)
            if let window = self.mainWindow(in: app, visibleOnly: false) {
                self.bringFront(window)
            }
        }
    }

    /**
     找出主窗口。
     参数 app 是当前应用，visibleOnly 为 true 时只看正在显示的窗口。
     返回值是主窗口，没有就返回 nil。那些 30 像素高的辅助窗口不算。
     */
    private func mainWindow(in app: NSApplication, visibleOnly: Bool) -> NSWindow? {
        app.windows.first { window in
            guard window.canBecomeMain, window.frame.height > 100 else { return false }
            return visibleOnly ? window.isVisible : true
        }
    }

    /**
     把窗口取消最小化、移回屏幕内，并放到最前面。
     参数 window 是要显示的主窗口。
     */
    private func bringFront(_ window: NSWindow) {
        if window.isMiniaturized { window.deminiaturize(nil) }
        keepOnScreen(window)
        window.makeKeyAndOrderFront(nil)
    }

    /**
     窗口如果完全不在任何一块屏幕上，就移到主屏幕中间。
     参数 window 是要检查的窗口。
     注意：上次停在已经拔掉的显示器上时，不挪回来就会以为窗口没打开。
     */
    private func keepOnScreen(_ window: NSWindow) {
        let frame = window.frame
        let onScreen = NSScreen.screens.contains { $0.visibleFrame.intersects(frame) }
        guard !onScreen else { return }
        log.info("窗口不在当前屏幕上，移回主屏幕")
        window.center()
    }
}
