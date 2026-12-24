package com.phonemirror.app.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.phonemirror.app.audio.AudioCapture
import com.phonemirror.app.audio.SoundAlerts
import com.phonemirror.app.net.AudioOutput
import com.phonemirror.app.net.AudioSession
import com.phonemirror.app.net.ControlServer
import com.phonemirror.app.privacy.BankGuard
import com.phonemirror.app.util.AppLog

/**
 * 用 context 核验声音偏好和权限，onChanged 更新手机前台通知。只在主线程更新当前连接。
 * 采集器、网络出口和通知监听都随本次连接销毁，用户保存在手机上的开关独立保留。
 */
internal class AudioSharing(private val context: Context, private val onChanged: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var session: AudioSession? = null
    private var capture: AudioCapture? = null
    private var output: AudioOutput? = null
    private var alerts: SoundAlerts? = null

    /**
     * 按 server 的当前连接和本轮录屏 projection 同步声音，无返回值。
     * 每次重连、切回共享页面或恢复录屏时都要复查权限，不能仅凭保存的开关启用采集。
     */
    fun sync(server: ControlServer, projection: MediaProjection?) {
        val next = server.audioSession()
        if (session != next) stopCapture()
        session = next
        // ------------ 只在手机已开启、当前连接可操作且系统录屏有效时采集 ---------------
        if (!AudioSettings.enabled(context) || next?.epoch == null || projection == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            stopCapture()
            publish()
            return
        }
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stopCapture()
            publish("需要录音权限")
            return
        }
        if (capture != null) return
        val target = server.audioOutput(next) ?: return
        val recorder = AudioCapture(target::offer) { message ->
            main.post {
                if (output === target) {
                    stopCapture()
                    publish(message)
                }
            }
        }
        output = target
        capture = recorder
        val scope = BankGuard.audioScope()
        recorder.start(projection, scope)
        // 安卓的播放回调隐藏来源应用，指定应用模式不能把其他应用的提醒也发出去。
        if (scope.allowed == null) {
            alerts = SoundAlerts(context, target::notifySound).also { it.start() }
        }
        publish()
    }

    /** 更新页面和前台通知。error 仅描述本轮采集异常，无返回值，停止和失败均不改写用户偏好。 */
    private fun publish(error: String = "") {
        val streaming = capture != null
        val changed = MirrorState.audioStreaming != streaming
        if (!changed && MirrorState.audioSessionId == session?.id && MirrorState.audioError == error) return
        MirrorState.audioSessionId = session?.id
        MirrorState.audioStreaming = streaming
        MirrorState.audioError = error
        if (changed) {
            AppLog.info("------------- 正在传输手机播放声 ${streaming} -------------")
            onChanged()
        }
        MirrorState.publish()
    }

    /** 先作废网络出口，再注销提醒和释放采集器。无参数和返回值，旧回调不能关闭新采集。 */
    private fun stopCapture() {
        output?.close()
        output = null
        alerts?.stop()
        alerts = null
        capture?.stop()
        capture = null
    }

    /** 服务停止时清理本次连接。无参数和返回值，页面和通知由投屏服务一起重置。 */
    fun close() {
        session = null
        stopCapture()
        main.removeCallbacksAndMessages(null)
    }
}
