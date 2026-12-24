import Foundation
import ImageIO
import os

/**
 一条 TCP 连接使用一个解码器，收包线程只替换待解码的 JPEG。
 解码和主线程绘制各留一帧，任何一步变慢都不会让画面越积越多。
 所有跨线程状态由 lock 保护，耗时的解码和界面回调均在锁外执行。
 */
final class FrameDecoder {
    private let queue: DispatchQueue
    private let lock = NSLock()
    private let log = Logger(subsystem: "app.phonemirror.mac", category: "decoder")
    private let present: (CGImage) -> Void
    private var epoch = 0
    private var paused = false
    private var decoding = false
    private var pending: Data?
    private var ready: CGImage?

    /** 创建解码器。参数 queue 是后台串行队列，present 在主线程接收已解码的图片，调用方应核对当前会话。 */
    init(queue: DispatchQueue = DispatchQueue(label: "app.phonemirror.mac.decode", qos: .userInitiated), present: @escaping (CGImage) -> Void) {
        self.queue = queue
        self.present = present
    }

    /** 收到一帧 JPEG 后立即返回。参数 jpeg 只保留最新一份，暂停共享期间直接忽略。 */
    func submit(_ jpeg: Data) {
        lock.lock()
        defer { lock.unlock() }
        guard !paused else { return }
        pending = jpeg
        guard !decoding else { return }
        decoding = true
        queue.async { self.drain() }
    }

    /**
     切屏、隐私变化或断线时清空两处缓存，无返回值。
     参数 paused 为 nil 时保留原共享权限，屏幕旋转不能解除隐私遮挡。
     */
    func reset(paused: Bool? = nil) {
        lock.lock()
        defer { lock.unlock() }
        epoch += 1
        if let paused { self.paused = paused }
        pending = nil
        ready = nil
    }

    /** 只在解码队列执行，无参数和返回值。等不到新帧就退出，下一帧到达时重新启动。 */
    private func drain() {
        while true {
            lock.lock()
            guard let jpeg = pending else {
                decoding = false
                lock.unlock()
                return
            }
            pending = nil
            let version = epoch
            lock.unlock()

            // ------------ 在后台解压像素，避免画布刷新时再解码 ---------------
            guard let image = autoreleasepool(invoking: { decode(jpeg) }) else {
                log.error("跳过无法解码的画面，长度 \(jpeg.count) 字节")
                continue
            }
            lock.lock()
            if version == epoch {
                // 只有空槽变为非空时才通知主线程，排队期间到达的新帧直接覆盖。
                if ready == nil {
                    DispatchQueue.main.async { self.display(version) }
                }
                ready = image
            }
            lock.unlock()
        }
    }

    /** 参数 jpeg 是单张手机截图，返回已解码的图像，格式损坏时返回 nil。 */
    private func decode(_ jpeg: Data) -> CGImage? {
        guard let source = CGImageSourceCreateWithData(jpeg as CFData, nil) else { return nil }
        let options = [kCGImageSourceShouldCache: true, kCGImageSourceShouldCacheImmediately: true] as CFDictionary
        return CGImageSourceCreateImageAtIndex(source, 0, options)
    }

    /** 在主线程取走最新画面，无返回值。参数 version 已失效时不能取走新一轮的图像。 */
    private func display(_ version: Int) {
        lock.lock()
        let image = version == epoch ? ready : nil
        if image != nil { ready = nil }
        lock.unlock()
        if let image { present(image) }
    }
}
