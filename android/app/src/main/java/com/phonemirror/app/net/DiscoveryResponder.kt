package com.phonemirror.app.net

import com.phonemirror.app.util.AppLog
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 在局域网里回答「谁有这个验证码」。
 * Mac 发 UDP 广播，验证码对上才回复 TCP 端口。对不上就当没听见。
 * 注意：只在投屏过程中开着，停止时要调用 close。
 */
class DiscoveryResponder(
    private val code: String,
    private val portProvider: () -> Int,
) {
    private val running = AtomicBoolean(false)
    private var socket: DatagramSocket? = null
    private var thread: Thread? = null

    /**
     * 开始听 UDP。重复调用不会开第二个套接字。
     * 端口被占用时记一条日志，用户还可以用页面上的 IP 手动连。
     */
    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread = Thread({
            // ------------ 开始监听发现请求 ---------------
            AppLog.info("------------- 开始监听验证码 -------------")
            try {
                val udp = DatagramSocket(null)
                udp.reuseAddress = true
                udp.broadcast = true
                udp.soTimeout = 1000
                udp.bind(java.net.InetSocketAddress(Protocol.UDP_PORT))
                socket = udp
                val buffer = ByteArray(1024)
                while (running.get()) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        udp.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    replyIfMatch(udp, packet)
                }
            } catch (error: Exception) {
                if (running.get()) {
                    AppLog.error("验证码监听失败，还能用 IP 手动连接", error)
                }
            }
        }, "pm-discover")
        thread?.start()
    }

    /**
     * 验证码一致才把 TCP 端口回给发问的那台电脑。
     * 参数 packet 是 Mac 发来的 UDP。坏掉的 JSON 直接丢掉。
     */
    private fun replyIfMatch(udp: DatagramSocket, packet: DatagramPacket) {
        try {
            val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
            val json = JSONObject(text)
            if (json.optString("type") != "discover") return
            if (json.optString("code") != code) return
            val port = portProvider()
            if (port <= 0) return
            val reply = JSONObject()
                .put("v", 1)
                .put("type", "offer")
                .put("port", port)
                .toString()
                .toByteArray(Charsets.UTF_8)
            udp.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
            AppLog.info("------------- 电脑找到了这台手机 -------------")
        } catch (error: Exception) {
            AppLog.error("忽略一条无效的发现请求", error)
        }
    }

    /** 停止监听并放开端口。可以重复调用。 */
    fun close() {
        running.set(false)
        try {
            socket?.close()
        } catch (error: Exception) {
            AppLog.error("关闭发现端口失败", error)
        }
        thread?.join(1000)
    }
}
