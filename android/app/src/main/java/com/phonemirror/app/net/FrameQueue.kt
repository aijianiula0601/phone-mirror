package com.phonemirror.app.net

/**
 * 一条连接只保留一张待发 JPEG。无构造参数，所有操作都由 ControlServer 在连接锁内调用。
 * 当尺寸或共享权限改变时，已排队的旧任务不能取走新画面，否则静止时可能一直停在黑屏。
 */
internal class FrameQueue {
    private var latest: ByteArray? = null
    private var sequence = 0L

    /** 用 jpeg 替换待发帧。仅在需要安排新任务时返回任务编号，已有任务时返回 null。 */
    fun offer(jpeg: ByteArray): Long? {
        val pending = latest != null
        latest = jpeg
        return if (pending) null else ++sequence
    }

    /** 取出任务 id 对应的最新帧。任务已过期或没有待发画面时返回 null，不影响后续任务。 */
    fun take(id: Long): ByteArray? {
        if (id != sequence) return null
        return latest.also { latest = null }
    }

    /** 在发布尺寸、暂停或采集失败前作废待发帧。无参数、无返回值，下一张图会排在通知之后。 */
    fun clear() {
        latest = null
    }
}
