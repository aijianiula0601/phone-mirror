import AppKit
import Combine
import Foundation
import os

/** 会话走到哪一步了：还没连、正在找手机或重连、已经连上。 */
enum MirrorPhase {
    case idle
    case connecting
    case connected
    case recovering
}

/**
 Mac 这边的一条投屏会话。
 功能：按验证码找到手机，收画面，把鼠标键盘和文件发过去。网络中断时用手机签发的本次凭据恢复连接。
 注意：同时只连一台手机。connect 和 disconnect 只在主线程调用。
 */
final class MirrorSession: ObservableObject {
    /** 整个应用共用这一条会话，避免开出两个窗口时互相把连接掐掉。 */
    static let shared = MirrorSession()

    @Published var phase = MirrorPhase.idle
    @Published var status = ""
    /** 只在主线程交给画布，窗口重开时立即补上最新一帧，避免每帧刷新整页 SwiftUI。 */
    let frames = CurrentValueSubject<NSImage?, Never>(nil)
    @Published var canControl = true
    @Published private(set) var supportsLiveTouch = false
    @Published private(set) var receivingAudio = false
    @Published private(set) var audioMuted: Bool
    private static let muteKey = "mutePhoneAudio"
    /** 仅在主线程关联当前画面，未显示投屏窗口时不向扬声器送音。 */
    private var phoneAudio: PhoneAudio?
    private var mirrorVisible = false
    @Published var notice: String?
    /** 已经通过手机验证的连接码，最近一次使用的排在最前。 */
    @Published private(set) var recentCodes: [String]
    /** 手机持续上报的锁屏、受限或只读原因。收到正常状态后才清掉。 */
    @Published private(set) var displayMessage: String?

    /** 记住手机屏幕亮度用的名字，界面上的滑块和这里读的是同一个。存的是 0 到 100，负数表示不管，用手机自己的亮度。 */
    static let brightnessKey = "phoneBrightness"
    private static let historyKey = "successfulConnectionCodes"
    private let preferences: UserDefaults

    private let log = Logger(subsystem: "app.phonemirror.mac", category: "session")
    private let stateLock = NSLock()
    private var link: TcpLink?
    private var linkAuthenticated = false
    /** 由 stateLock 保护，写网络变慢时合并同一手势的中间消息，不堆积旧坐标。 */
    private var pendingMotion: TouchEvent?
    private var motionSerial = 0
    private var generation = 0
    private var noticeSerial = 0
    private var sendingFiles = false
    /** 鼠标键盘的操作排队在这里发，网络卡住时不会把界面也卡住。 */
    private let outbox = DispatchQueue(label: "app.phonemirror.mac.outbox", qos: .userInitiated)

    /** 从 preferences 读取本机的成功连接记录。旧版只保存输入框草稿，升级时保留原输入值。 */
    init(preferences: UserDefaults = .standard) {
        self.preferences = preferences
        audioMuted = preferences.bool(forKey: Self.muteKey)
        recentCodes = preferences.stringArray(forKey: Self.historyKey) ?? []
    }

    /** 记录投屏界面是否展示。参数 visible 为 false 时清空本地缓存，不改变手机上的授权和用户的静音选择。 */
    func setMirrorVisible(_ visible: Bool) {
        mirrorVisible = visible
        phoneAudio?.setMuted(audioMuted || !visible)
    }

    /** 切换本应用的静音状态，无参数和返回值。记住用户选择，重连后也不能突然出声。 */
    func toggleAudioMute() {
        audioMuted.toggle()
        preferences.set(audioMuted, forKey: Self.muteKey)
        phoneAudio?.setMuted(audioMuted || !mirrorVisible)
        log.info("Mac 本地投屏静音 \(self.audioMuted)")
    }

    /** 把本次通过手机验证的 code 移到首位。无返回值，只在主线程处理有效会话，不把连接码写进日志。 */
    private func rememberSuccessfulCode(_ code: String) {
        guard recentCodes.first != code else { return }
        recentCodes = [code] + recentCodes.filter { $0 != code }
        preferences.set(recentCodes, forKey: Self.historyKey)
    }

    /**
     按验证码连接。暂时找不到手机时退避重试，最多等 30 秒。
     参数 code 只要数字，manualHost 留空就自动找，填了就直接连那个 IP。
     */
    func connect(code: String, manualHost: String) {
        let digits = code.filter(\.isNumber)
        guard digits.count == 6 else {
            status = "验证码是 6 位数字"
            return
        }
        let host = manualHost.trimmingCharacters(in: .whitespacesAndNewlines)
        // 已经在找手机或已经连上时，不要再开一条连接，否则手机会把上一条当成断开
        guard phase == .idle else { return }
        let generation = restart()
        phase = .connecting
        status = host.isEmpty ? "正在找手机…" : "正在连接 \(host)…"
        log.info("------------- 开始连接 -------------")
        Thread.detachNewThread { [weak self] in
            self?.run(code: digits, manualHost: host, generation: generation)
        }
    }

    /** 主动断开，回到连接页等用户再次点连接。手机根据自己的重连时限决定是否继续等待。 */
    func disconnect() {
        let wasRecovering = phase == .recovering
        _ = restart(notifyPhone: phase == .connected || phase == .recovering)
        phase = .idle
        status = wasRecovering ? "已取消自动恢复。如果手机仍在等待原连接，可以在手机上停止并重新开始投屏。" : ""
        log.info("------------- 已断开 -------------")
    }

    /** 点击。x、y 是画面上的比例，左上角是 0。 */
    func tap(x: CGFloat, y: CGFloat) {
        send(type: Protocol.tap, payload: Protocol.floats(Float(x), Float(y)))
    }

    /**
     发送参数 event 描述的连续手势，无返回值。仅在手机明确支持且允许操作时调用。
     开始、结束、取消严格按序发送。网络拥塞时只保留最新绝对位置，滚轮则累加相对位移。
     */
    func sendTouch(_ event: TouchEvent) {
        guard supportsLiveTouch, phase == .connected, displayMessage == nil else { return }
        guard event.phase == .move || event.phase == .wheel else {
            send(type: Protocol.touch, payload: event.payload)
            return
        }
        stateLock.lock()
        defer { stateLock.unlock() }
        guard linkAuthenticated, let link else { return }
        if let previous = pendingMotion, previous.phase == event.phase {
            pendingMotion = event
            if event.phase == .wheel {
                pendingMotion?.target.y = min(0.24, max(-0.24, previous.target.y + event.target.y))
            }
            return
        }
        pendingMotion = event
        motionSerial += 1
        let serial = motionSerial
        outbox.async { [weak self] in
            guard let self else { return }
            // 不能让上次手势排队的任务取走下一次手势的中间坐标。
            let motion = self.stateLock.withLock { () -> TouchEvent? in
                guard self.motionSerial == serial, self.link === link else { return nil }
                defer { self.pendingMotion = nil }
                return self.pendingMotion
            }
            guard let motion, motion.phase != .wheel || motion.target.y != 0 else { return }
            link.send(type: Protocol.touch, payload: motion.payload)
        }
    }

    /** 滑动或长按。durationMs 是按住多久。 */
    func swipe(x1: CGFloat, y1: CGFloat, x2: CGFloat, y2: CGFloat, durationMs: UInt16) {
        let payload = Protocol.swipePayload(
            x1: Float(x1),
            y1: Float(y1),
            x2: Float(x2),
            y2: Float(y2),
            durationMs: durationMs
        )
        send(type: Protocol.swipe, payload: payload)
    }

    /**
     把一段文字发给手机当前的输入框。
     一条消息最多装 4000 字节，粘贴很长的文字时按 3000 字节一段拆开发。
     */
    func sendText(_ text: String) {
        var piece = ""
        var size = 0
        for character in text {
            let count = String(character).utf8.count
            if size + count > 3000 {
                sendPiece(piece)
                piece = ""
                size = 0
            }
            piece.append(character)
            size += count
        }
        sendPiece(piece)
    }

    /**
     键盘上不是文字的按键：退格、回车、方向键、全选、复制这些。
     参数 key 用 Protocol.keyXxx，modifiers 用 Protocol.modXxx。
     */
    func sendKey(_ key: UInt8, modifiers: UInt8) {
        send(type: Protocol.key, payload: Data([key, modifiers]))
    }

    /**
     把拖进来的文件发到手机，手机收完会自己打开分享让用户选发给谁。
     参数 urls 是 Mac 上的文件地址，文件夹会跳过。
     注意：一次只发一批，上一批没发完时再拖会提示等一下。
     */
    func sendFiles(_ urls: [URL]) {
        guard phase == .connected, displayMessage == nil else { return }
        stateLock.lock()
        let current = linkAuthenticated ? link : nil
        let generation = self.generation
        let busy = sendingFiles
        if current != nil && !busy { sendingFiles = true }
        stateLock.unlock()
        guard let current else { return }
        if busy {
            showNotice("上一批文件还在发，等它发完再拖", generation: generation)
            return
        }
        log.info("------------- 开始发文件，共 \(urls.count) 个 -------------")
        Thread.detachNewThread { [weak self] in
            guard let self else { return }
            self.transfer(urls, over: current, generation: generation)
            self.stateLock.lock()
            self.sendingFiles = false
            self.stateLock.unlock()
        }
    }

    /**
     把手机屏幕定在某个亮度，或者交还给手机自己管。
     参数 percent 是 0 到 100，0 是最暗。传 nil 表示恢复手机自己的亮度。
     注意：手机只是变暗，没有锁，Mac 上照样能操作。
     */
    func setBrightness(_ percent: Int?) {
        log.info("手机屏幕亮度 \(percent.map { "\($0)%" } ?? "交还给手机", privacy: .public)")
        send(type: Protocol.brightness, payload: Data([percent.map { UInt8(max(0, min(100, $0))) } ?? Protocol.brightnessAuto]))
    }

    /** 返回、主页、最近任务或锁屏。参数 button 用 Protocol.buttonXxx。 */
    func press(_ button: UInt8) {
        send(type: Protocol.button, payload: Data([button]))
    }

    deinit {
        link?.close()
    }

    /**
     在后台线程里把一批文件一个一个发出去，边发边在画面上显示进度。
     参数 urls 是文件地址，link 是发的时候用的连接，generation 是这一轮连接的代号。
     注意：中途读不下去也要告诉手机结束，手机发现字节数对不上会把这一批丢掉并提示重拖。
     */
    private func transfer(_ urls: [URL], over link: TcpLink, generation: Int) {
        // ------------ 先把能读的文件都打开，文件夹和读不了的跳过 ---------------
        var files: [(name: String, size: Int64, handle: FileHandle)] = []
        for url in urls {
            let values = try? url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey])
            guard values?.isRegularFile == true, let size = values?.fileSize, let handle = try? FileHandle(forReadingFrom: url) else {
                log.error("跳过发不了的项目 \(url.lastPathComponent, privacy: .public)")
                continue
            }
            files.append((url.lastPathComponent, Int64(size), handle))
        }
        defer { files.forEach { try? $0.handle.close() } }
        if files.isEmpty {
            showNotice("文件夹发不了，把里面的文件拖进来", generation: generation)
            return
        }
        // ------------ 一个一个发 ---------------
        for (index, file) in files.enumerated() {
            link.send(type: Protocol.fileBegin, payload: Protocol.fileBeginPayload(name: file.name, size: file.size))
            var sent: Int64 = 0
            var shown = -1
            while sent < file.size, link.isOpen {
                guard let chunk = try? file.handle.read(upToCount: 65536), !chunk.isEmpty else { break }
                link.send(type: Protocol.fileChunk, payload: chunk)
                sent += Int64(chunk.count)
                let percent = Int(sent * 100 / file.size)
                if percent != shown {
                    shown = percent
                    showNotice("正在把 \(file.name) 发到手机 \(percent)%", generation: generation)
                }
            }
            guard link.isOpen else {
                log.error("发文件时连接断了 \(file.name, privacy: .public)")
                return
            }
            let complete = sent == file.size
            let last = index == files.count - 1 || !complete
            link.send(type: Protocol.fileEnd, payload: Data([last ? 1 : 0]))
            log.info("------------- 文件发完 \(file.name, privacy: .public)，\(sent) 字节，完整 \(complete) -------------")
            if !complete { return }
        }
    }

    /** 发一小段文字。空的不发。 */
    private func sendPiece(_ piece: String) {
        guard let payload = Protocol.textPayload(piece) else { return }
        send(type: Protocol.text, payload: payload)
    }

    /**
     作废上一轮连接，清掉画面和提示。
     返回值是新一轮的代号，后台线程拿着它判断自己有没有过期。
     */
    private func restart(notifyPhone: Bool = false) -> Int {
        stateLock.lock()
        generation += 1
        let value = generation
        let old = link
        link = nil
        linkAuthenticated = false
        pendingMotion = nil
        stateLock.unlock()
        phoneAudio?.close()
        phoneAudio = nil
        receivingAudio = false
        old?.close(notifyPhone: notifyPhone)
        frames.send(nil)
        notice = nil
        displayMessage = nil
        supportsLiveTouch = false
        canControl = true
        return value
    }

    /**
     一轮连接的后台主循环：找手机、连上、收消息。
     首次等手机最多 30 秒。意外断线按退避间隔恢复同一会话，手机给出的 0 秒表示票据在本轮投屏内持续有效。
     参数 code 是验证码，manualHost 是手动地址，generation 是这一轮的代号。无返回值。
     注意：手机明确拒绝（比如验证码不对）时不再重试，回到输入页。
     */
    private func run(code: String, manualHost: String, generation: Int) {
        let clock = ContinuousClock()
        var deadline: ContinuousClock.Instant? = clock.now + .seconds(30)
        var recoverySeconds = 90
        var ticket: String?
        var lastEndpoint: PhoneEndpoint?
        var tryLastAddress = false
        var lastReason = "还没找到手机"
        var retryDelay = 1.0
        while isCurrent(generation) {
            if let deadline, clock.now >= deadline {
                let advice = ticket == nil ? "请确认手机已开始投屏、双方处于同一 Wi-Fi，然后再点连接。" : "自动恢复已超时。请查看手机上的投屏状态后重新连接。"
                finish("\(lastReason)。\(advice)", generation: generation)
                return
            }
            var authenticated = false
            let resuming = ticket != nil
            do {
                // ------------ 找到手机并连上 ---------------
                let endpoint: PhoneEndpoint
                if !manualHost.isEmpty {
                    endpoint = try Discovery.manual(manualHost)
                } else if tryLastAddress, let lastEndpoint {
                    endpoint = lastEndpoint
                    tryLastAddress = false
                } else {
                    tryLastAddress = ticket != nil && lastEndpoint != nil
                    endpoint = try Discovery.find(code: code)
                }
                guard isCurrent(generation) else { return }
                let link = try TcpLink.connect(host: endpoint.host, port: endpoint.port)
                guard adopt(link, generation: generation) else {
                    link.close()
                    return
                }
                // 投屏期间保持后台心跳按时执行；仍允许 Mac 按用户的设置休眠。
                let activity = ProcessInfo.processInfo.beginActivity(options: .userInitiatedAllowingIdleSystemSleep, reason: "保持手机投屏连接")
                defer { ProcessInfo.processInfo.endActivity(activity) }
                log.info("------------- TCP 已连接 \(endpoint.host, privacy: .public):\(endpoint.port)，恢复原会话 \(ticket != nil) -------------")
                if let ticket {
                    link.send(type: Protocol.resume, payload: Data("\(code)\n\(ticket)".utf8))
                } else {
                    // 换行声明支持两步握手；旧手机会去除末尾空白，仍按六位验证码验证。
                    link.send(type: Protocol.hello, payload: Data("\(code)\n".utf8))
                }
                let handshakeDeadline = min(deadline ?? (clock.now + .seconds(15)), clock.now + .seconds(15))
                try link.setReceiveTimeout(seconds: max(1, Int((handshakeDeadline - clock.now).components.seconds)))
                // 自动重连会复用 generation，每条 TCP 连接仍要单独清理在途画面。
                let decoder = FrameDecoder { [weak self] image in
                    guard let self, self.isCurrent(generation) else { return }
                    self.frames.send(NSImage(cgImage: image, size: .zero))
                }
                let audio = PhoneAudio(onReceiving: { [weak self, weak link] receiving in
                    self?.update(generation) {
                        guard let self, let link, self.stateLock.withLock({ self.link === link }) else { return }
                        self.receivingAudio = receiving
                    }
                }, onError: { [weak self, weak link] in
                    guard let self, let link, self.stateLock.withLock({ self.link === link }) else { return }
                    self.showNotice("无法播放手机声音，请检查 Mac 的声音输出设备", generation: generation)
                }, onNotification: { [weak self, weak link] in
                    guard let self, let link, link.isOpen, self.phase == .connected,
                          self.mirrorVisible, !self.audioMuted, self.displayMessage == nil,
                          self.stateLock.withLock({ self.link === link && self.linkAuthenticated }) else { return }
                    // 与视频声音共用投屏页的播放条件，其他窗口挡住画面时仍能听见提醒。
                    NSSound.beep()
                })
                defer {
                    audio.close()
                    decoder.reset(paused: true)
                }
                // ------------ 一直收消息，直到断开 ---------------
                while true {
                    if !authenticated, clock.now >= handshakeDeadline { throw LinkError.failed("手机未及时确认握手") }
                    let (type, payload) = try link.receive()
                    if type == Protocol.session {
                        let fields = String(decoding: payload, as: UTF8.self).split(separator: "\n")
                        guard let first = fields.first, UUID(uuidString: String(first)) != nil else {
                            throw LinkError.rejected("手机返回的会话凭据无效，请重新开始投屏")
                        }
                        let needsAcknowledgment = !resuming && ticket == nil
                        ticket = String(first)
                        lastEndpoint = endpoint
                        let seconds = fields.count == 2 ? Int(fields[1]) : nil
                        recoverySeconds = seconds.flatMap { (0...86_400).contains($0) ? $0 : nil } ?? 90
                        if needsAcknowledgment { link.send(type: Protocol.session) }
                    } else if type == Protocol.busy {
                        let reason = String(data: payload, encoding: .utf8) ?? "手机上已有一台电脑连接"
                        throw LinkError.failed(reason)
                    } else if type == Protocol.screen && !authenticated {
                        guard adopt(link, generation: generation, authenticated: true) else { return }
                        authenticated = true
                        lastEndpoint = endpoint
                        deadline = nil
                        try link.setReceiveTimeout(seconds: 60)
                        // 手机的握手阶段只接受确认包，认证完成后才启动定时心跳。
                        keepAlive(link)
                        log.info("------------- 已通过手机验证，开始接收画面 -------------")
                        update(generation) {
                            self.phoneAudio = audio
                            audio.setMuted(self.audioMuted || !self.mirrorVisible)
                            self.rememberSuccessfulCode(code)
                            self.phase = .connected
                            self.status = ""
                        }
                        if let saved = preferences.object(forKey: Self.brightnessKey) as? Double, saved >= 0 {
                            link.send(type: Protocol.brightness, payload: Data([UInt8(min(100, saved))]))
                        }
                    } else if authenticated || type == Protocol.error {
                        try handle(type: type, payload: payload, generation: generation, decoder: decoder, audio: audio)
                        if type == Protocol.control {
                            // 先更新控制状态，再显示升级提示，避免被刚恢复的控制权限清掉。
                            switch audio.negotiate(payload) {
                            case .confirm:
                                outbox.async { link.send(type: Protocol.audioSupport) }
                            case .updateRequired:
                                log.info("手机未声明仅共享播放声，跳过音频确认")
                                showNotice("为避免共享手机麦克风，已停用声音。请更新安卓版手镜后重连。", generation: generation)
                            case .ignore:
                                break
                            }
                        }
                    }
                }
            } catch LinkError.rejected(let message) {
                finish(message, generation: generation)
                return
            } catch {
                guard isCurrent(generation) else { return }
                lastReason = error.localizedDescription
                dropLink(generation)
                if authenticated && ticket == nil {
                    finish("\(lastReason)。手机端未提供自动恢复凭据，请重新连接。", generation: generation)
                    return
                }
                if ticket != nil && (authenticated || !resuming) {
                    deadline = recoverySeconds == 0 ? nil : clock.now + .seconds(recoverySeconds)
                    tryLastAddress = true
                    retryDelay = 1
                }
                let recovering = ticket != nil
                let progress = recovering ? "正在恢复原投屏连接" : "正在重新连接"
                let message = "\(lastReason)。\(progress)…"
                log.info("\(progress, privacy: .public)，原因 \(lastReason, privacy: .public)")
                update(generation) {
                    self.phase = recovering ? .recovering : .connecting
                    self.phoneAudio = nil
                    self.receivingAudio = false
                    self.supportsLiveTouch = false
                    self.frames.send(nil)
                    self.notice = nil
                    self.displayMessage = nil
                    self.status = message
                }
            }
            Thread.sleep(forTimeInterval: retryDelay)
            retryDelay = min(6, retryDelay * 2)
        }
    }

    /** 显示最终原因并结束本轮重试。参数 message 为手机回复或网络诊断，generation 只允许当前轮次更新界面。无返回值。 */
    private func finish(_ message: String, generation: Int) {
        log.info("------------- 连接已结束：\(message, privacy: .public) -------------")
        dropLink(generation)
        update(generation) {
            _ = self.restart()
            self.phase = .idle
            self.status = message
        }
    }

    /**
     处理手机消息，无返回值，收到拒绝消息时抛出 rejected。
     参数 type 和 payload 是消息类型和载荷，generation 标识本轮会话，decoder 和 audio 只服务当前连接。
     注意先在收包线程作废旧帧，再通知主线程清屏，避免排队中的旧帧重新出现。
     */
    private func handle(type: UInt8, payload: Data, generation: Int, decoder: FrameDecoder, audio: PhoneAudio) throws {
        switch type {
        case Protocol.audio:
            audio.receive(payload)
        case Protocol.notificationSound:
            audio.receiveNotification(payload)
        case Protocol.frame:
            decoder.submit(payload)
        case Protocol.screen:
            decoder.reset()
            update(generation) { self.frames.send(nil) }
        case Protocol.display:
            guard let mode = payload.first, mode <= 2 else {
                audio.setLive(false)
                return
            }
            audio.setLive(mode == 0)
            decoder.reset(paused: mode == 1)
            let reason = String(decoding: payload.dropFirst(), as: UTF8.self)
            let fallback = mode == 1 ? "手机已暂停共享画面" : "手机画面暂时只读"
            log.info("画面状态 \(mode)，原因 \(reason, privacy: .public)")
            update(generation) {
                self.frames.send(nil)
                self.displayMessage = mode == 0 ? nil : (reason.isEmpty ? fallback : reason)
            }
        case Protocol.control:
            let allowed = payload.first == 1
            let live = Protocol.supportsLiveTouch(payload)
            log.info("手机允许操作 \(allowed)，支持连续手势 \(live)")
            update(generation) {
                self.canControl = allowed
                self.supportsLiveTouch = live
                // 刚允许操作，之前那句“还不能点”的提示就不用留着了
                if allowed { self.notice = nil }
            }
        case Protocol.info:
            let text = String(data: payload, encoding: .utf8) ?? ""
            log.info("手机提示 \(text, privacy: .public)")
            showNotice(text, generation: generation)
        case Protocol.clipboard:
            // 在手机输入框里复制或剪切的文字，同步放进 Mac 的剪贴板
            guard let text = String(data: payload, encoding: .utf8), !text.isEmpty else { return }
            log.info("手机复制了 \(text.count) 个字，放进 Mac 剪贴板")
            update(generation) {
                NSPasteboard.general.clearContents()
                NSPasteboard.general.setString(text, forType: .string)
            }
            showNotice("已复制到 Mac 的剪贴板", generation: generation)
        case Protocol.error:
            throw LinkError.rejected(String(data: payload, encoding: .utf8) ?? "手机拒绝了连接")
        default:
            break
        }
    }

    /**
     在画面上方显示一句提示，5 秒后自己消失。哪个线程都可以调用。
     参数 text 是提示内容，空的就不显示。
     */
    private func showNotice(_ text: String, generation: Int) {
        guard !text.isEmpty else { return }
        update(generation) {
            self.noticeSerial += 1
            let serial = self.noticeSerial
            self.notice = text
            DispatchQueue.main.asyncAfter(deadline: .now() + 5) {
                // 5 秒内又来了新提示，就让新提示自己去清
                if self.noticeSerial == serial { self.notice = nil }
            }
        }
    }

    /**
     每 3 秒向参数 link 发送一次心跳。无返回值，连接一关就停止。
     验证通过后，两端都允许连续 60 秒收不到数据，画面暂时停更时仍靠心跳保持连接。
     */
    private func keepAlive(_ link: TcpLink) {
        DispatchQueue.global().asyncAfter(deadline: .now() + 3) { [weak self, weak link] in
            guard let self, let link, link.isOpen else { return }
            link.send(type: Protocol.ping)
            self.keepAlive(link)
        }
    }

    /** 把一条操作排队交给当前连接，按先后顺序发。没连上就不管。 */
    private func send(type: UInt8, payload: Data) {
        guard phase == .connected, displayMessage == nil else { return }
        stateLock.lock()
        // 松手包已包含最终位置，取消时也不应继续发送之前的移动。
        if type == Protocol.touch { pendingMotion = nil }
        let current = linkAuthenticated ? link : nil
        stateLock.unlock()
        outbox.async { current?.send(type: type, payload: payload) }
    }

    /** 这一轮是不是还没被新的连接或断开取代。 */
    private func isCurrent(_ value: Int) -> Bool {
        stateLock.lock()
        defer { stateLock.unlock() }
        return generation == value
    }

    /**
     登记参数 link 与轮次 generation。参数 authenticated 仅在手机确认握手后允许发送用户操作。
     返回 false 说明这一轮已经过期，调用方要自己把连接关掉。
     */
    private func adopt(_ link: TcpLink, generation: Int, authenticated: Bool = false) -> Bool {
        stateLock.lock()
        defer { stateLock.unlock() }
        guard self.generation == generation else { return false }
        self.link = link
        linkAuthenticated = authenticated
        return true
    }

    /** 这一轮的连接断了，关掉并清空，等下一次重连。过期的那一轮不动别人的连接。 */
    private func dropLink(_ generation: Int) {
        stateLock.lock()
        let current = self.generation == generation ? link : nil
        if current != nil {
            link = nil
            linkAuthenticated = false
            pendingMotion = nil
        }
        stateLock.unlock()
        current?.close()
    }

    /** 回到主线程改界面。这一轮已经过期就什么都不做，免得旧连接盖掉新状态。 */
    private func update(_ generation: Int, _ change: @escaping () -> Void) {
        DispatchQueue.main.async {
            if self.isCurrent(generation) { change() }
        }
    }
}
