import AppKit
import SwiftUI

/**
 连接码的单行编辑器。参数 code 绑定当前输入，onFocus、onHover 和 onClick 反馈焦点与指针操作，
 onCommand 处理下拉框和回车。保留系统的选区、复制粘贴和输入法编辑。
 */
struct ConnectionCodeEditor: NSViewRepresentable {
    @Binding var code: String
    let onFocus: (Bool) -> Void
    let onHover: (Bool) -> Void
    let onClick: () -> Void
    let onCommand: (Selector) -> Bool

    /** 创建原生编辑框并返回。参数 context 由 SwiftUI 提供，外层负责绘制边框。 */
    func makeNSView(context: Context) -> Field {
        let field = Field()
        field.delegate = field
        field.isBordered = false
        field.drawsBackground = false
        field.focusRingType = .none
        field.alignment = .center
        field.font = .monospacedDigitSystemFont(ofSize: 34, weight: .semibold)
        field.textColor = NSColor(Theme.text)
        field.placeholderString = "6 位验证码"
        field.setAccessibilityLabel("连接码")
        field.cell?.usesSingleLineMode = true
        field.addTrackingArea(NSTrackingArea(rect: .zero, options: [.inVisibleRect, .activeInKeyWindow, .mouseEnteredAndExited], owner: field))
        return field
    }

    /** 把绑定和回调交给 field。参数 context 由系统提供；正常输入时保留光标及未提交的组词。 */
    func updateNSView(_ field: Field, context: Context) {
        field.onEdit = { code = $0 }
        field.onFocus = onFocus
        field.onHover = onHover
        field.onClick = onClick
        field.onCommand = onCommand
        let editor = field.currentEditor() as? NSTextView
        guard editor?.hasMarkedText() != true, field.stringValue != code else { return }
        field.stringValue = code
        if let editor, editor.string != code {
            editor.string = code
            editor.setSelectedRange(NSRange(location: code.utf16.count, length: 0))
        }
    }

    /** 系统文本框及其编辑委托。点击时可展开历史，但悬停和展示历史都不占用键盘焦点。 */
    final class Field: NSTextField, NSTextFieldDelegate {
        var onEdit: ((String) -> Void)?
        var onFocus: ((Bool) -> Void)?
        var onHover: ((Bool) -> Void)?
        var onClick: (() -> Void)?
        var onCommand: ((Selector) -> Bool)?
        private var clickMonitor: Any?

        /** 原生跟踪区收到移入 event 时仅展示历史；无返回值，不改变编辑状态。 */
        override func mouseEntered(with event: NSEvent) {
            super.mouseEntered(with: event)
            onHover?(true)
        }

        /** 原生跟踪区收到移出 event 时通知外层，可继续移入紧邻的列表。无返回值。 */
        override func mouseExited(with event: NSEvent) {
            super.mouseExited(with: event)
            onHover?(false)
        }

        /** 从旧窗口移走时注销该窗口中的点击监听。参数 newWindow 是下一窗口，可能为空。 */
        override func viewWillMove(toWindow newWindow: NSWindow?) {
            if let clickMonitor { NSEvent.removeMonitor(clickMonitor) }
            clickMonitor = nil
            super.viewWillMove(toWindow: newWindow)
        }

        /** 编辑器首次装入窗口后获得窗口内焦点，不激活应用。无参数、无返回值。 */
        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            guard let window else { return }
            // 正在编辑时，点击会直接送给系统的 NSTextView。只观察本窗口此输入框内的点击，原事件照常传递。
            clickMonitor = NSEvent.addLocalMonitorForEvents(matching: .leftMouseDown) { [weak self] event in
                if let self, event.window === self.window, self.bounds.contains(self.convert(event.locationInWindow, from: nil)) {
                    self.onClick?()
                }
                return event
            }
            DispatchQueue.main.async { [weak self, weak window] in
                guard let self, let window, self.window === window else { return }
                window.makeFirstResponder(self)
            }
        }

        /** 参数 notification 表示开始编辑，通知外层绘制焦点。无返回值。 */
        func controlTextDidBeginEditing(_ notification: Notification) { onFocus?(true) }

        /** 参数 notification 表示离开编辑框，通知外层更新焦点。无返回值。 */
        func controlTextDidEndEditing(_ notification: Notification) { onFocus?(false) }

        /** 参数 notification 由系统发出。只提交六位以内的十进制数字；粘贴或全角输入后保持光标位置。 */
        func controlTextDidChange(_ notification: Notification) {
            guard let editor = currentEditor() as? NSTextView, !editor.hasMarkedText() else { return }
            let raw = editor.string
            let value = Self.digits(raw)
            if raw != value {
                let prefix = (raw as NSString).substring(to: editor.selectedRange().location)
                let caret = Self.digits(prefix).utf16.count
                editor.string = value
                editor.setSelectedRange(NSRange(location: caret, length: 0))
            }
            onEdit?(value)
        }

        /** 从输入 text 中返回最多六位 ASCII 数字，保留前导零并跳过空格。 */
        static func digits(_ text: String) -> String {
            text.unicodeScalars.lazy.filter { CharacterSet.decimalDigits.contains($0) }
                .compactMap { Character(String($0)).wholeNumberValue }.prefix(6).map(String.init).joined()
        }

        /** 从 control 的 textView 接收编辑命令，返回 true 表示已处理；普通编辑和组词交给系统。 */
        func control(_ control: NSControl, textView: NSTextView, doCommandBy commandSelector: Selector) -> Bool {
            !textView.hasMarkedText() && onCommand?(commandSelector) == true
        }
    }
}
