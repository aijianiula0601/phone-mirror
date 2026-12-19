import Darwin
import SwiftUI

/**
 手镜 Mac 应用入口。
 功能：打开一个深色窗口去连手机。忽略 SIGPIPE，避免手机突然断开时整个应用被系统杀掉。
 */
@main
struct PhoneMirrorApp: App {
    init() {
        signal(SIGPIPE, SIG_IGN)
    }

    var body: some Scene {
        WindowGroup {
            ContentView()
        }
        .windowStyle(.hiddenTitleBar)
        .defaultSize(width: 460, height: 880)
        .commands {
            CommandGroup(replacing: .newItem) {}
        }
    }
}
