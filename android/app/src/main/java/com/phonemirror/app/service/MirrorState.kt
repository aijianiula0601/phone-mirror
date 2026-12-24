package com.phonemirror.app.service

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 投屏现在处于什么状态，给页面显示用。
 * 服务在后台改这些字段，页面听着变化刷新连接状态。
 * 注意：改完一定要 publish，不然页面还是旧的。验证码不在这里，在 CodeStore。
 */
object MirrorState {
    @Volatile var running: Boolean = false
    /** 辅助功能接续期间的唯一标识。旧授权弹窗不能改动后来的投屏，未接续时为空。 */
    @Volatile var recoveryId: String? = null
    @Volatile var host: String = ""
    @Volatile var port: Int = 0
    @Volatile var clientConnected: Boolean = false
    /** 这里仅记录当前接收端和传输状态。手机开关由 AudioSettings 保存，断开或换电脑只清运行状态。 */
    @Volatile var audioSessionId: String? = null
    @Volatile var audioStreaming = false
    @Volatile var audioError = ""
    /** 等待重连的截止时刻，以经过开机的毫秒数计；0 表示没有等待窗口。 */
    @Volatile var reconnectDeadlineElapsed: Long = 0
    @Volatile var lastError: String = ""

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * 注册一个刷新回调。
     * 返回值是取消注册的函数，页面离开时调用。
     */
    fun listen(listener: () -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    /** 通知页面刷新。已经在主线程就直接调，否则丢回主线程。 */
    fun publish() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            listeners.forEach { it.invoke() }
        } else {
            mainHandler.post { listeners.forEach { it.invoke() } }
        }
    }

    /**
     * 投屏结束时清空。参数 error 留空表示正常停止，否则页面把这句话显示出来。
     */
    fun reset(error: String = "") {
        running = false
        recoveryId = null
        host = ""
        port = 0
        clientConnected = false
        audioSessionId = null
        audioStreaming = false
        audioError = ""
        reconnectDeadlineElapsed = 0
        lastError = error
        publish()
    }
}
