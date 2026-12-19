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
    private var fd: Int32

    private init(fd: Int32) {
        self.fd = fd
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
            Darwin.close(fd)
            throw LinkError.failed("连不上手机")
        }
        if connected != 0 {
            var waiting = pollfd(fd: fd, events: Int16(POLLOUT), revents: 0)
            let polled = poll(&waiting, 1, 3000)
            if polled <= 0 {
                Darwin.close(fd)
                throw LinkError.failed("连手机超时，确认手机已经点了开始投屏")
            }
            var socketError: Int32 = 0
            var length = socklen_t(MemoryLayout<Int32>.size)
            getsockopt(fd, SOL_SOCKET, SO_ERROR, &socketError, &length)
            if socketError != 0 {
                Darwin.close(fd)
                throw LinkError.failed("连不上手机")
            }
        }
        _ = fcntl(fd, F_SETFL, flags)
        setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, socklen_t(MemoryLayout.size(ofValue: one)))
        // 每 3 秒会和手机互相问候一次，15 秒什么都收不到就当手机不在了
        var timeout = timeval(tv_sec: 15, tv_usec: 0)
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, socklen_t(MemoryLayout<timeval>.size))
        return TcpLink(fd: fd)
    }

    /** 连接是不是还开着。关掉之后不要再往里发东西。 */
    var isOpen: Bool {
        lock.lock()
        defer { lock.unlock() }
        return fd >= 0
    }

    /** 发送一条消息。连接已经关了就安静跳过。 */
    func send(type: UInt8, payload: Data = Data()) {
        let bytes = Protocol.encode(type: type, payload: payload)
        lock.lock()
        let current = fd
        lock.unlock()
        guard current >= 0 else { return }
        writeLock.lock()
        defer { writeLock.unlock() }
        do {
            try writeAll(current, bytes)
        } catch {
            close()
        }
    }

    /**
     读下一条消息。
     返回值是类型和载荷。对端关掉或数据坏了会抛错。
     */
    func receive() throws -> (UInt8, Data) {
        lock.lock()
        let current = fd
        lock.unlock()
        if current < 0 { throw LinkError.failed("连接已断开") }
        let header = try readExact(current, 4)
        let size = Int(readU32(header))
        if size < 1 || size > Protocol.maxBytes {
            throw LinkError.failed("手机发来的数据长度不对")
        }
        let body = try readExact(current, size)
        let type = body[body.startIndex]
        let payload = body.subdata(in: (body.startIndex + 1)..<body.endIndex)
        return (type, payload)
    }

    /** 关掉套接字。可以重复调用，读循环会因此醒来。 */
    func close() {
        lock.lock()
        let current = fd
        fd = -1
        lock.unlock()
        if current >= 0 {
            Darwin.shutdown(current, SHUT_RDWR)
            Darwin.close(current)
        }
    }

    /** 把一块数据全部写完。对方把连接关了就抛错。 */
    private func writeAll(_ current: Int32, _ data: Data) throws {
        let total = data.count
        try data.withUnsafeBytes { raw in
            guard let base = raw.baseAddress else { return }
            var offset = 0
            while offset < total {
                let wrote = Darwin.write(current, base.advanced(by: offset), total - offset)
                if wrote > 0 {
                    offset += wrote
                    continue
                }
                if wrote < 0 && errno == EINTR { continue }
                throw LinkError.failed("发给手机失败")
            }
        }
    }

    /** 正好读满 count 个字节。中途断开就抛错。 */
    private func readExact(_ current: Int32, _ count: Int) throws -> Data {
        var data = Data(count: count)
        var offset = 0
        while offset < count {
            let readCount = data.withUnsafeMutableBytes { raw -> Int in
                guard let base = raw.baseAddress else { return -1 }
                return Darwin.read(current, base.advanced(by: offset), count - offset)
            }
            if readCount > 0 {
                offset += readCount
                continue
            }
            if readCount < 0 && errno == EINTR { continue }
            if readCount < 0 && errno == EAGAIN {
                throw LinkError.failed("手机没有回应")
            }
            throw LinkError.failed("手机断开了")
        }
        return data
    }

    /** 读 4 字节大端整数。调用方要保证 data 至少 4 字节。 */
    private func readU32(_ data: Data) -> UInt32 {
        let bytes = [UInt8](data)
        return (UInt32(bytes[0]) << 24) | (UInt32(bytes[1]) << 16) | (UInt32(bytes[2]) << 8) | UInt32(bytes[3])
    }
}
