import AppKit

/**
 让手机画面能接 Mac 的输入法。
 功能：在画面上直接用 Mac 键盘打字，拼音输入法的候选框照常弹出，选定的字发给手机。
 注意：还在拼的拼音只显示在 Mac 这边，手机上要等选定了才出现。
 */
extension ScreenCanvasView: NSTextInputClient {
    /** 输入法选定了一段文字，或者直接敲了一个字符。发给手机当前的输入框。 */
    func insertText(_ string: Any, replacementRange: NSRange) {
        marked = ""
        // 方向键、功能键这类按键也会带一个看不见的字符过来，不能当文字发
        let text = plain(string).filter { character in
            character.unicodeScalars.allSatisfy { $0.value >= 32 && !(0xF700...0xF8FF).contains($0.value) }
        }
        if !text.isEmpty { onText?(text) }
    }

    /** 输入法正在拼，记下拼到哪了，画在画面底部。 */
    func setMarkedText(_ string: Any, selectedRange: NSRange, replacementRange: NSRange) {
        marked = plain(string)
    }

    /** 输入法放弃了正在拼的内容。 */
    func unmarkText() {
        marked = ""
    }

    func hasMarkedText() -> Bool {
        !marked.isEmpty
    }

    func markedRange() -> NSRange {
        marked.isEmpty ? NSRange(location: NSNotFound, length: 0) : NSRange(location: 0, length: marked.utf16.count)
    }

    /** 手机输入框里的内容 Mac 这边看不到，所以永远说光标在最前面、没有选中。 */
    func selectedRange() -> NSRange {
        NSRange(location: 0, length: 0)
    }

    func attributedSubstring(forProposedRange range: NSRange, actualRange: NSRangePointer?) -> NSAttributedString? {
        nil
    }

    func validAttributesForMarkedText() -> [NSAttributedString.Key] {
        []
    }

    /** 告诉输入法候选框该出现在哪：紧挨着画面底部那条拼音。返回值是屏幕坐标。 */
    func firstRect(forCharacterRange range: NSRange, actualRange: NSRangePointer?) -> NSRect {
        guard let window else { return .zero }
        return window.convertToScreen(convert(markedRect(), to: nil))
    }

    func characterIndex(for point: NSPoint) -> Int {
        0
    }

    /** 把正在拼的拼音画成画面底部的一个深色小条。没有在拼就不画。 */
    func drawMarked() {
        if marked.isEmpty { return }
        let rect = markedRect()
        NSColor.black.withAlphaComponent(0.8).setFill()
        NSBezierPath(roundedRect: rect, xRadius: 10, yRadius: 10).fill()
        markedString().draw(at: NSPoint(x: rect.minX + 12, y: rect.minY + 6))
    }

    /** 拼音小条在视图里的位置：画面底部居中，往上留一点空。 */
    private func markedRect() -> NSRect {
        let size = markedString().size()
        let screen = fittedRect(image?.size ?? .zero)
        return NSRect(x: screen.midX - size.width / 2 - 12, y: screen.minY + 28, width: size.width + 24, height: size.height + 12)
    }

    /** 带字体和颜色的拼音，用来量大小和画出来。 */
    private func markedString() -> NSAttributedString {
        NSAttributedString(string: marked, attributes: [
            .font: NSFont.systemFont(ofSize: 18, weight: .medium),
            .foregroundColor: NSColor.white,
        ])
    }

    /** 输入法给的文字有时是普通字符串，有时带格式，这里统一取出纯文字。 */
    private func plain(_ string: Any) -> String {
        (string as? NSAttributedString)?.string ?? (string as? String) ?? ""
    }
}
