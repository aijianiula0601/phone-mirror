import Darwin
import Foundation

/**
 和手机之间的一条 TCP 连接。
 功能：连上、按协议读写、关掉。
 注意：写可以来自不同线程，读只留在读循环那一个线程。
 */
final class TcpLink {
    private let lock = NSLock()
    /** 保证一条消息完整写完才轮到下一条，不然几个线程同时写会把数据搅在一起。 */
    private let writeLock = NSLock()
    private let fd: Int32
    private var open = true
    private var writeFailure: String?

    private init(fd: Int32) {
        self.fd = fd
    }

    /** 最后一个读写或排队的发送任务释放连接后才归还描述符，避免旧任务碰到新连接。 */
    deinit {
        Darwin.close(fd)
    }

    /**
     连到手机。超过 3 秒没连上就失败。
     参数 host 是 IPv4，port 是手机页面上那个端口。
     返回值是已经连上的连接。
     */
    static func connect(host: String, port: UInt16) throws -> TcpLink {
        var address = sockaddr_in()
        address.sin_family = sa_family_t(AF_INET)
        address.sin_port = port.bigEndian
        if inet_pton(AF_INET, host, &address.sin_addr) != 1 {
            throw LinkError.failed("IP 地址不对")
        }
        let fd = socket(AF_INET, SOCK_STREAM, 0)
        if fd < 0 {
            throw LinkError.failed("创建连接失败")
        }
        var one: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout.size(ofValue: one)))
        let flags = fcntl(fd, F_GETFL, 0)
        _ = fcntl(fd, F_SETFL, flags | O_NONBLOCK)
        let connected = withUnsafePointer(to: &address) { pointer -> Int32 in
            pointer.withMemoryRebound(to: sockaddr.self, capacity: 1) { raw in
                Darwin.connect(fd, raw, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        if connected < 0 && errno != EINPROGRESS {
            let reason = String(cString: strerror(errno))
            Darwin.close(fd)
            throw LinkError.failed("无法连接手机（\(reason)）")
        }
        if connected != 0 {
            var waiting = pollfd(fd: fd, events: Int16(POLLOUT), revents: 0)
            let polled = poll(&waiting, 1, 3000)
            if polled <= 0 {
                let reason = polled == 0 ? "连接 \(host):\(port) 超时" : "等待连接失败（\(String(cString: strerror(errno)))）"
                Darwin.close(fd)
                throw LinkError.failed(reason)
            }
            var socketError: Int32 = 0
            var length = socklen_t(MemoryLayout<Int32>.size)
            if getsockopt(fd, SOL_SOCKET, SO_ERROR, &socketError, &length) != 0 { socketError = errno }
            if socketError != 0 {
                Darwin.close(fd)
                throw LinkError.failed("无法连接 \(host):\(port)（\(String(cString: strerror(socketError)))）")
            }
        }
        _ = fcntl(fd, F_SETFL, flags)
        setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, socklen_t(MemoryLayout.size(ofValue: one)))
        let link = TcpLink(fd: fd)
        try link.setReceiveTimeout(seconds: 15)
        return link
    }

    /**
     设置单次读操作最长等待时间，单位为秒，无返回值，设置失败时抛错。
     握手时快速报错，验证通过后给短暂的网络和调度停顿留足恢复时间。
     */
    func setReceiveTimeout(seconds: Int) throws {
        var timeout = timeval(tv_sec: seconds, tv_usec: 0)
        guard setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, socklen_t(MemoryLayout<timeval>.size)) == 0 else {
            throw LinkError.failed("设置连接超时失败")
        }
    }

    /** 连接是不是还开着。关掉之后不要再往里发东西。 */
    var isOpen: Bool {
        lock.lock()
        defer { lock.unlock() }
        return open
    }

    /** 发送一条消息。连接已经关了就安静跳过。 */
    func send(type: UInt8, payload: Data = Data()) {
        let bytes = Protocol.encode(type: type, payload: payload)
        writeLock.lock()
        defer { writeLock.unlock() }
        guard isOpen else { return }
        do {
            try writeAll(bytes)
        } catch {
            lock.lock()
            writeFailure = error.localizedDescription
            lock.unlock()
            close()
        }
    }

    /**
     读下一条消息。
     返回值是类型和载荷。对端关掉或数据坏了会抛错。
     */
    func receive() throws -> (UInt8, Data) {
        guard isOpen else { throw closedReason() }
        let header = try readExact(4)
        let size = Int(readU32(header))
        if size < 1 || size > Protocol.maxBytes {
            throw LinkError.failed("手机发来的数据长度不对")
        }
        let body = try readExact(size)
        let type = body[body.startIndex]
        let payload = body.subdata(in: (body.startIndex + 1)..<body.endIndex)
        return (type, payload)
    }

    /**
     结束连接。参数 notifyPhone 指 Mac 主动断开，需要在最后一个完整数据包之后告诉手机。无返回值。
     普通断线立即唤醒读写；主动断开只在后台等写锁，网络卡住时最多给退出消息半秒。
     */
    func close(notifyPhone: Bool = false) {
        lock.lock()
        let shouldClose = open
        open = false
        lock.unlock()
        guard shouldClose else { return }
        guard notifyPhone else {
            Darwin.shutdown(fd, SHUT_RDWR)
            return
        }
        let deadline = DispatchWorkItem { Darwin.shutdown(self.fd, SHUT_RDWR) }
        DispatchQueue.global().asyncAfter(deadline: .now() + 0.5, execute: deadline)
        DispatchQueue.global().async {
            self.writeLock.lock()
            defer { self.writeLock.unlock() }
            try? self.writeAll(Protocol.encode(type: Protocol.disconnect))
            Darwin.shutdown(self.fd, SHUT_RDWR)
            deadline.cancel()
        }
    }

    /** 把一块数据全部写完。对方把连接关了就抛错。 */
    private func writeAll(_ data: Data) throws {
        let total = data.count
        try data.withUnsafeBytes { raw in
            guard let base = raw.baseAddress else { return }
            var offset = 0
            while offset < total {
                let wrote = Darwin.write(fd, base.advanced(by: offset), total - offset)
                if wrote > 0 {
                    offset += wrote
                    continue
                }
                if wrote < 0 && errno == EINTR { continue }
                throw LinkError.failed("发送数据失败（\(String(cString: strerror(errno)))）")
            }
        }
    }

    /** 正好读满 count 个字节。中途断开就抛错。 */
    private func readExact(_ count: Int) throws -> Data {
        var data = Data(count: count)
        var offset = 0
        while offset < count {
            let readCount = data.withUnsafeMutableBytes { raw -> Int in
                guard let base = raw.baseAddress else { return -1 }
                return Darwin.read(fd, base.advanced(by: offset), count - offset)
            }
            if readCount > 0 {
                offset += readCount
                continue
            }
            if readCount < 0 && errno == EINTR { continue }
            if readCount < 0 && errno == EAGAIN {
                throw LinkError.failed("等待手机数据超时")
            }
            if readCount == 0 { throw closedReason() }
            throw LinkError.failed("读取手机数据失败（\(String(cString: strerror(errno)))）")
        }
        return data
    }

    /** 返回连接关闭的原因。如果写线程先遇到系统错误，读线程会将原始原因交给会话日志和界面。无参数。 */
    private func closedReason() -> LinkError {
        lock.lock()
        defer { lock.unlock() }
        return .failed(writeFailure ?? "TCP 连接已关闭")
    }

    /** 读 4 字节大端整数。调用方要保证 data 至少 4 字节。 */
    private func readU32(_ data: Data) -> UInt32 {
        let bytes = [UInt8](data)
        return (UInt32(bytes[0]) << 24) | (UInt32(bytes[1]) << 16) | (UInt32(bytes[2]) << 8) | UInt32(bytes[3])
    }
}
