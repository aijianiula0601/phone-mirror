import AppKit

/**
 让手机画面能接住从访达、桌面拖过来的文件。
 功能：文件拖到画面上方时盖一层提示，松手后把文件地址交给 onFiles 去发。
 注意：只认真实的文件。从别的应用里直接拖出来的图片不一定是文件，先存到桌面再拖。
 */
extension ScreenCanvasView {
    /** 文件拖进画面上方。还没有画面或者拖的不是文件就不接。返回值告诉系统这是一次复制。 */
    override func draggingEntered(_ sender: NSDraggingInfo) -> NSDragOperation {
        guard image != nil, !fileURLs(sender.draggingPasteboard).isEmpty else { return [] }
        dropping = true
        return .copy
    }

    /** 文件又拖出去了，收起提示。 */
    override func draggingExited(_ sender: NSDraggingInfo?) {
        dropping = false
    }

    /** 拖动结束，不管有没有松在画面上，都收起提示。 */
    override func draggingEnded(_ sender: NSDraggingInfo) {
        dropping = false
    }

    /** 在画面上松手了，把文件交出去发。返回 true 表示接住了。 */
    override func performDragOperation(_ sender: NSDraggingInfo) -> Bool {
        let files = fileURLs(sender.draggingPasteboard)
        if files.isEmpty { return false }
        onFiles?(files)
        return true
    }

    /** 从一块剪贴板里取出文件地址。拖动用的和复制粘贴用的都是剪贴板。没有文件返回空数组。 */
    func fileURLs(_ pasteboard: NSPasteboard) -> [URL] {
        let found = pasteboard.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true])
        return found as? [URL] ?? []
    }

    /** 文件拖在上方时，把画面压暗，中间写一句提示。参数 rect 是手机画面所在的矩形。 */
    func drawDropHint(_ rect: NSRect) {
        if !dropping { return }
        NSColor.black.withAlphaComponent(0.6).setFill()
        rect.fill()
        let hint = NSAttributedString(string: "松手，把文件发到手机", attributes: [
            .font: NSFont.systemFont(ofSize: 20, weight: .semibold),
            .foregroundColor: NSColor.white,
        ])
        let size = hint.size()
        hint.draw(at: NSPoint(x: rect.midX - size.width / 2, y: rect.midY - size.height / 2))
    }
}
