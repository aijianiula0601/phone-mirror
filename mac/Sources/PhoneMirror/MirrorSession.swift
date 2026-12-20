import AppKit
import Foundation
import os

/** 会话走到哪一步了：还没连、正在找手机或重连、已经连上。 */
enum MirrorPhase {
    case idle
    case connecting
    case connected
}

/**
 Mac 这边的一条投屏会话。
 功能：按验证码找到手机，收画面，把鼠标键盘和拖进来的文件发过去。断了会自己重连，直到用户点断开。
 注意：同时只连一台手机。connect 和 disconnect 只在主线程调用。
 */
final class MirrorSession: ObservableObject {
    /** 整个应用共用这一条会话，避免开出两个窗口时互相把连接掐掉。 */
    static let shared = MirrorSession()

    @Published var phase = MirrorPhase.idle
    @Published var status = ""
    @Published var frame: NSImage?
    @Published var canControl = true
    @Published var notice: String?

    /** 记住手机屏幕亮度用的名字，界面上的滑块和这里读的是同一个。存的是 0 到 100，负数表示不管，用手机自己的亮度。 */
    static let brightnessKey = "phoneBrightness"

    private let log = Logger(subsystem: "app.phonemirror.mac", category: "session")
    private let stateLock = NSLock()
    private var link: TcpLink?
    private var generation = 0
    private var noticeSerial = 0
    private var sendingFiles = false
    /** 鼠标键盘的操作排队在这里发，网络卡住时不会把界面也卡住。 */
    private let outbox = DispatchQueue(label: "app.phonemirror.mac.outbox")

    /**
     按验证码连接，连不上或中途断了会每 2 秒重试一次。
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
        if phase == .connecting || phase == .connected { return }
        let generation = restart()
        phase = .connecting
        status = host.isEmpty ? "正在找手机…" : "正在连接 \(host)…"
        log.info("------------- 开始连接 -------------")
        Thread.detachNewThread { [weak self] in
            self?.run(code: digits, manualHost: host, generation: generation)
        }
    }

    /** 主动断开，也不再自动重连。手机上的投屏会跟着停，要再连必须先在手机上重新开始。 */
    func disconnect() {
        _ = restart()
        phase = .idle
        status = ""
        log.info("------------- 已断开 -------------")
    }

    /** 点击。x、y 是画面上的比例，左上角是 0。 */
    func tap(x: CGFloat, y: CGFloat) {
        send(type: Protocol.tap, payload: Protocol.floats(Float(x), Float(y)))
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
        stateLock.lock()
        let current = link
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
    private func restart() -> Int {
        stateLock.lock()
        generation += 1
        let value = generation
        let old = link
        link = nil
        stateLock.unlock()
        old?.close()
        frame = nil
        notice = nil
        canControl = true
        return value
    }

    /**
     一轮连接的后台主循环：找手机、连上、收消息。
     还没连上时可以重试，方便等手机开始投屏。一旦连上后再断开，就停下来，必须先在手机上重新开始投屏。
     参数 generation 是这一轮的代号。用户点了断开或重新连接，这个循环就自己退出。
     注意：手机明确拒绝（比如验证码不对）时不再重试，回到输入页。
     */
    private func run(code: String, manualHost: String, generation: Int) {
        var reachedPhone = false
        while isCurrent(generation) {
            do {
                // ------------ 找到手机并连上 ---------------
                let endpoint = manualHost.isEmpty ? try Discovery.find(code: code) : try Discovery.manual(manualHost)
                let link = try TcpLink.connect(host: endpoint.host, port: endpoint.port)
                guard adopt(link, generation: generation) else {
                    link.close()
                    return
                }
                log.info("------------- 已连到 \(endpoint.host, privacy: .public)，发送验证码 -------------")
                link.send(type: Protocol.hello, payload: Data(code.utf8))
                keepAlive(link)
                var brightnessSent = false
                // ------------ 一直收消息，直到断开 ---------------
                while true {
                    let (type, payload) = try link.receive()
                    if type == Protocol.screen {
                        reachedPhone = true
                        // 验证码通过后再补上次调过的亮度，避免握手还没完就改手机屏幕
                        if !brightnessSent {
                            brightnessSent = true
                            if let saved = UserDefaults.standard.object(forKey: Self.brightnessKey) as? Double, saved >= 0 {
                                link.send(type: Protocol.brightness, payload: Data([UInt8(min(100, saved))]))
                            }
                        }
                    }
                    try handle(type: type, payload: payload, generation: generation)
                }
            } catch LinkError.rejected(let message) {
                log.error("手机拒绝了连接 \(message, privacy: .public)")
                update(generation) {
                    _ = self.restart()
                    self.phase = .idle
                    self.status = message
                }
                return
            } catch {
                let reason = error.localizedDescription
                dropLink(generation)
                if reachedPhone {
                    log.error("连接中断 \(reason, privacy: .public)，等手机重新开始投屏")
                    update(generation) {
                        _ = self.restart()
                        self.phase = .idle
                        self.status = "连接已断开。请在手机上重新开始投屏，再点连接。"
                    }
                    return
                }
                log.error("还没连上 \(reason, privacy: .public)，2 秒后重试")
                update(generation) {
                    self.phase = .connecting
                    self.frame = nil
                    self.notice = nil
                    self.status = "\(reason)，正在重试…"
                }
            }
            Thread.sleep(forTimeInterval: 2)
        }
    }

    /**
     处理手机发来的一条消息。
     收到分辨率说明验证码通过了，这时才算连上。收到报错说明被拒绝，抛出 rejected。
     */
    private func handle(type: UInt8, payload: Data, generation: Int) throws {
        switch type {
        case Protocol.frame:
            guard let image = NSImage(data: payload) else { return }
            update(generation) { self.frame = image }
        case Protocol.screen:
            log.info("------------- 验证码通过，开始收画面 -------------")
            update(generation) {
                self.phase = .connected
                self.status = ""
            }
        case Protocol.control:
            let allowed = payload.first == 1
            log.info("手机是否允许操作 \(allowed)")
            update(generation) {
                self.canControl = allowed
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
     每 3 秒问候一次手机。
     手机 15 秒收不到东西会断开，Mac 15 秒收不到回答也会断开，靠这个保持连接。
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
        stateLock.lock()
        let current = link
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
     把新连上的连接登记为当前连接。
     返回 false 说明这一轮已经过期，调用方要自己把连接关掉。
     */
    private func adopt(_ link: TcpLink, generation: Int) -> Bool {
        stateLock.lock()
        defer { stateLock.unlock() }
        guard self.generation == generation else { return false }
        self.link = link
        return true
    }

    /** 这一轮的连接断了，关掉并清空，等下一次重连。过期的那一轮不动别人的连接。 */
    private func dropLink(_ generation: Int) {
        stateLock.lock()
        let current = self.generation == generation ? link : nil
        if current != nil { link = nil }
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
