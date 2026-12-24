package com.phonemirror.app.audio

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.phonemirror.app.util.AppLog

/**
 * 整屏共享时用 context 监听系统播放状态，出现新的通知、铃声或闹钟时调用 onAlert。
 * 只使用匿名的播放用途，不读取通知内容、应用身份或提示音文件。不能把通话或媒体当作提醒。
 */
internal class SoundAlerts(context: Context, private val onAlert: () -> Unit) : AudioManager.AudioPlaybackCallback() {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private var active = false
    private var previous = emptySet<AudioPlaybackConfiguration>()
    private var nextAllowed = 0L

    /** 主线程注册播放事件。无参数、无返回值，重连时忽略已在播放的提醒，系统拒绝监听不影响视频声音。 */
    fun start() {
        try {
            previous = audio.activePlaybackConfigurations.toSet()
            audio.registerAudioPlaybackCallback(this, Handler(Looper.getMainLooper()))
            active = true
        } catch (error: RuntimeException) {
            AppLog.error("系统不支持同步通知提示音", error)
        }
    }

    /** 取消本次监听。无参数、无返回值，已进入消息队列的回调不得在新连接上播放。 */
    fun stop() {
        if (!active) return
        active = false
        previous = emptySet()
        try {
            audio.unregisterAudioPlaybackCallback(this)
        } catch (error: RuntimeException) {
            AppLog.error("注销通知提示音监听失败", error)
        }
    }

    /** 参数 configs 是系统报告的当前播放列表，无返回值。只处理新出现的提示音，连续回调合并为一次提醒。 */
    override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>?) {
        if (!active || configs == null) return
        val before = previous
        previous = configs.toSet()
        val now = SystemClock.elapsedRealtime()
        if (now < nextAllowed) return
        try {
            if (configs.any { it !in before && audibleAlert(it.audioAttributes.usage) }) {
                nextAllowed = now + 500L
                onAlert()
            }
        } catch (error: RuntimeException) {
            AppLog.error("无法确认手机提示音状态，忽略本次提醒", error)
        }
    }

    /** 根据 usage 选择系统音量通道。返回当前是否应提醒，尊重手机静音、振动、勿扰和零音量。 */
    @Suppress("DEPRECATION")
    private fun audibleAlert(usage: Int): Boolean {
        val stream = when (usage) {
            AudioAttributes.USAGE_ALARM -> AudioManager.STREAM_ALARM
            AudioAttributes.USAGE_NOTIFICATION_RINGTONE -> AudioManager.STREAM_RING
            AudioAttributes.USAGE_NOTIFICATION, AudioAttributes.USAGE_NOTIFICATION_EVENT,
            AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_REQUEST, AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT,
            AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_DELAYED -> AudioManager.STREAM_NOTIFICATION
            else -> return false
        }
        val filter = notifications.currentInterruptionFilter
        if (filter != NotificationManager.INTERRUPTION_FILTER_ALL &&
            !(stream == AudioManager.STREAM_ALARM && filter == NotificationManager.INTERRUPTION_FILTER_ALARMS)) return false
        if (stream != AudioManager.STREAM_ALARM && audio.ringerMode != AudioManager.RINGER_MODE_NORMAL) return false
        return !audio.isStreamMute(stream) && audio.getStreamVolume(stream) > 0
    }
}
