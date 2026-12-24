package com.phonemirror.app.net

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 手机和 Mac 之间的二进制协议。
 * 一帧的格式：4 字节大端长度 + 1 字节类型 + 载荷。长度包含类型那 1 字节。
 * 注意：改类型编号或端口时，Mac 端 Protocol.swift 要一起改。
 */
object Protocol {
    const val UDP_PORT = 39271
    const val TCP_PORT = 39272
    const val MAX_BYTES = 6_000_000

    const val TYPE_HELLO = 1
    const val TYPE_SCREEN = 2
    const val TYPE_FRAME = 3
    const val TYPE_PING = 4
    const val TYPE_PONG = 5
    const val TYPE_ERROR = 6
    const val TYPE_INFO = 7
    const val TYPE_CONTROL = 8
    const val TYPE_CLIPBOARD = 9
    const val TYPE_TAP = 10
    const val TYPE_SWIPE = 11
    const val TYPE_TEXT = 12
    const val TYPE_KEY = 13
    const val TYPE_BUTTON = 14
    /** Mac 调手机屏幕亮度。载荷 1 个字节：0 到 100 是亮度百分比，其他值表示交还给手机自己管。 */
    const val TYPE_BRIGHTNESS = 15
    const val TYPE_FILE_BEGIN = 16
    const val TYPE_FILE_CHUNK = 17
    const val TYPE_FILE_END = 18
    const val TYPE_SESSION = 19
    const val TYPE_RESUME = 20
    const val TYPE_DISCONNECT = 21
    const val TYPE_DISPLAY = 22
    const val TYPE_BUSY = 23
    const val TYPE_POINTER = 24
    const val TYPE_AUDIO = 25
    const val TYPE_AUDIO_SUPPORT = 26
    /** 空载荷。手机正在播放通知音，电脑按本地静音设置决定是否发出一次系统提醒。 */
    const val TYPE_NOTIFICATION_SOUND = 27
    /** CONTROL 第二字节的最低位，表示支持连续拖动和按距离滚动。 */
    const val CONTROL_POINTER = 1
    const val CONTROL_AUDIO = 2
    /** 声音只有应用播放声。新版电脑识别此位后才允许手机显示可用的开关。 */
    const val CONTROL_PLAYBACK_ONLY = 4
    const val AUDIO_PLAYBACK = 1

    const val KEY_BACKSPACE = 1
    const val KEY_ENTER = 2
    const val KEY_LEFT = 3
    const val KEY_RIGHT = 4
    const val KEY_UP = 5
    const val KEY_DOWN = 6
    const val KEY_DELETE = 7
    const val KEY_TAB = 8
    const val KEY_LINE_START = 9
    const val KEY_LINE_END = 10
    const val KEY_TEXT_START = 11
    const val KEY_TEXT_END = 12
    const val KEY_SELECT_ALL = 13
    const val KEY_COPY = 14
    const val KEY_CUT = 15
    const val KEY_UNDO = 16
    const val KEY_REDO = 17

    /** 按键的修饰：MOD_SHIFT 是一边移动一边选中，MOD_WORD 是按词移动或删除。可以相加。 */
    const val MOD_SHIFT = 1
    const val MOD_WORD = 2
    const val BUTTON_BACK = 1
    const val BUTTON_HOME = 2
    const val BUTTON_RECENTS = 3
    const val BUTTON_LOCK = 4

    /**
     * 把一条消息写成可以塞进 TCP 的字节。
     * 参数 type 是类型编号，payload 是载荷，可以为空。
     * 返回值是完整的一帧。
     */
    fun encode(type: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val size = 1 + payload.size
        val buffer = ByteBuffer.allocate(4 + size).order(ByteOrder.BIG_ENDIAN)
        buffer.putInt(size)
        buffer.put(type.toByte())
        buffer.put(payload)
        return buffer.array()
    }

    /**
     * 屏幕真实像素，大端两个 uint16。
     * 参数 width、height 是手机屏幕宽高，不是压缩后的画面宽高。
     */
    fun screenPayload(width: Int, height: Int): ByteArray {
        val buffer = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN)
        buffer.putShort(width.coerceIn(0, 65535).toShort())
        buffer.putShort(height.coerceIn(0, 65535).toShort())
        return buffer.array()
    }

    /**
     * 从载荷里读两个大端 float。长度不够就返回 null。
     * 坐标约定是 0 到 1，左上角是原点。
     */
    fun readPoint(payload: ByteArray): Pair<Float, Float>? {
        if (payload.size < 8) return null
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        return buffer.float to buffer.float
    }

    /**
     * 从载荷里读一次滑动：四个 float 加一个 uint16 毫秒。
     * 返回值依次是起点、终点、持续时间。长度不够返回 null。
     */
    fun readSwipe(payload: ByteArray): Swipe? {
        if (payload.size < 18) return null
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val x1 = buffer.float
        val y1 = buffer.float
        val x2 = buffer.float
        val y2 = buffer.float
        val duration = buffer.short.toInt() and 0xFFFF
        return Swipe(x1, y1, x2, y2, duration.coerceIn(40, 5000))
    }

    /**
     * 解析参数 payload 的阶段和四个大端浮点数，格式不合法返回 null。
     * 只有滚轮的末项允许负数。拒绝非有限值，避免无效坐标被转换为屏幕边缘的触摸。
     */
    fun readPointer(payload: ByteArray): PointerCommand? {
        if (payload.size != 17) return null
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val phase = buffer.get().toInt()
        if (phase !in PointerCommand.BEGIN..PointerCommand.WHEEL) return null
        val command = PointerCommand(phase, buffer.float, buffer.float, buffer.float, buffer.float)
        if (command.x1 !in 0f..1f || command.y1 !in 0f..1f || command.x2 !in 0f..1f) return null
        val minimum = if (phase == PointerCommand.WHEEL) -1f else 0f
        return command.takeIf { it.y2 in minimum..1f }
    }

    /**
     * 读一段 UTF-8 文字。开头是大端 uint16 字节数。
     * 超长或被截断时返回 null，避免把半截字符写进输入框。
     */
    fun readText(payload: ByteArray): String? {
        if (payload.size < 2) return null
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val length = buffer.short.toInt() and 0xFFFF
        if (length > 4000 || buffer.remaining() < length) return null
        val bytes = ByteArray(length)
        buffer.get(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    /**
     * 读一个文件的开头信息：大端 uint16 文件名字节数 + 文件名 + 大端 int64 文件大小。
     * 返回值是文件名和字节数。格式不对返回 null。
     */
    fun readFileBegin(payload: ByteArray): Pair<String, Long>? {
        if (payload.size < 2) return null
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val length = buffer.short.toInt() and 0xFFFF
        if (buffer.remaining() < length + 8) return null
        val bytes = ByteArray(length)
        buffer.get(bytes)
        val size = buffer.long
        return if (size < 0) null else String(bytes, Charsets.UTF_8) to size
    }
}

/**
 * 一次滑动。坐标是 0 到 1 的比例，durationMs 是手指按住的时间。
 */
data class Swipe(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val durationMs: Int,
)

/**
 * 单指输入。phase 为阶段，x1、y1 是按下位置，x2、y2 是当前绝对位置，原点在手机左上角。
 * 滚轮使用 x1、y1 定位，y2 表示本次手指移动占屏幕高度的比例，正值向下。
 */
data class PointerCommand(val phase: Int, val x1: Float, val y1: Float, val x2: Float, val y2: Float) {
    companion object {
        const val BEGIN = 1
        const val MOVE = 2
        const val END = 3
        const val CANCEL = 4
        const val WHEEL = 5
    }
}
