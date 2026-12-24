import AppKit

/**
 一次按下的起点。point 是画布位置，start 是手机比例坐标，time 来自事件单调时钟。
 target 在开始拖动后记录最新的绝对位置，拖回原点也不会把松手误判为点击。
 */
struct CanvasDrag {
    let point: CGPoint
    let start: CGPoint
    let time: TimeInterval
    var target: CGPoint?
    var active: Bool { target != nil }
}

/**
 记录这一轮滚动的来源和速度。trackpadAnchor 只允许已在画面内开始的触控板惯性继续传输。
 普通滚轮按两格间的时间估算速度，单格、慢滚或换向时不额外滑动。
 */
struct WheelMotion {
    var trackpadAnchor: CGPoint?
    var systemMomentum = false
    private var lastTime = -TimeInterval.infinity
    private var lastDelta: CGFloat = 0
    private var remaining: CGFloat = 0

    /** 参数 delta 是有符号屏高比例，time 为系统事件时间。返回是否需要在停拨后继续减速滚动。 */
    mutating func record(_ delta: CGFloat, at time: TimeInterval) -> Bool {
        let gap = time - lastTime
        defer {
            lastTime = time
            lastDelta = delta
        }
        guard gap >= 0, gap < 0.09, lastDelta * delta > 0 else {
            remaining = 0
            return false
        }
        // 连续快拨时才积累速度，尾程总长不超过屏幕高度的 9%。
        let speed = min(1, (0.09 - gap) / 0.075)
        remaining = min(0.09, max(-0.09, (remaining * 0.75 + delta * 0.85) * speed))
        return abs(remaining) >= 0.001
    }

    /** 取下一个减速步长，无参数。位移按比例衰减，最后不足几像素时收尾，结束后返回 nil。 */
    mutating func nextStep() -> CGFloat? {
        guard remaining != 0 else { return nil }
        let delta = abs(remaining) < 0.002 ? remaining : remaining * 0.5
        remaining -= delta
        return delta
    }
}

/** 在画布内处理鼠标和滚轮。所有状态只在主线程操作，旧手机继续使用一次性滑动。 */
extension ScreenCanvasView {
    /** 悬停、点按和静止长按都用默认箭头，跨过拖动阈值后才显示闭合抓手。 */
    var usesClosedHand: Bool { drag?.active == true }
    private var pointerCursor: NSCursor { usesClosedHand ? .closedHand : .arrow }

    /** 限定光标的范围。无参数、无返回值，画面外沿用系统光标。 */
    override func resetCursorRects() {
        super.resetCursorRects()
        guard let image else { return }
        addCursorRect(fittedRect(image.size), cursor: pointerCursor)
    }

    /** 使当前画布的光标立即跟上手势，无参数和返回值。只在本窗口内刷新，不改变窗口外的指针。 */
    private func refreshPointerCursor() {
        guard let window else { return }
        window.invalidateCursorRects(for: self)
        guard window.isKeyWindow, visibleRect.contains(convert(window.mouseLocationOutsideOfEventStream, from: nil)) else { return }
        pointerCursor.set()
    }

    /** 画布失焦后终止手势，无参数。返回系统是否允许焦点移走，避免在别的窗口松手时误点。 */
    override func resignFirstResponder() -> Bool {
        let resigned = super.resignFirstResponder()
        if resigned { cancelPointer() }
        return resigned
    }

    /** 参数 event 是鼠标按下事件，无返回值。保留原始坐标，在达到拖动阈值之前不触碰手机。 */
    override func mouseDown(with event: NSEvent) {
        window?.makeFirstResponder(self)
        cancelPointer()
        let point = convert(event.locationInWindow, from: nil)
        guard let image, fittedRect(image.size).contains(point), let start = normalized(point) else { return }
        drag = CanvasDrag(point: point, start: start, time: event.timestamp)
    }

    /** 参数 event 给出当前位置，无返回值。跨过 6 点防抖距离立即开始，后续只需更新最新位置。 */
    override func mouseDragged(with event: NSEvent) {
        guard let drag else { return }
        let point = convert(event.locationInWindow, from: nil)
        guard let target = normalized(point) else { return }
        if drag.active {
            self.drag?.target = target
            guard onTouch != nil else { return }
            dragKeepAlive?.schedule(deadline: .now() + 5, repeating: 5)
            queueMotion(TouchEvent(phase: .move, start: drag.start, target: target))
        } else if hypot(point.x - drag.point.x, point.y - drag.point.y) >= 6 {
            self.drag?.target = target
            refreshPointerCursor()
            guard let onTouch else { return }
            onTouch(TouchEvent(phase: .begin, start: drag.start, target: target))
            keepDragAlive()
        }
    }

    /**
     拖动停住后每 5 秒重发当前坐标，无参数和返回值。手机用它区分用户按住与连接卡死。
     手机只刷新超时，不重复滑动。抬起、切屏或失焦后必须取消计时。
     */
    private func keepDragAlive() {
        let timer = DispatchSource.makeTimerSource(queue: .main)
        timer.schedule(deadline: .now() + 5, repeating: 5)
        timer.setEventHandler { [weak self] in
            guard let drag = self?.drag, let target = drag.target else { return }
            self?.onTouch?(TouchEvent(phase: .move, start: drag.start, target: target))
        }
        dragKeepAlive = timer
        timer.activate()
    }

    /**
     根据参数 event 的最终落点结束手势，无返回值。结束包直接带最终坐标，不再重播一遍轨迹。
     没有进入连续拖动时，保留普通点击、长按及旧手机的单次滑动。
     */
    override func mouseUp(with event: NSEvent) {
        guard let drag else { return }
        self.drag = nil
        let point = convert(event.locationInWindow, from: nil)
        let start = drag.start
        let end = normalized(point) ?? start
        let held = event.timestamp - drag.time
        if drag.active {
            clearMotion()
            refreshPointerCursor()
            if let onTouch {
                onTouch(TouchEvent(phase: .end, start: start, target: end))
                return
            }
        }
        if hypot(point.x - drag.point.x, point.y - drag.point.y) < 6 {
            guard !drag.active else { return }
            if held > 0.45 {
                onSwipe?(start.x, start.y, start.x, start.y, 650)
            } else {
                onTap?(start.x, start.y)
            }
        } else if let onTouch {
            // 极快的拖动可能只收到按下和松开，仍按连续手势结束，避免松手后再播放一次滑动。
            onTouch(TouchEvent(phase: .begin, start: start, target: end))
            onTouch(TouchEvent(phase: .end, start: start, target: end))
        } else {
            let duration = UInt16(max(80, min(350, (held * 1000).rounded())))
            onSwipe?(start.x, start.y, end.x, end.y, duration)
        }
    }

    /** 右键 event 执行返回，无返回值。先取消尚未松开的手势。 */
    override func rightMouseDown(with event: NSEvent) {
        cancelPointer()
        window?.makeFirstResponder(self)
        onBack?()
    }

    /** 中键 event 执行主页，无返回值。先取消尚未松开的手势。 */
    override func otherMouseDown(with event: NSEvent) {
        cancelPointer()
        window?.makeFirstResponder(self)
        onHome?()
    }

    /**
     把参数 event 换算为手指向下的位移，无返回值。触控板使用系统提供的惯性，普通滚轮只在快拨时减速。
     手指重新接触触控板、点击、失焦或切屏会打断惯性，已取消的滚动不能在新画面上恢复。
     */
    override func scrollWheel(with event: NSEvent) {
        guard drag == nil, let image else { return }
        if event.phase.contains(.cancelled) || event.momentumPhase.contains(.cancelled) {
            cancelPointer()
            return
        }
        let rect = fittedRect(image.size)
        if !event.momentumPhase.isEmpty {
            guard let anchor = wheel.trackpadAnchor, rect.height > 1 else { return }
            wheel.systemMomentum = !event.momentumPhase.contains(.ended)
            if !wheel.systemMomentum { wheel.trackpadAnchor = nil }
            let delta = event.scrollingDeltaY / rect.height
            if delta.isFinite && delta != 0 {
                queueMotion(TouchEvent(phase: .wheel, start: anchor, target: CGPoint(x: 0, y: delta)))
            }
            return
        }
        // 新手势即使第一包位移为零，也要先停住上一轮惯性。
        if wheel.systemMomentum || event.phase.contains(.began) || event.phase.contains(.mayBegin) { cancelPointer() }
        let point = convert(event.locationInWindow, from: nil)
        guard rect.contains(point), var anchor = normalized(point) else { return }
        let delta = event.scrollingDeltaY * (event.hasPreciseScrollingDeltas ? 1 / rect.height : 0.045)
        guard delta.isFinite, delta != 0 else { return }
        anchor.y = max(0.3, min(0.7, anchor.y))
        // 连续拨轮时只替换本地减速任务，让手机沿用同一触点，不在两格之间强制抬手。
        wheelTimer?.cancel()
        wheelTimer = nil
        if event.hasPreciseScrollingDeltas {
            wheel = WheelMotion()
            if onTouch != nil { wheel.trackpadAnchor = anchor }
        } else {
            wheel.trackpadAnchor = nil
            if onTouch != nil, wheel.record(delta, at: event.timestamp) {
                scheduleWheelStep(at: anchor, delay: 52)
            }
        }
        queueMotion(TouchEvent(phase: .wheel, start: anchor, target: CGPoint(x: 0, y: delta)))
    }

    /** 参数 anchor 是滚轮落点，delay 是下一段前等待的毫秒数。无返回值，只挂一个可取消的任务。 */
    private func scheduleWheelStep(at anchor: CGPoint, delay: Int) {
        let timer = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.wheelTimer = nil
            guard let delta = self.wheel.nextStep() else { return }
            self.queueMotion(TouchEvent(phase: .wheel, start: anchor, target: CGPoint(x: 0, y: delta)))
            self.scheduleWheelStep(at: anchor, delay: 24)
        }
        wheelTimer = timer
        DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(delay), execute: timer)
    }

    /** 合并参数 event，无返回值。首包立即发送，绝对位置取最新，滚轮相对位移累加。 */
    private func queueMotion(_ event: TouchEvent) {
        let previous = pendingMotion
        pendingMotion = event
        if event.phase == .wheel, let previous {
            pendingMotion?.target.y += previous.target.y
        }
        if motionTimer == nil { flushMotion() }
    }

    /** 发送最新一批移动，无参数、无返回值。限制积压，旧手机等待上一段滑动结束再发下一段。 */
    private func flushMotion() {
        motionTimer = nil
        guard var event = pendingMotion else { return }
        pendingMotion = nil
        if event.phase == .wheel {
            let delta = event.target.y
            guard delta != 0 else { return }
            // 异常大或长时间积压的滚动不应在用户停手后继续翻页。
            event.target.y = max(-0.24, min(0.24, delta))
        }
        if let onTouch {
            onTouch(event)
        } else {
            // 旧手机没有续接手势，极小的滑动要留足距离，避免被系统判成点击。
            let delta = event.target.y
            let distance = min(0.16, max(0.025, abs(delta)))
            let start = event.start
            onSwipe?(start.x, start.y, start.x, start.y + (delta > 0 ? distance : -distance), 110)
        }
        let timer = DispatchWorkItem { [weak self] in self?.flushMotion() }
        motionTimer = timer
        DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(onTouch == nil ? 130 : 12), execute: timer)
    }

    /** 取消未发送的移动，无参数、无返回值。旧计时任务不能消费新手势的坐标。 */
    private func clearMotion() {
        dragKeepAlive?.cancel()
        dragKeepAlive = nil
        motionTimer?.cancel()
        motionTimer = nil
        pendingMotion = nil
    }

    /** 失焦、切屏或关闭窗口时调用，无参数和返回值。丢弃待发事件，通知手机释放正在接续的手势。 */
    func cancelPointer() {
        let wasDragging = drag?.active == true
        drag = nil
        if wasDragging || motionTimer != nil || wheelTimer != nil || wheel.systemMomentum {
            onTouch?(TouchEvent(phase: .cancel, start: .zero, target: .zero))
        }
        if wasDragging { refreshPointerCursor() }
        wheelTimer?.cancel()
        wheelTimer = nil
        wheel = WheelMotion()
        clearMotion()
    }

    /** 把参数 point 换算成左上角为原点的手机比例坐标。尚未显示时返回 nil，拖出画面时夹到边缘。 */
    private func normalized(_ point: CGPoint) -> CGPoint? {
        guard let image else { return nil }
        let rect = fittedRect(image.size)
        guard rect.width > 1, rect.height > 1 else { return nil }
        let x = min(1, max(0, (point.x - rect.minX) / rect.width))
        let y = min(1, max(0, 1 - (point.y - rect.minY) / rect.height))
        return CGPoint(x: x, y: y)
    }
}
