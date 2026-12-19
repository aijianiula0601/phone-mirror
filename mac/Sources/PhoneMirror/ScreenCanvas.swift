import AppKit
import SwiftUI

/**
 显示手机画面，并把鼠标键盘换成手机上的操作。
 功能：画面按比例居中，点在画面外面不算。左键点按，拖动滑动，按住不动是长按，右键返回。
 键盘直接打字，中文输入法也能用，打字的细节在 ScreenCanvasTyping.swift。
 全选、复制、粘贴这些快捷键和方向键会换成手机上的按键。文件拖进来的处理在 ScreenCanvasDrop.swift。
 注意：NSView 的原点在左下角，手机原点在左上角，这里把 Y 反过来。
 */
final class ScreenCanvasView: NSView {
    var image: NSImage? {
        didSet {
            needsDisplay = true
            fitWindow()
        }
    }
    var onTap: ((CGFloat, CGFloat) -> Void)?
    var onSwipe: ((CGFloat, CGFloat, CGFloat, CGFloat, UInt16) -> Void)?
    var onBack: (() -> Void)?
    var onHome: (() -> Void)?
    var onText: ((String) -> Void)?
    var onKey: ((UInt8, UInt8) -> Void)?
    var onFiles: (([URL]) -> Void)?

    private var downPoint: NSPoint?
    private var downNorm: (CGFloat, CGFloat)?
    private var downAt = Date()
    private var lastScroll = Date.distantPast
    private var fittedAspect: CGFloat = 0

    /** 输入法里还没选定的拼音。选定之后才发给手机，这里只负责显示。 */
    var marked = "" {
        didSet { needsDisplay = true }
    }

    /** 正有文件拖在画面上方还没松手。为 true 时画面上盖一层提示。 */
    var dropping = false {
        didSet { needsDisplay = true }
    }

    /**
     系统把按键解释成的编辑动作，对应到发给手机的按键。
     键是动作名（去掉末尾的冒号），值是要依次按的键，每一项是 Protocol.keyXxx 和 Protocol.modXxx。
     动作名后面带 AndModifySelection 的是边移动边选中，查表前会去掉这个后缀，再加上 modShift。
     */
    private static let keySteps: [String: [(UInt8, UInt8)]] = [
        "insertNewline": [(Protocol.keyEnter, 0)],
        "insertTab": [(Protocol.keyTab, 0)],
        "insertBacktab": [(Protocol.keyTab, Protocol.modShift)],
        "deleteBackward": [(Protocol.keyBackspace, 0)],
        "deleteForward": [(Protocol.keyDelete, 0)],
        "deleteWordBackward": [(Protocol.keyBackspace, Protocol.modWord)],
        "deleteWordForward": [(Protocol.keyDelete, Protocol.modWord)],
        // 删到行首、行尾：先选中那一段，再删掉
        "deleteToBeginningOfLine": [(Protocol.keyLineStart, Protocol.modShift), (Protocol.keyBackspace, 0)],
        "deleteToEndOfLine": [(Protocol.keyLineEnd, Protocol.modShift), (Protocol.keyBackspace, 0)],
        "moveLeft": [(Protocol.keyLeft, 0)],
        "moveRight": [(Protocol.keyRight, 0)],
        "moveUp": [(Protocol.keyUp, 0)],
        "moveDown": [(Protocol.keyDown, 0)],
        "moveBackward": [(Protocol.keyLeft, 0)],
        "moveForward": [(Protocol.keyRight, 0)],
        "moveWordLeft": [(Protocol.keyLeft, Protocol.modWord)],
        "moveWordRight": [(Protocol.keyRight, Protocol.modWord)],
        "moveWordBackward": [(Protocol.keyLeft, Protocol.modWord)],
        "moveWordForward": [(Protocol.keyRight, Protocol.modWord)],
        "moveToLeftEndOfLine": [(Protocol.keyLineStart, 0)],
        "moveToRightEndOfLine": [(Protocol.keyLineEnd, 0)],
        "moveToBeginningOfLine": [(Protocol.keyLineStart, 0)],
        "moveToEndOfLine": [(Protocol.keyLineEnd, 0)],
        "moveToBeginningOfParagraph": [(Protocol.keyLineStart, 0)],
        "moveToEndOfParagraph": [(Protocol.keyLineEnd, 0)],
        "moveToBeginningOfDocument": [(Protocol.keyTextStart, 0)],
        "moveToEndOfDocument": [(Protocol.keyTextEnd, 0)],
    ]

    override var acceptsFirstResponder: Bool { true }

    /** 一连上就让键盘对着手机画面，不用先点一下。同时登记好可以接收拖进来的文件。 */
    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        registerForDraggedTypes([.fileURL])
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.window?.makeFirstResponder(self)
        }
    }

    /** 只画手机画面本身，四个角切圆，周围透明，露出窗口的底色。正在拼的拼音画在画面底部。 */
    override func draw(_ dirtyRect: NSRect) {
        guard let image else { return }
        let rect = fittedRect(image.size)
        NSBezierPath(roundedRect: rect, xRadius: 18, yRadius: 18).addClip()
        NSGraphicsContext.current?.imageInterpolation = .high
        image.draw(in: rect, from: .zero, operation: .sourceOver, fraction: 1)
        drawMarked()
        drawDropHint(rect)
    }

    override func mouseDown(with event: NSEvent) {
        window?.makeFirstResponder(self)
        let point = convert(event.locationInWindow, from: nil)
        guard let norm = normalized(point), fittedRect(image?.size ?? .zero).contains(point) else { return }
        downPoint = point
        downNorm = norm
        downAt = Date()
    }

    override func mouseUp(with event: NSEvent) {
        let point = convert(event.locationInWindow, from: nil)
        guard let start = downNorm, let startPoint = downPoint else { return }
        downPoint = nil
        downNorm = nil
        let end = normalized(point) ?? start
        let moved = hypot(point.x - startPoint.x, point.y - startPoint.y)
        let held = Date().timeIntervalSince(downAt)
        if moved < 6 {
            if held > 0.45 {
                onSwipe?(start.0, start.1, start.0, start.1, 650)
            } else {
                onTap?(start.0, start.1)
            }
            return
        }
        let distance = hypot(end.0 - start.0, end.1 - start.1)
        let duration = UInt16(max(120, min(700, Int(distance * 900))))
        onSwipe?(start.0, start.1, end.0, end.1, duration)
    }

    override func rightMouseDown(with event: NSEvent) {
        window?.makeFirstResponder(self)
        onBack?()
    }

    override func otherMouseDown(with event: NSEvent) {
        window?.makeFirstResponder(self)
        onHome?()
    }

    /**
     滚轮滚动页面。
     往下滚是看下面的内容，对应手机上手指往上滑。180 毫秒内的连续滚动合成一次。
     */
    override func scrollWheel(with event: NSEvent) {
        guard image != nil else { return }
        if abs(event.scrollingDeltaY) < 0.5 { return }
        if Date().timeIntervalSince(lastScroll) < 0.18 { return }
        lastScroll = Date()
        let fingerMovesUp = event.scrollingDeltaY < 0
        let y1: CGFloat = fingerMovesUp ? 0.72 : 0.28
        let y2: CGFloat = fingerMovesUp ? 0.28 : 0.72
        onSwipe?(0.5, y1, 0.5, y2, 220)
    }

    /**
     Command 开头的快捷键：全选、复制、剪切、粘贴、撤销、重做。
     返回 true 表示这里处理了，系统不再往下找。
     注意：只有键盘对着手机画面时才接管，在底部输入框里打字时还是 Mac 自己的全选、复制。
     */
    override func performKeyEquivalent(with event: NSEvent) -> Bool {
        guard window?.firstResponder === self, event.type == .keyDown, let letter = event.charactersIgnoringModifiers?.lowercased() else {
            return super.performKeyEquivalent(with: event)
        }
        let flags = event.modifierFlags.intersection([.command, .shift, .option, .control])
        switch (flags, letter) {
        case (.command, "a"): onKey?(Protocol.keySelectAll, 0)
        case (.command, "c"): onKey?(Protocol.keyCopy, 0)
        case (.command, "x"): onKey?(Protocol.keyCut, 0)
        case (.command, "z"): onKey?(Protocol.keyUndo, 0)
        case ([.command, .shift], "z"): onKey?(Protocol.keyRedo, 0)
        case (.command, "v"): paste(nil)
        default: return super.performKeyEquivalent(with: event)
        }
        return true
    }

    /**
     键盘按键交给系统的输入法去解释。
     解释出来的文字走 insertText，退格、回车、方向键这些走 doCommand。
     */
    override func keyDown(with event: NSEvent) {
        let flags = event.modifierFlags
        // 上面没接管的 Command+字母 不是给手机的，不能当文字打出去。Command+方向键、Command+退格 照常解释
        if flags.contains(.command) && event.specialKey == nil { return }
        // Shift+回车 是换行，不触发发送。输入法正在拼的时候回车要留给输入法
        if flags.contains(.shift) && event.specialKey == .carriageReturn && marked.isEmpty {
            onText?("\n")
            return
        }
        interpretKeyEvents([event])
    }

    /**
     把 Mac 剪贴板里的东西发到手机。菜单里的粘贴和 Command+V 都走这里。
     剪贴板里是在访达里复制的文件就发文件，是文字就打进手机的输入框。
     */
    @objc func paste(_ sender: Any?) {
        let files = fileURLs(NSPasteboard.general)
        if !files.isEmpty {
            onFiles?(files)
        } else if let text = NSPasteboard.general.string(forType: .string), !text.isEmpty {
            onText?(text)
        }
    }

    /**
     不是文字的按键。
     Esc 是返回，Option+回车 是换行，翻页键是滑一大段，其他的查 keySteps 换成手机上的按键，查不到就忽略。
     */
    override func doCommand(by selector: Selector) {
        var name = String(NSStringFromSelector(selector).dropLast())
        switch name {
        case "cancelOperation":
            onBack?()
        case "insertNewlineIgnoringFieldEditor", "insertLineBreak":
            onText?("\n")
        case "scrollPageUp", "pageUp":
            onSwipe?(0.5, 0.25, 0.5, 0.8, 220)
        case "scrollPageDown", "pageDown":
            onSwipe?(0.5, 0.8, 0.5, 0.25, 220)
        default:
            let selecting = name.hasSuffix("AndModifySelection")
            if selecting { name.removeLast("AndModifySelection".count) }
            for step in Self.keySteps[name] ?? [] {
                onKey?(step.0, selecting ? step.1 | Protocol.modShift : step.1)
            }
        }
    }

    /**
     手机画面的形状变了（横竖屏切换、折叠、展开）就把窗口调成刚好包住画面。
     画面高度保持不变，只改宽度，屏幕放不下时整体缩小。形状没变时不动用户自己拉的窗口大小。
     */
    private func fitWindow() {
        guard let image, let window, let screen = window.screen, image.size.height > 0, bounds.height > 0 else { return }
        let aspect = image.size.width / image.size.height
        if abs(aspect - fittedAspect) < 0.02 { return }
        fittedAspect = aspect
        // 窗口里除了画面以外的部分：标题栏、按钮、边距
        let chromeWidth = window.frame.width - bounds.width
        let chromeHeight = window.frame.height - bounds.height
        let visible = screen.visibleFrame
        let scale = min(1, (visible.width - chromeWidth) / (bounds.height * aspect), (visible.height - chromeHeight) / bounds.height)
        var frame = window.frame
        frame.size = NSSize(width: bounds.height * aspect * scale + chromeWidth, height: bounds.height * scale + chromeHeight)
        // 左上角尽量不动，但不能跑到屏幕外面
        frame.origin.x = max(visible.minX, min(frame.origin.x, visible.maxX - frame.width))
        frame.origin.y = max(visible.minY, window.frame.maxY - frame.height)
        window.setFrame(frame, display: true, animate: true)
    }

    /** 画面在视图里真实画出来的矩形，上下或左右会留空。 */
    func fittedRect(_ imageSize: NSSize) -> NSRect {
        guard imageSize.width > 0, imageSize.height > 0 else { return bounds }
        let scale = min(bounds.width / imageSize.width, bounds.height / imageSize.height)
        let width = imageSize.width * scale
        let height = imageSize.height * scale
        return NSRect(x: bounds.midX - width / 2, y: bounds.midY - height / 2, width: width, height: height)
    }

    /**
     把视图坐标换成 0 到 1。
     点在画面外时会夹到边缘，这样从画面里拖出去仍然算一次滑动。
     还没有画面时返回 nil。
     */
    private func normalized(_ point: NSPoint) -> (CGFloat, CGFloat)? {
        guard let image else { return nil }
        let rect = fittedRect(image.size)
        if rect.width <= 1 || rect.height <= 1 { return nil }
        let x = min(1, max(0, (point.x - rect.minX) / rect.width))
        let y = min(1, max(0, 1 - (point.y - rect.minY) / rect.height))
        return (x, y)
    }
}

/**
 SwiftUI 包装。回调每次刷新都重新装上，避免点下去还是旧的会话。
 */
struct ScreenCanvas: NSViewRepresentable {
    var image: NSImage?
    var onTap: (CGFloat, CGFloat) -> Void
    var onSwipe: (CGFloat, CGFloat, CGFloat, CGFloat, UInt16) -> Void
    var onBack: () -> Void
    var onHome: () -> Void
    var onText: (String) -> Void
    var onKey: (UInt8, UInt8) -> Void
    var onFiles: ([URL]) -> Void

    func makeNSView(context: Context) -> ScreenCanvasView {
        let view = ScreenCanvasView()
        apply(view)
        return view
    }

    func updateNSView(_ view: ScreenCanvasView, context: Context) {
        apply(view)
        view.image = image
    }

    /** 把当前回调装到视图上。参数 view 是正在显示画面的那个 NSView。 */
    private func apply(_ view: ScreenCanvasView) {
        view.onTap = onTap
        view.onSwipe = onSwipe
        view.onBack = onBack
        view.onHome = onHome
        view.onText = onText
        view.onKey = onKey
        view.onFiles = onFiles
    }
}
