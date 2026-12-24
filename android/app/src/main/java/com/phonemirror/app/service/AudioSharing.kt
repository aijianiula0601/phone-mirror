package com.phonemirror.app.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.phonemirror.app.audio.AudioCapture
import com.phonemirror.app.net.AudioOutput
import com.phonemirror.app.net.AudioSession
import com.phonemirror.app.net.ControlServer
import com.phonemirror.app.privacy.BankGuard
import com.phonemirror.app.util.AppLog

/**
 * 只共享本次录屏允许的应用播放声。context 用于核验录音权限，onChanged 更新手机前台通知。
 * 在主线程管理开关。连接替换即撤销授权，画面临时受保护时仅暂停采集。
 */
internal class AudioSharing(private val context: Context, private val onChanged: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var session: AudioSession? = null
    private var capture: AudioCapture? = null
    private var output: AudioOutput? = null

    /**
     * 处理手机开关 enabled。id 必须对应 server 当前连接，projection 是本次系统录屏。
     * 无返回值。旧连接的弹窗结果和电脑发来的能力声明都不能开启声音。
     */
    fun change(server: ControlServer, projection: MediaProjection?, id: String, enabled: Boolean) {
        if (id != MirrorState.audioSessionId || id != server.audioSession()?.id) return
        if (!enabled) {
            setEnabled(false)
            return
        }
        sync(server, projection, enableFor = id)
    }

    /**
     * 根据 server 连接和隐私状态同步采集，projection 只用于应用声音。无返回值。
     * 仅手机刚确认时传入 enableFor，其他调用只能暂停、恢复原连接的播放声或关闭共享。
     */
    fun sync(server: ControlServer, projection: MediaProjection?, enableFor: String? = null) {
        val next = server.audioSession()
        if (session != next) {
            stopCapture()
            if (next?.id != session?.id) {
                MirrorState.audioSessionId = next?.id
                setEnabled(false)
            }
            session = next
        }
        if (next == null || (!MirrorState.audioEnabled && enableFor != next.id)) return
        // ------------ 无有效录屏时关闭声音，不能回退到其他音源 ---------------
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || projection == null) {
            setEnabled(false, "请在手机上重新确认系统录屏")
            return
        }
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            setEnabled(false, "共享应用播放声需要系统录音权限")
            return
        }
        if (!MirrorState.audioEnabled) setEnabled(true)
        if (next.epoch == null || capture != null) return
        val target = server.audioOutput(next) ?: return
        val recorder = AudioCapture(target::offer) { message ->
            main.post {
                if (output === target) setEnabled(false, message)
            }
        }
        output = target
        capture = recorder
        recorder.start(projection, BankGuard.audioScope())
    }

    /** 将开关同步到 enabled，并在页面显示可选的 error。无返回值，关闭时先停止发送再更新通知。 */
    private fun setEnabled(enabled: Boolean, error: String = "") {
        if (!enabled) stopCapture()
        val changed = MirrorState.audioEnabled != enabled
        MirrorState.audioEnabled = enabled
        MirrorState.audioError = error
        if (changed) {
            AppLog.info("------------- 共享应用播放声 ${enabled} -------------")
            onChanged()
        }
        MirrorState.publish()
    }

    /** 先作废网络出口，再异步释放采集器。无参数和返回值，旧回调不能关闭新采集。 */
    private fun stopCapture() {
        output?.close()
        output = null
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
