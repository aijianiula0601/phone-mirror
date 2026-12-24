package com.phonemirror.app.audio

import android.Manifest
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresPermission
import com.phonemirror.app.net.Protocol.AUDIO_PLAYBACK
import com.phonemirror.app.privacy.AudioScope
import com.phonemirror.app.util.AppLog

/**
 * 通过本次系统录屏采集应用播放声。onPacket 接收带来源字节的 PCM，onFailure 通知服务关闭共享。
 * 两个回调都在采集线程执行，不能等待网络写入。每个实例只能启动一次，失去授权时绝不改用其他音源。
 */
internal class AudioCapture(
    private val onPacket: (ByteArray) -> Unit,
    private val onFailure: (String) -> Unit,
) {
    private var started = false
    @Volatile private var stopped = false

    /**
     * 用本次录屏许可 projection 和应用范围快照 scope 启动采集，无返回值。
     * 调用前必须由手机用户授权。重复启动和停止后的启动均无效，恢复共享时创建新实例。
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    @Synchronized
    fun start(projection: MediaProjection, scope: AudioScope) {
        if (started || stopped) return
        started = true
        Thread({
            val failure = try {
                capture(projection, scope)
            } catch (error: SecurityException) {
                AppLog.error("应用声音授权失效", error)
                "请在手机上重新允许录音和系统录屏"
            } catch (error: RuntimeException) {
                AppLog.error("应用声音采集失败", error)
                "无法采集应用声音，请检查系统录屏授权和手机支持情况"
            }
            if (failure != null && !stopped) {
                AppLog.info("停止应用声音采集，原因 ${failure}")
                try {
                    onFailure(failure)
                } catch (error: RuntimeException) {
                    AppLog.error("通知应用声音采集失败时出错", error)
                }
            }
        }, "pm-audio-playback").start()
    }

    /** 停止当前采集。无参数、无返回值。立即作废未交付的包，录音器在后台释放，不等待系统音频服务。 */
    fun stop() {
        stopped = true
    }

    /** 用 projection 和 scope 限制允许采集的播放声。返回失败原因或 null，所有退出路径都在后台释放录音器。 */
    @RequiresApi(Build.VERSION_CODES.Q)
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun capture(projection: MediaProjection, scope: AudioScope): String? {
        if (stopped) return null
        if (scope.allowed?.isEmpty() == true) return "未找到可共享的应用，已停止声音采集"
        // ------------ 固定系统播放来源，白名单和排除名单不能混用 ---------------
        val builder = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
        if (scope.allowed == null) {
            scope.excluded.forEach { builder.excludeUid(it) }
        } else {
            scope.allowed.forEach { builder.addMatchingUid(it) }
        }
        val record = openRecord(builder.build())
        try {
            if (stopped) return null
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) return "系统没有允许采集应用声音"
            AppLog.info("------------- 开始采集应用声音，${record.sampleRate} Hz -------------")
            return readPackets(record)
        } finally {
            record.release()
            AppLog.info("------------- 已释放应用声音采集器 -------------")
        }
    }

    /** 按指定的播放捕获规则 config 创建并返回单声道录音器。设备拒绝 24 kHz 时仅调整采样率，保持原规则。 */
    @RequiresApi(Build.VERSION_CODES.Q)
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun openRecord(config: AudioPlaybackCaptureConfiguration): AudioRecord {
        for (rate in intArrayOf(RATE, RATE * 2)) {
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .setSampleRate(rate)
                .build()
            try {
                val record = AudioRecord.Builder()
                    .setAudioPlaybackCaptureConfig(config)
                    .setAudioFormat(format)
                    .build()
                if (record.state == AudioRecord.STATE_INITIALIZED && record.sampleRate == rate && record.channelCount == 1) return record
                record.release()
            } catch (error: UnsupportedOperationException) {
                AppLog.error("系统不支持以 ${rate} Hz 采集应用声音", error)
            }
        }
        error("系统未提供可用的应用声音采集器")
    }

    /**
     * 从 record 读取播放声。返回系统拒绝原因或 null。只攒一包 20 毫秒的采样，停用时丢弃残包。
     * 非阻塞读取让没有音频数据时也能及时响应停止。静音可能是正常内容，仅按系统明确反馈判断占用。
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun readPackets(record: AudioRecord): String? {
        val samples = ShortArray(record.sampleRate / 50)
        var filled = 0
        var checkAt = 0L
        while (!stopped) {
            val now = SystemClock.elapsedRealtime()
            if (now >= checkAt) {
                if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) return "应用声音已被系统停止，请在手机上重新开启"
                if (record.activeRecordingConfiguration?.isClientSilenced == true) return "系统已将应用声音静音，请检查录屏授权"
                checkAt = now + 1_000
            }
            val count = record.read(samples, filled, samples.size - filled, AudioRecord.READ_NON_BLOCKING)
            if (count < 0) return "应用声音已中断，请在手机上重新开启（错误码 ${count}）"
            if (count == 0) {
                SystemClock.sleep(5)
                continue
            }
            filled += count
            if (filled < samples.size) continue
            val packet = packet(samples)
            if (!stopped) onPacket(packet)
            filled = 0
        }
        return null
    }

    /** 将一整包 samples 转为 1 字节应用声音标记加 960 字节小端 PCM16。48 kHz 输入每两个采样取均值。 */
    private fun packet(samples: ShortArray): ByteArray {
        val result = ByteArray(1 + SAMPLES * 2)
        result[0] = AUDIO_PLAYBACK.toByte()
        for (i in 0 until SAMPLES) {
            val sample = if (samples.size == SAMPLES) samples[i].toInt() else (samples[i * 2] + samples[i * 2 + 1]) / 2
            result[i * 2 + 1] = sample.toByte()
            result[i * 2 + 2] = (sample shr 8).toByte()
        }
        return result
    }

    private companion object {
        const val RATE = 24_000
        const val SAMPLES = RATE / 50
    }
}
