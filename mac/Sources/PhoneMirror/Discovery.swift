import Darwin
import Foundation

/** 手机在局域网里的地址。host 是 IPv4，port 是画面连接的端口。 */
struct PhoneEndpoint {
    var host: String
    var port: UInt16
}

/**
 用验证码在局域网里找手机。
 功能：向广播地址问一句，谁回答这个验证码，就用它回包里的地址去连。
 注意：手机和 Mac 不在同一个 Wi-Fi 时找不到，这时改用手动 IP。
 */
enum Discovery {
    /**
     查找手机。
     参数 code 是 6 位数字。返回值是可以去连 TCP 的地址。
     三次都没人回答就抛错。
     */
    static func find(code: String) throws -> PhoneEndpoint {
        let payload = try JSONSerialization.data(withJSONObject: [
            "v": 1,
            "type": "discover",
            "code": code,
        ])
        for _ in 0..<3 {
            if let endpoint = askOnce(payload) {
                return endpoint
            }
        }
        throw LinkError.failed("还没找到手机")
    }

    /**
     解析手动地址。
     形如 192.168.1.8 或 192.168.1.8:39272。端口不写就用默认端口。
     */
    static func manual(_ text: String) throws -> PhoneEndpoint {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        let parts = trimmed.split(separator: ":", omittingEmptySubsequences: false)
        let host = String(parts.first ?? "")
        var address = in_addr()
        guard parts.count <= 2, inet_pton(AF_INET, host, &address) == 1 else {
            throw LinkError.rejected("手动 IP 格式不对，请填写手机页面上的 IPv4 地址")
        }
        var port = Protocol.tcpPort
        if parts.count > 1 {
            guard let parsed = UInt16(parts[1]), parsed > 0 else {
                throw LinkError.rejected("端口应为 1 到 65535 的整数")
            }
            port = parsed
        }
        return PhoneEndpoint(host: host, port: port)
    }

    /** 发一次广播并等最多 1.2 秒。没人回答返回 nil。 */
    private static func askOnce(_ payload: Data) -> PhoneEndpoint? {
        let fd = socket(AF_INET, SOCK_DGRAM, 0)
        if fd < 0 { return nil }
        defer { Darwin.close(fd) }
        var yes: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_BROADCAST, &yes, socklen_t(MemoryLayout.size(ofValue: yes)))
        var timeout = timeval(tv_sec: 1, tv_usec: 200_000)
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, socklen_t(MemoryLayout<timeval>.size))
        for host in broadcastAddresses() {
            send(fd, payload, to: host, port: Protocol.udpPort)
        }
        var buffer = [UInt8](repeating: 0, count: 2048)
        let capacity = buffer.count
        var sender = sockaddr_in()
        var senderLength = socklen_t(MemoryLayout<sockaddr_in>.size)
        let count = buffer.withUnsafeMutableBytes { raw -> Int in
            guard let base = raw.baseAddress else { return -1 }
            return withUnsafeMutablePointer(to: &sender) { pointer in
                pointer.withMemoryRebound(to: sockaddr.self, capacity: 1) { rawAddress in
                    recvfrom(fd, base, capacity, 0, rawAddress, &senderLength)
                }
            }
        }
        guard count > 0 else { return nil }
        let data = Data(buffer.prefix(count))
        guard
            let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
            (object["type"] as? String) == "offer"
        else { return nil }
        let port = portValue(object["port"])
        guard port > 0, port <= Int(UInt16.max) else { return nil }
        var senderAddress = sender.sin_addr
        var hostBuffer = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
        inet_ntop(AF_INET, &senderAddress, &hostBuffer, socklen_t(INET_ADDRSTRLEN))
        let host = String(cString: hostBuffer)
        if host.isEmpty { return nil }
        return PhoneEndpoint(host: host, port: UInt16(port))
    }

    /** JSON 里的端口可能是整数。不是数字就返回 0。 */
    private static func portValue(_ value: Any?) -> Int {
        if let number = value as? Int { return number }
        if let number = value as? NSNumber { return number.intValue }
        return 0
    }

    /** 本机每个上网网卡的广播地址，再加一个全局广播。 */
    private static func broadcastAddresses() -> [String] {
        var addresses = ["255.255.255.255"]
        var pointer: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&pointer) == 0, let first = pointer else { return addresses }
        defer { freeifaddrs(first) }
        var cursor: UnsafeMutablePointer<ifaddrs>? = first
        while let current = cursor {
            let flags = Int32(current.pointee.ifa_flags)
            let isUp = flags & IFF_UP != 0
            let isBroadcast = flags & IFF_BROADCAST != 0
            let isLoopback = flags & IFF_LOOPBACK != 0
            if isUp && isBroadcast && !isLoopback,
               let address = current.pointee.ifa_addr,
               address.pointee.sa_family == UInt8(AF_INET),
               let destination = current.pointee.ifa_dstaddr {
                let broadcast = destination.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee }
                let host = String(cString: inet_ntoa(broadcast.sin_addr))
                if host != "0.0.0.0" { addresses.append(host) }
            }
            cursor = current.pointee.ifa_next
        }
        return Array(Set(addresses))
    }

    /** 往一个 IPv4 广播地址发 UDP。失败就跳过，换下一个地址。 */
    private static func send(_ fd: Int32, _ payload: Data, to host: String, port: UInt16) {
        var address = sockaddr_in()
        address.sin_family = sa_family_t(AF_INET)
        address.sin_port = port.bigEndian
        if inet_pton(AF_INET, host, &address.sin_addr) != 1 { return }
        payload.withUnsafeBytes { raw in
            guard let base = raw.baseAddress else { return }
            withUnsafePointer(to: &address) { pointer in
                pointer.withMemoryRebound(to: sockaddr.self, capacity: 1) { rawAddress in
                    _ = sendto(
                        fd,
                        base,
                        payload.count,
                        0,
                        rawAddress,
                        socklen_t(MemoryLayout<sockaddr_in>.size)
                    )
                }
            }
        }
    }
}
