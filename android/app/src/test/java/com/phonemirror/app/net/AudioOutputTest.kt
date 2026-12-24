package com.phonemirror.app.net

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证单路音频队列。无构造参数，用可控时钟和手动写队列模拟拥塞与撤权，不录音也不播放。 */
class AudioOutputTest {
    private var now = 0L
    private var allowed = true
    private val writes = ArrayDeque<() -> Unit>()
    private val sent = mutableListOf<ByteArray>()
    private val packet = ByteArray(961).apply { this[0] = Protocol.AUDIO_PLAYBACK.toByte() }
    private val types = mutableListOf<Int>()
    private val output = AudioOutput({ now }, { writes.addLast(it) }, { allowed }) { type, bytes ->
        types.add(type)
        sent.add(bytes)
    }

    /** 无参数和返回值。提醒包只能为空，发送前发现暂停、断线或超过期限，不能补响。 */
    @Test fun notificationIsEmptyAndBoundToCurrentSession() {
        repeat(4) { output.notifySound() }
        writes.removeFirst().invoke()
        assertEquals(listOf(27), types)
        assertTrue(sent.single().isEmpty())
        allowed = false
        writes.removeFirst().invoke()
        allowed = true
        now = 400
        writes.removeFirst().invoke()
        output.close()
        writes.removeFirst().invoke()
        output.notifySound()
        writes.removeFirst().invoke()
        assertEquals(listOf(27, Protocol.TYPE_AUDIO), types)
        assertTrue(writes.isEmpty())
    }

    /** 无参数、无返回值。等待 79 毫秒仍可发，达到 80 毫秒就丢弃，发送前再查一次权限。 */
    @Test fun checksDeadlineAndPermissionAtWriteTime() {
        repeat(3) { output.offer(packet) }
        now = 79
        writes.removeFirst().invoke()
        assertSame(packet, sent.single())
        allowed = false
        writes.removeFirst().invoke()
        allowed = true
        now = 80
        writes.removeFirst().invoke()
        assertEquals(1, sent.size)
    }

    /** 无参数、无返回值。容量上限为四包，释放名额后可继续收，不能补发先前被拒绝的包。 */
    @Test fun dropsOverflowAndReusesCapacity() {
        repeat(4) { output.offer(packet) }
        output.offer(packet.copyOf())
        assertEquals(4, writes.size)
        writes.removeFirst().invoke()
        val latest = packet.copyOf()
        output.offer(latest)
        assertEquals(4, writes.size)
        while (writes.isNotEmpty()) writes.removeFirst().invoke()
        assertEquals(5, sent.size)
        assertSame(latest, sent.last())
    }

    /** 无参数、无返回值。旧版麦克风包（来源 2）、未知来源和错误长度不能进入应用声音队列。 */
    @Test fun rejectsOtherSourceAndInvalidLengths() {
        for (source in listOf(0, 2, 3)) output.offer(packet.copyOf().apply { this[0] = source.toByte() })
        for (size in listOf(0, 1, 960, 962)) output.offer(packet.copyOf(size))
        assertTrue(writes.isEmpty())
    }

    /** 无参数、无返回值。关闭后不再发送新旧音频，即使已撤权也只发一次该路停止包。 */
    @Test fun closeInvalidatesPendingPacketsAndSendsStopOnce() {
        output.offer(packet)
        output.close()
        output.close()
        output.offer(packet)
        assertEquals(2, writes.size)
        writes.removeFirst().invoke()
        assertTrue(sent.isEmpty())
        allowed = false
        writes.removeFirst().invoke()
        assertArrayEquals(byteArrayOf(Protocol.AUDIO_PLAYBACK.toByte()), sent.single())
    }
}
