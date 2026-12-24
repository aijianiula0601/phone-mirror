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
    private lazy var audio = PhoneAudio(queue: queue, output: output, onReceiving: { [weak self] in
        self?.changes.append($0)
    }, onError: { XCTFail("内存播放不应出错") })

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
