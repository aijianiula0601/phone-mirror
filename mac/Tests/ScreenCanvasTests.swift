import AppKit
import XCTest
@testable import PhoneMirror

/**
 验证画布生成的手机手势。无构造参数，只给离屏视图传入内存中的事件。
 不创建窗口、不向系统发送事件，也不需要操作手机。
 */
final class ScreenCanvasTests: XCTestCase {
    /** 按参数 type、x、y 和 time 构造鼠标事件并返回。坐标以测试画布为准，创建失败时抛错。 */
    private func mouse(_ type: NSEvent.EventType, x: CGFloat, y: CGFloat = 50, time: TimeInterval) throws -> NSEvent {
        try XCTUnwrap(NSEvent.mouseEvent(with: type, location: NSPoint(x: x, y: y), modifierFlags: [], timestamp: time,
                                        windowNumber: 0, context: nil, eventNumber: 0, clickCount: 1, pressure: 1))
    }

    /** 验证点击、长按与拖动计时，以及切屏后松手不误点。无参数和返回值，事件创建失败时抛错。 */
    @MainActor func testMouseTimingAndScreenChange() throws {
        let view = ScreenCanvasView(frame: NSRect(x: 0, y: 0, width: 100, height: 100))
        view.image = NSImage(size: view.bounds.size)
        var taps = 0
        var durations: [UInt16] = []
        view.onTap = { _, _ in taps += 1 }
        view.onSwipe = { _, _, _, _, ms in durations.append(ms) }

        // 相同的拖动距离，按事件时间还原不同速度。
        for (x, held) in [(20, 0.04), (20, 0.5), (75, 0.01), (75, 0.12), (75, 0.6)] {
            view.mouseDown(with: try mouse(.leftMouseDown, x: 20, time: 1))
            view.mouseUp(with: try mouse(.leftMouseUp, x: CGFloat(x), time: 1 + held))
        }
        view.mouseDown(with: try mouse(.leftMouseDown, x: 20, time: 2))
        view.image = nil
        view.image = NSImage(size: view.bounds.size)
        view.mouseUp(with: try mouse(.leftMouseUp, x: 20, time: 2.1))
        XCTAssertEqual(taps, 1)
        XCTAssertEqual(durations, [650, 80, 120, 350])
    }

    /** 返回离屏滚动事件。delta 为滚动量，precise 使用点数，momentum 为系统惯性，millis 为事件时间。只调整内存数据。 */
    private func wheel(_ delta: Int32, precise: Bool = false, momentum: Bool = false, millis: UInt64? = nil) throws -> NSEvent {
        let event = try XCTUnwrap(CGEvent(scrollWheelEvent2Source: nil, units: precise ? .pixel : .line,
                                         wheelCount: 1, wheel1: delta, wheel2: 0, wheel3: 0))
        // CGEvent 与 AppKit 的纵轴方向相反，先求换算原点，避免依赖当前屏幕高度。
        event.location = .zero
        let top = try XCTUnwrap(NSEvent(cgEvent: event)).locationInWindow.y
        event.location = CGPoint(x: 25, y: top - 60)
        if momentum { event.setIntegerValueField(.scrollWheelEventMomentumPhase, value: 2) }
        if let millis { event.timestamp = millis * 1_000_000 }
        return try XCTUnwrap(NSEvent(cgEvent: event))
    }

    /** 检查悬停、静止按住、轻微抖动和松手均为箭头。无参数、无返回值，不调用系统设置光标的接口。 */
    @MainActor func testHandOnlyDuringDrag() throws {
        let view = ScreenCanvasView(frame: NSRect(x: 0, y: 0, width: 100, height: 100))
        view.image = NSImage(size: view.bounds.size)
        view.onTouch = { _ in }
        XCTAssertFalse(view.usesClosedHand)
        view.mouseDown(with: try mouse(.leftMouseDown, x: 20, time: 1))
        XCTAssertFalse(view.usesClosedHand)
        view.mouseDragged(with: try mouse(.leftMouseDragged, x: 22, time: 1.6))
        XCTAssertFalse(view.usesClosedHand)
        view.mouseDragged(with: try mouse(.leftMouseDragged, x: 35, time: 1.7))
        XCTAssertTrue(view.usesClosedHand)
        view.mouseUp(with: try mouse(.leftMouseUp, x: 35, time: 1.8))
        XCTAssertFalse(view.usesClosedHand)
    }

    /** 验证越过阈值立即发送，松手带最终位置，拖回起点不补发点击。无参数、无返回值，仅处理本地事件。 */
    @MainActor func testLiveDragSendsBeforeRelease() throws {
        let view = ScreenCanvasView(frame: NSRect(x: 0, y: 0, width: 100, height: 100))
        view.image = NSImage(size: view.bounds.size)
        var events: [TouchEvent] = []
        view.onTouch = { events.append($0) }
        view.onSwipe = { _, _, _, _, _ in XCTFail("不应重播单次滑动") }
        view.onTap = { _, _ in XCTFail("不应补发点击") }
        view.mouseDown(with: try mouse(.leftMouseDown, x: 20, time: 1))
        view.mouseDragged(with: try mouse(.leftMouseDragged, x: 24, time: 1.01))
        XCTAssertTrue(events.isEmpty)
        view.mouseDragged(with: try mouse(.leftMouseDragged, x: 30, y: 75, time: 1.02))
        XCTAssertEqual(events, [TouchEvent(phase: .begin, start: CGPoint(x: 0.2, y: 0.5), target: CGPoint(x: 0.3, y: 0.25))])
        view.mouseDragged(with: try mouse(.leftMouseDragged, x: 60, time: 1.03))
        view.mouseDragged(with: try mouse(.leftMouseDragged, x: 90, time: 1.04))
        XCTAssertEqual(events.map(\.phase), [.begin, .move])
        view.mouseUp(with: try mouse(.leftMouseUp, x: 20, time: 1.05))
        XCTAssertEqual(events.map(\.phase), [.begin, .move, .end])
        XCTAssertEqual(events.last?.target, CGPoint(x: 0.2, y: 0.5))
        XCTAssertNil(view.pendingMotion)
    }

    /** 验证系统合并掉全部拖动事件时仍走实时手势。无参数和返回值，禁止松手后回放滑动。 */
    @MainActor func testFastDragWithoutIntermediateEvents() throws {
        let view = ScreenCanvasView(frame: NSRect(x: 0, y: 0, width: 100, height: 100))
        view.image = NSImage(size: view.bounds.size)
        var events: [TouchEvent] = []
        view.onTouch = { events.append($0) }
        view.onSwipe = { _, _, _, _, _ in XCTFail("不应触发一次性滑动") }
        view.mouseDown(with: try mouse(.leftMouseDown, x: 20, time: 1))
        view.mouseUp(with: try mouse(.leftMouseUp, x: 80, time: 1.01))
        XCTAssertEqual(events.map(\.phase), [.begin, .end])
        XCTAssertEqual(events.first?.target, events.last?.target)
        XCTAssertNil(view.dragKeepAlive)
    }

    /** 验证停住后重发最新坐标，松开即停止保活。无参数和返回值，提前触发计时器避免测试等待五秒。 */
    @MainActor func testStationaryDragKeepsLatestPosition() throws {
        let view = ScreenCanvasView(frame: NSRect(x: 0, y: 0, width: 100, height: 100))
        view.image = NSImage(size: view.bounds.size)
        let received = expectation(description: "保活位置与最后一次移动相同")
        var events: [TouchEvent] = []
        view.onTouch = { event in
            events.append(event)
            if events.count == 3 { received.fulfill() }
        }
        view.mouseDown(with: try mouse(.leftMouseDown, x: 20, time: 1))
        view.mouseDragged(with: try mouse(.leftMouseDragged, x: 60, time: 1.01))
        view.mouseDragged(with: try mouse(.leftMouseDragged, x: 80, time: 1.03))
        try XCTUnwrap(view.dragKeepAlive).schedule(deadline: .now())
        wait(for: [received], timeout: 2)
        XCTAssertEqual(events.map(\.phase), [.begin, .move, .move])
        XCTAssertEqual(events.last?.target, CGPoint(x: 0.8, y: 0.5))
        view.mouseUp(with: try mouse(.leftMouseUp, x: 80, time: 20))
        XCTAssertEqual(events.last?.phase, .end)
        XCTAssertNil(view.dragKeepAlive)
    }

    /** 隐私遮挡、旋转和失焦都必须释放手势。无参数和返回值，模拟松手不能再发送消息。 */
    @MainActor func testInterruptedDragCancelsOnlyOnce() throws {
        let view = ScreenCanvasView(frame: NSRect(x: 0, y: 0, width: 100, height: 100))
        var phases: [TouchEvent.Phase] = []
        view.onTouch = { phases.append($0.phase) }
        view.onTap = { _, _ in XCTFail("切屏后不能点击") }
        for index in 0...2 {
            view.image = NSImage(size: view.bounds.size)
            view.mouseDown(with: try mouse(.leftMouseDown, x: 20, time: 1))
            view.mouseDragged(with: try mouse(.leftMouseDragged, x: 60, time: 1.1))
            switch index {
            case 0: view.image = nil
            case 1: view.image = NSImage(size: NSSize(width: 80, height: 100))
            default: _ = view.resignFirstResponder()
            }
            view.mouseUp(with: try mouse(.leftMouseUp, x: 20, time: 1.2))
            XCTAssertNil(view.dragKeepAlive)
            XCTAssertFalse(view.usesClosedHand)
        }
        XCTAssertEqual(phases, [.begin, .cancel, .begin, .cancel, .begin, .cancel])
    }

    /** 检查普通滚轮每格位移，触控板精确合并系统惯性且不再追加。无参数和返回值，等待真实合并回调。 */
    @MainActor func testLiveWheelCombinesDeltas() throws {
        let view = ScreenCanvasView(frame: NSRect(x: 0, y: 0, width: 100, height: 100))
        view.image = NSImage(size: view.bounds.size)
        let received = expectation(description: "合并滚动量")
        var events: [TouchEvent] = []
        view.onTouch = { event in
            events.append(event)
            if events.count == 2 { received.fulfill() }
        }
        view.scrollWheel(with: try wheel(-1))
        XCTAssertEqual(events, [TouchEvent(phase: .wheel, start: CGPoint(x: 0.25, y: 0.4), target: CGPoint(x: 0, y: -0.045))])
        XCTAssertNil(view.wheelTimer)
        view.scrollWheel(with: try wheel(1, precise: true))
        view.scrollWheel(with: try wheel(2, precise: true))
        view.scrollWheel(with: try wheel(5, precise: true, momentum: true))
        wait(for: [received], timeout: 2)
        XCTAssertEqual(events.last?.target, CGPoint(x: 0, y: 0.08))
        XCTAssertNil(view.wheelTimer)
        view.mouseDown(with: try mouse(.leftMouseDown, x: 20, time: 2))
        view.mouseUp(with: try mouse(.leftMouseUp, x: 20, time: 2.1))
        view.scrollWheel(with: try wheel(4, precise: true, momentum: true))
        XCTAssertEqual(events.map(\.phase), [.wheel, .wheel, .cancel])
        XCTAssertNil(view.pendingMotion)
    }

    /** 机械滚轮快速同向拨动才增加滑动，慢拨或换向不补位移。无参数、无返回值，直接推进模拟时钟。 */
    func testWheelInertiaDependsOnSpeedAndDirection() {
        var wheel = WheelMotion()
        XCTAssertFalse(wheel.record(0.045, at: 1))
        XCTAssertFalse(wheel.record(0.045, at: 1.2))
        XCTAssertNil(wheel.nextStep())
        XCTAssertTrue(wheel.record(0.045, at: 1.22))
        XCTAssertFalse(wheel.record(-0.045, at: 1.24))
        XCTAssertNil(wheel.nextStep())
        for index in 1...10 { XCTAssertTrue(wheel.record(-0.045, at: 1.24 + 0.02 * Double(index))) }
        var total: CGFloat = 0
        var previous: CGFloat = 1
        while let step = wheel.nextStep() {
            XCTAssertLessThan(step, 0)
            XCTAssertLessThanOrEqual(abs(step), previous)
            total += abs(step)
            previous = abs(step)
        }
        XCTAssertGreaterThan(total, 0.045)
        XCTAssertLessThanOrEqual(total, 0.090001)
    }

    /** 验证机械滚轮快速拨动后确实发送衰减位移，切屏时清除剩余计时任务。无参数和返回值，仅使用离屏事件。 */
    @MainActor func testWheelCoastStopsOnScreenChange() throws {
        let view = ScreenCanvasView(frame: NSRect(x: 0, y: 0, width: 100, height: 100))
        view.image = NSImage(size: view.bounds.size)
        let coast = expectation(description: "第三个事件为减速滚动")
        var events: [TouchEvent] = []
        view.onTouch = { event in
            events.append(event)
            if events.count == 3 { coast.fulfill() }
        }
        view.scrollWheel(with: try wheel(1, millis: 1000))
        view.scrollWheel(with: try wheel(1, millis: 1020))
        wait(for: [coast], timeout: 2)
        let delta = try XCTUnwrap(events.last?.target.y)
        XCTAssertGreaterThan(delta, 0)
        XCTAssertLessThan(delta, 0.045)
        view.image = nil
        XCTAssertEqual(events.last?.phase, .cancel)
        XCTAssertNil(view.wheelTimer)
        XCTAssertNil(view.pendingMotion)
    }

    /** 旧手机不认识连续消息，单格滚动应回退到同一落点的小幅滑动。无参数和返回值。 */
    @MainActor func testLegacyWheelUsesSmallSwipe() throws {
        let view = ScreenCanvasView(frame: NSRect(x: 0, y: 0, width: 100, height: 100))
        view.image = NSImage(size: view.bounds.size)
        var distances: [CGFloat] = []
        view.onSwipe = { x1, y1, x2, y2, _ in
            XCTAssertEqual(x1, 0.25)
            XCTAssertEqual(x2, x1)
            distances.append(y2 - y1)
        }
        view.scrollWheel(with: try wheel(-1))
        XCTAssertEqual(try XCTUnwrap(distances.first), -0.045, accuracy: 0.00001)
    }

    /** 核对旧手机、一位能力标志与大端负位移字节。无参数、无返回值，不使用实际网络。 */
    func testLiveTouchProtocol() {
        XCTAssertFalse(Protocol.supportsLiveTouch(Data([1])))
        XCTAssertFalse(Protocol.supportsLiveTouch(Data([0, 1])))
        XCTAssertFalse(Protocol.supportsLiveTouch(Data([1, 2])))
        XCTAssertTrue(Protocol.supportsLiveTouch(Data([1, 3])))
        XCTAssertEqual(Protocol.touch, 24)
        let event = TouchEvent(phase: .wheel, start: CGPoint(x: 0.5, y: 0.25), target: CGPoint(x: 0, y: -0.125))
        XCTAssertEqual(event.payload, Data([5, 0x3F, 0, 0, 0, 0x3E, 0x80, 0, 0, 0, 0, 0, 0, 0xBE, 0, 0, 0]))
    }
}
