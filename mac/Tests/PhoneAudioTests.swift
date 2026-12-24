import Foundation
import XCTest
@testable import PhoneMirror

/** 内存里的测试出口，无构造参数。只读取静音数据，不访问麦克风、扬声器或系统音量。 */
private final class MemoryOutput: PhoneAudioOutput {
    var onRouteChange: (() -> Void)?
    var render: ((UnsafeMutableBufferPointer<Float>) -> Bool)?
    var starts = 0
    var stops = 0

    /** 保留参数 render 用于按需读取，不连接设备，无返回值。 */
    func start(render: @escaping (UnsafeMutableBufferPointer<Float>) -> Bool) {
        self.render = render
        starts += 1
    }

    /** 释放回调，无参数和返回值。模拟设备已关闭。 */
    func stop() {
        render = nil
        stops += 1
    }

    /** 读取 20 毫秒到内存并核对全为静音。无参数，返回是否消费了有效数据。 */
    func pull() -> Bool {
        guard let render else { return false }
        var samples = [Float](repeating: 0, count: 480)
        let received = samples.withUnsafeMutableBufferPointer { render($0) }
        XCTAssertTrue(samples.allSatisfy { $0 == 0 })
        return received
    }
}

/** 每个测试独占音频队列、内存出口和收音端。测试不启动真实音频引擎。 */
final class PhoneAudioTests: XCTestCase {
    private let queue = DispatchQueue(label: "test.phonemirror.audio")
    private let output = MemoryOutput()
    private let playback = Data([1]) + Data(count: 960)
    private let microphone = Data([2]) + Data(count: 960)
    private var changes: [Bool] = []
    private var notifications = 0
    private var time = ContinuousClock.now
    private lazy var audio = PhoneAudio(queue: queue, output: output, onReceiving: { [weak self] in
        self?.changes.append($0)
    }, onError: { XCTFail("内存播放不应出错") }, onNotification: { [weak self] in
        XCTAssertTrue(Thread.isMainThread)
        self?.notifications += 1
    }, now: { [weak self] in self?.time ?? .now })

    /** 等候此前排队的提醒回调执行完，无参数和返回值。测试使用内存计数，始终不播放系统声音。 */
    private func drainNotifications() {
        let done = expectation(description: "提醒已处理")
        DispatchQueue.main.async { done.fulfill() }
        wait(for: [done], timeout: 2)
        queue.sync {}
    }

    /** 无参数和返回值。通知空包仅在已协商并收到播放声后生效，密集通知合并，损坏的包不占防抖时间。 */
    @MainActor
    func testNotificationRequiresPlaybackAndDebouncesBursts() {
        XCTAssertEqual(Protocol.encode(type: Protocol.notificationSound), Data([0, 0, 0, 1, 27]))
        audio.setLive(true)
        audio.setMuted(false)
        audio.receive(playback)
        audio.receiveNotification(Data())
        XCTAssertEqual(audio.negotiate(Data([1, 7])), .confirm)
        audio.receive(microphone)
        audio.receiveNotification(Data())
        audio.receive(playback)
        audio.receiveNotification(Data([1]))
        audio.setMuted(true)
        audio.receiveNotification(Data())
        audio.setMuted(false)
        drainNotifications()
        XCTAssertEqual(notifications, 0)
        for _ in 0..<10 { audio.receiveNotification(Data()) }
        drainNotifications()
        XCTAssertEqual(notifications, 1)
        time += .milliseconds(499)
        audio.receiveNotification(Data())
        drainNotifications()
        XCTAssertEqual(notifications, 1)
        time += .milliseconds(1)
        audio.receiveNotification(Data())
        drainNotifications()
        XCTAssertEqual(notifications, 2)
    }

    /** 无参数和返回值。静音、隐藏、暂停、停止共享、撤销能力和断线必须作废已排队及停播期间的提醒。 */
    @MainActor
    func testNotificationDoesNotReplayAfterInterruption() {
        let audio = self.audio
        XCTAssertEqual(audio.negotiate(Data([1, 7])), .confirm)
        audio.setLive(true)
        audio.setMuted(false)
        audio.receive(playback)
        let interruptions: [() -> Void] = [
            { audio.setMuted(true) },
            { audio.setLive(false) },
            { audio.receive(Data([1])) },
            { XCTAssertEqual(audio.negotiate(Data([1, 3])), .updateRequired) }
        ]
        for interrupt in interruptions {
            time += .seconds(1)
            audio.receiveNotification(Data())
            interrupt()
            // 主线程处理提醒前就恢复播放，检查收包时的旧提醒已作废。
            _ = audio.negotiate(Data([1, 7]))
            audio.setMuted(false)
            audio.setLive(true)
            audio.receive(playback)
            drainNotifications()
            XCTAssertEqual(notifications, 0)
        }

        // 即使一直允许共享，积压和断开后才到达主线程的提醒也不能出声。
        time += .seconds(1)
        audio.receiveNotification(Data())
        time += .seconds(1)
        drainNotifications()
        XCTAssertEqual(notifications, 0)
        audio.receiveNotification(Data())
        audio.close()
        audio.receiveNotification(Data())
        drainNotifications()
        XCTAssertEqual(notifications, 0)
    }

    /** 无音频能力时忽略，有音频但未承诺仅共享播放声时提示升级。无参数和返回值，旧手机绝不回确认包。 */
    func testRejectsOldAudioProtocol() {
        audio.setMuted(false)
        audio.setLive(true)
        for control in [Data(), Data([1]), Data([1, 1]), Data([1, 4]), Data([1, 5])] {
            XCTAssertEqual(audio.negotiate(control), .ignore)
            audio.receive(playback)
        }
        for control in [Data([0, 2]), Data([1, 3])] {
            XCTAssertEqual(audio.negotiate(control), .updateRequired)
            audio.receive(playback)
            audio.receive(microphone)
        }
        queue.sync {}
        XCTAssertTrue(changes.isEmpty)
        XCTAssertEqual(output.starts, 0)
    }

    /** 核对能力协商及空确认包。无参数、无返回值，缺少正常共享状态或数据损坏时拒收音频。 */
    func testHandshakeAndMalformedPackets() {
        XCTAssertEqual(Protocol.audio, 25)
        XCTAssertEqual(Protocol.encode(type: Protocol.audioSupport), Data([0, 0, 0, 1, 26]))
        audio.setMuted(false)
        XCTAssertEqual(audio.negotiate(Data([0, 6])), .confirm)
        XCTAssertEqual(audio.negotiate(Data([1, 7])), .ignore)
        audio.receive(playback)
        audio.setLive(true)
        for packet in [Data(), Data([3, 0, 0]), Data([1, 0]), Data([1]) + Data(count: 5000)] {
            audio.receive(packet)
        }
        queue.sync {}
        XCTAssertTrue(changes.isEmpty)
        XCTAssertEqual(output.starts, 0)
    }

    /** 已协商的连接仍拒收来源 2 的数据和停止指令。无参数和返回值，只有来源 1 可以启停播放。 */
    func testOnlyPlaybackPacketsCanStartOrStopAudio() {
        XCTAssertEqual(audio.negotiate(Data([1, 7])), .confirm)
        audio.setLive(true)
        audio.setMuted(false)
        audio.receive(microphone)
        audio.receive(microphone)
        queue.sync {}
        XCTAssertTrue(changes.isEmpty)
        XCTAssertEqual(output.starts, 0)
        audio.receive(playback)
        audio.receive(microphone)
        queue.sync {}
        XCTAssertEqual(output.starts, 1)
        XCTAssertFalse(output.pull())
        audio.receive(playback)
        audio.receive(Data([2]))
        queue.sync {}
        XCTAssertTrue(output.pull())
        XCTAssertEqual(output.stops, 0)
        audio.receive(Data([1]))
        queue.sync {}
        XCTAssertEqual(output.stops, 1)
        XCTAssertEqual(changes, [true, false])
    }

    /** 控制消息撤回仅播放声承诺后立即停播。无参数和返回值，迟到的数据和重新授权前的缓存均无效。 */
    func testCapabilityDowngradeClearsPlayback() {
        XCTAssertEqual(audio.negotiate(Data([1, 7])), .confirm)
        audio.setMuted(false)
        audio.setLive(true)
        audio.receive(playback)
        audio.receive(playback)
        queue.sync {}
        XCTAssertEqual(audio.negotiate(Data([1, 3])), .updateRequired)
        audio.receive(playback)
        queue.sync {}
        XCTAssertEqual(changes, [true, false])
        XCTAssertNil(output.render)
        XCTAssertEqual(audio.negotiate(Data([1, 7])), .confirm)
        audio.receive(playback)
        queue.sync {}
        XCTAssertFalse(output.pull())
    }

    /** 验证静音、隐私暂停和连接关闭时不会补播旧样本。无参数、无返回值，关闭后即使再协商也不能恢复。 */
    func testMutePrivacyAndDisconnectDiscardSamples() {
        XCTAssertEqual(audio.negotiate(Data([1, 7])), .confirm)
        audio.setLive(true)
        audio.setMuted(false)
        audio.receive(playback)
        audio.receive(playback)
        queue.sync {}
        audio.setMuted(true)
        audio.receive(playback)
        queue.sync {}
        output.onRouteChange?()
        queue.sync {}
        XCTAssertEqual(changes.last, true)
        XCTAssertNil(output.render)
        audio.setMuted(false)
        queue.sync {}
        XCTAssertFalse(output.pull())
        audio.receive(playback)
        audio.receive(playback)
        XCTAssertTrue(output.pull())
        audio.setLive(false)
        audio.receive(playback)
        queue.sync {}
        XCTAssertEqual(changes.last, false)
        XCTAssertNil(output.render)
        audio.setLive(true)
        audio.receive(playback)
        queue.sync {}
        XCTAssertFalse(output.pull())
        audio.close()
        audio.setLive(true)
        XCTAssertEqual(audio.negotiate(Data([1, 7])), .ignore)
        audio.receive(playback)
        queue.sync {}
        XCTAssertNil(output.render)
        XCTAssertEqual(changes.last, false)
    }

    /** 模拟后台积压，验证只保留最近 80 毫秒。无参数和返回值，整个过程只操作静音数组。 */
    func testBoundedAudioQueue() {
        var channel = AudioChannel()
        for _ in 0..<100 { channel.append(playback.dropFirst()) }
        XCTAssertEqual(channel.count, 1920)
        var samples = [Float](repeating: 0, count: 480)
        for _ in 0..<4 {
            XCTAssertTrue(samples.withUnsafeMutableBufferPointer { channel.read(into: $0) })
        }
        XCTAssertFalse(samples.withUnsafeMutableBufferPointer { channel.read(into: $0) })
        XCTAssertEqual(channel.count, 0)
    }
}
