import Foundation
import os

/**
 单路手机音频的环形缓冲。无构造参数，容量固定为 80 毫秒。
 只在同一把锁内访问，慢设备始终保留最新采样，停播后旧数据不可再读。
 */
struct AudioChannel {
    static let sampleRate = 24_000
    static let capacity = sampleRate * 80 / 1000
    private var samples = [Float](repeating: 0, count: capacity)
    private var head = 0
    private(set) var count = 0
    private var primed = false

    /** 参数 pcm 是去掉来源字节的 PCM16LE，调用方已检查长度。无返回值，字节起点可能未对齐。 */
    mutating func append(_ pcm: Data) {
        pcm.withUnsafeBytes { bytes in
            for offset in stride(from: 0, to: bytes.count, by: 2) {
                let value = Int16(littleEndian: bytes.loadUnaligned(fromByteOffset: offset, as: Int16.self))
                samples[(head + count) % Self.capacity] = Float(value) / 32768
                if count == Self.capacity {
                    head = (head + 1) % Self.capacity
                } else {
                    count += 1
                }
            }
        }
    }

    /** 将采样写入已清零的 output，返回是否写入了采样。首次播放或断流后先攒约两包，吸收网络抖动。 */
    mutating func read(into output: UnsafeMutableBufferPointer<Float>) -> Bool {
        guard primed || count >= Self.sampleRate * 40 / 1000 else { return false }
        let frames = min(count, output.count)
        for index in 0..<frames {
            output[index] = samples[(head + index) % Self.capacity]
        }
        head = (head + frames) % Self.capacity
        count -= frames
        primed = frames == output.count
        return frames > 0
    }

    /** 立即作废队列中的全部采样，无参数和返回值。恢复时只消费新的网络数据。 */
    mutating func clear() {
        count = 0
        primed = false
    }
}

/**
 每条 TCP 连接独立接收手机播放声。只有能力协商完成、手机可共享、Mac 允许播放时才输出。
 收包只写固定容量缓冲。声卡启停放在独立串行队列，实时回调拿不到锁时直接输出静音。
 */
final class PhoneAudio {
    /** 控制消息的处理结果。旧手机可能同时采集麦克风，只提示升级，不回复音频确认。 */
    enum Negotiation {
        case confirm, updateRequired, ignore
    }

    /** 由 lock 保护的共享状态。关闭具有终止语义，旧连接的迟到消息不能重新启动播放。 */
    private struct State {
        var supported = false
        var live = false
        var closed = false
        var muted = true
        var receiving = false
        var playback = AudioChannel()
        var playbackGeneration = 0
        var lastNotification: ContinuousClock.Instant?
        var audible: Bool { receiving && !muted }
    }

    private let lock = OSAllocatedUnfairLock(initialState: State())
    private let queue: DispatchQueue
    private let output: PhoneAudioOutput
    private let onReceiving: (Bool) -> Void
    private let onError: () -> Void
    private let onNotification: @MainActor () -> Void
    private let now: () -> ContinuousClock.Instant
    private static let notificationInterval = Duration.milliseconds(500)
    private let log = Logger(subsystem: "app.phonemirror.mac", category: "audio")

    /**
     创建默认静音的收音端。queue 串行管理 output，onReceiving 只在开始或停止收音时触发，onError 通知输出异常。
     onNotification 在主线程执行一次本机提醒，now 提供单调时间，测试时可替换。构造本身不打开设备。
     */
    init(queue: DispatchQueue = DispatchQueue(label: "app.phonemirror.mac.audio", qos: .userInitiated),
         output: PhoneAudioOutput = SpeakerOutput(), onReceiving: @escaping (Bool) -> Void,
         onError: @escaping () -> Void, onNotification: @escaping @MainActor () -> Void,
         now: @escaping () -> ContinuousClock.Instant = { .now }) {
        self.queue = queue
        self.output = output
        self.onReceiving = onReceiving
        self.onError = onError
        self.onNotification = onNotification
        self.now = now
        output.onRouteChange = { [weak self] in
            // 系统可能正在重配耳机或扬声器，跳出通知线程后重新核对当前播放权限。
            queue.async { [weak self] in self?.refreshOutput() }
        }
    }

    /** 从控制消息 payload 检查两项能力，返回确认、提醒升级或忽略。缺少任一能力都要立刻停播。 */
    func negotiate(_ payload: Data) -> Negotiation {
        var reply = Negotiation.ignore
        change { state in
            let flags = payload.dropFirst().first ?? 0
            let hasAudio = flags & Protocol.audioFlag != 0
            let playbackOnly = flags & Protocol.playbackOnlyFlag != 0
            if hasAudio && !playbackOnly {
                reply = .updateRequired
            } else if hasAudio && !state.supported {
                reply = .confirm
            }
            state.supported = hasAudio && playbackOnly
        }
        return reply
    }

    /** 参数 live 表示手机当前允许共享，暂停、只读时立即清空缓存。无返回值。 */
    func setLive(_ live: Bool) {
        change { $0.live = live }
    }

    /** 参数 muted 只控制本地播放。静音期间保留静音按钮，丢弃采样，不影响手机授权和系统音量。 */
    func setMuted(_ muted: Bool) {
        change { $0.muted = muted }
    }

    /** 结束当前连接，无参数或返回值。可重复调用，停止后不会再接受该连接的音频。 */
    func close() {
        change { $0.closed = true }
    }

    /** 参数 payload 是类型 25 的载荷，无返回值。只收来源 1，其他来源的采样和停止包一律忽略。 */
    func receive(_ payload: Data) {
        guard payload.first == Protocol.playbackSource,
              payload.count % 2 == 1, payload.count <= AudioChannel.capacity * 2 + 1 else { return }
        change { state in
            guard state.supported, state.live else { return }
            state.receiving = payload.count > 1
            if state.audible { state.playback.append(payload.dropFirst()) }
        }
    }

    /**
     处理手机通知事件，无返回值。payload 必须为空，且当前已协商、正在接收播放声、允许本地播放。
     同一时间段内的多条通知只提醒一次。主线程排队过久或播放中途停止过，都丢弃旧提醒。
     */
    func receiveNotification(_ payload: Data) {
        guard payload.isEmpty else { return }
        let received = now()
        let generation = lock.withLock { state -> Int? in
            guard state.audible else { return nil }
            if let last = state.lastNotification, received - last < Self.notificationInterval { return nil }
            state.lastNotification = received
            return state.playbackGeneration
        }
        guard let generation else { return }
        DispatchQueue.main.async { [weak self] in
            guard let self, self.now() - received < Self.notificationInterval,
                  self.lock.withLock({ $0.audible && $0.playbackGeneration == generation }) else { return }
            self.onNotification()
        }
    }

    /**
     通过参数 edit 原子更新权限、接收状态和音频缓冲，无返回值。
     只在状态变化时安排设备操作，避免每秒上百个收包事件挤占界面和音频线程。
     */
    private func change(_ edit: (inout State) -> Void) {
        lock.withLockUnchecked { state in
            guard !state.closed else { return }
            let wasReceiving = state.receiving
            let wasAudible = state.audible
            edit(&state)
            if state.closed || !state.live || !state.supported { state.receiving = false }
            if !state.audible { state.playback.clear() }
            if wasReceiving != state.receiving {
                let receiving = state.receiving
                queue.async { self.onReceiving(receiving) }
            }
            if wasAudible != state.audible {
                // 暂停后即便立刻恢复，上一段播放的待处理提醒也不能重新生效。
                state.playbackGeneration += 1
                queue.async { self.refreshOutput() }
            }
        }
    }

    /** 只在音频队列更新声卡，无参数和返回值。后台等待设备期间若授权改变，回调也读不到失效的样本。 */
    private func refreshOutput() {
        guard lock.withLock({ $0.audible }) else {
            output.stop()
            log.info("------------- 已停止播放手机音频 -------------")
            return
        }
        do {
            try output.start { [lock] buffer in
                // ------------ 实时线程不等待网络，不申请新缓冲 ---------------
                buffer.update(repeating: 0)
                return lock.withLockIfAvailableUnchecked { state in
                    guard state.audible else { return false }
                    return state.playback.read(into: buffer)
                } ?? false
            }
            log.info("------------- 开始播放手机音频 -------------")
        } catch {
            output.stop()
            log.error("手机音频播放失败，保留投屏连接，原因 \(error.localizedDescription, privacy: .public)")
            onError()
        }
    }
}
