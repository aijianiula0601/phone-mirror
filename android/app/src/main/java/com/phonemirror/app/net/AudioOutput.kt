package com.phonemirror.app.net

import java.util.concurrent.atomic.AtomicInteger

/** 一条支持音频的电脑连接。id 每次认证后重新生成，epoch 为空代表隐私暂停，恢复后不接受暂停前的数据。 */
internal data class AudioSession(val id: String, val epoch: Long?)

/**
 * 发送应用播放声和空的通知提醒。now 提供单调毫秒，queue 复用连接的串行写线程，
 * allowed 在真正写入前复核共享状态，send 只写最初绑定的电脑。每包 20 毫秒，不让拥塞变成持续的声音延迟。
 */
internal class AudioOutput(
    private val now: () -> Long,
    private val queue: (() -> Unit) -> Unit,
    private val allowed: () -> Boolean,
    private val send: (Int, ByteArray) -> Unit,
) {
    private val pending = AtomicInteger()
    @Volatile private var closed = false

    /** 接收参数 packet 的所有权。无返回值，单路单生产者。积压超过四包即停止入队，过期音频不会补播。 */
    fun offer(packet: ByteArray) {
        if (closed || pending.get() >= 4 || packet.size != 961 || packet[0].toInt() != Protocol.AUDIO_PLAYBACK) return
        val deadline = now() + 80L
        pending.incrementAndGet()
        queue {
            pending.decrementAndGet()
            if (!closed && now() < deadline && allowed()) send(Protocol.TYPE_AUDIO, packet)
        }
    }

    /** 通知 Mac 发一次本地提示。无参数、无返回值，不传消息或应用信息，过期和已撤销的事件直接丢弃。 */
    fun notifySound() {
        if (closed) return
        val deadline = now() + 400L
        queue {
            if (!closed && now() < deadline && allowed()) send(Protocol.TYPE_NOTIFICATION_SOUND, byteArrayOf())
        }
    }

    /** 主线程关闭本路声音。无参数和返回值，丢弃在途采样并发送只有来源字节的停止消息。 */
    fun close() {
        if (closed) return
        closed = true
        queue { send(Protocol.TYPE_AUDIO, byteArrayOf(Protocol.AUDIO_PLAYBACK.toByte())) }
    }
}
