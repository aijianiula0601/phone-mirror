package com.phonemirror.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.google.android.material.materialswitch.MaterialSwitch
import com.phonemirror.app.R
import com.phonemirror.app.service.MirrorService
import com.phonemirror.app.service.MirrorState
import com.phonemirror.app.util.AppLog

/**
 * 首页的「共享声音」开关。activity 是手机页面，savedState 用于旋转后接收同一次录音权限申请的结果。
 * 默认关闭，只有手机用户授权后才能共享应用播放声。服务回报的实际状态才算生效。
 */
internal class AudioControls(private val activity: AppCompatActivity, savedState: Bundle?) : DefaultLifecycleObserver {
    private val toggle = activity.findViewById<MaterialSwitch>(R.id.audioSwitch)
    private val hint = activity.findViewById<TextView>(R.id.audioHint)
    private val error = activity.findViewById<TextView>(R.id.audioError)
    private var rendering = false
    private var pendingId = savedState?.getString(STATE_SESSION)
    private var granted = false

    private val sessionId: String?
        get() = if (MirrorState.running && MirrorState.clientConnected) MirrorState.audioSessionId else null
    private val playbackAvailable: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && MirrorState.recoveryId == null

    private val permission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) {
            granted = true
            applyPermission()
        } else {
            if (pendingId != null && pendingId == sessionId) {
                AppLog.info("手机未允许录音，共享声音保持关闭")
                Toast.makeText(activity, R.string.audio_denied, Toast.LENGTH_LONG).show()
            }
            pendingId = null
            render()
        }
    }

    init {
        activity.lifecycle.addObserver(this)
        toggle.setOnCheckedChangeListener { _, checked -> if (!rendering) change(checked) }
    }

    /** 保存未完成的申请到 outState。无返回值，不保存开关状态，不能凭历史权限自动打开声音。 */
    fun savePending(outState: Bundle) {
        outState.putString(STATE_SESSION, pendingId)
    }

    /** 参数 owner 是首页，无返回值。权限结果仅在手机页面回到前台后确认。 */
    override fun onResume(owner: LifecycleOwner) {
        applyPermission()
    }

    /** 处理手机上的开关。enabled 为目标状态，无返回值。关闭时立即停传，无须再次授权。 */
    private fun change(enabled: Boolean) {
        val id = sessionId
        // ------------ 先恢复真实状态，不能在授权前显示正在采集 ---------------
        render()
        if (id == null || activity.lifecycle.currentState != Lifecycle.State.RESUMED) return
        if (!enabled) {
            submit(id, false)
            return
        }
        if (!playbackAvailable || pendingId != null) return
        pendingId = id
        AppLog.info("------------- 手机申请共享应用播放声 -------------")
        try {
            permission.launch(Manifest.permission.RECORD_AUDIO)
        } catch (failure: RuntimeException) {
            pendingId = null
            AppLog.error("无法申请录音权限", failure)
            Toast.makeText(activity, R.string.audio_failed, Toast.LENGTH_SHORT).show()
        }
    }

    /** 只处理当前连接的手机授权。无参数、无返回值，等待页面回到前台，不得扩大用户确认的来源范围。 */
    private fun applyPermission() {
        if (!granted || activity.lifecycle.currentState != Lifecycle.State.RESUMED) return
        granted = false
        val id = pendingId ?: return
        pendingId = null
        if (playbackAvailable && ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            submit(id, true)
        }
    }

    /** 向服务提交连接 id 和开关 enabled。无返回值，会话变化后作废旧请求，失败时保留原开关状态。 */
    private fun submit(id: String, enabled: Boolean) {
        if (id != sessionId || enabled == MirrorState.audioEnabled) return
        try {
            activity.startService(Intent(activity, MirrorService::class.java).apply {
                action = MirrorService.ACTION_AUDIO
                putExtra(MirrorService.EXTRA_AUDIO_SESSION, id)
                putExtra(MirrorService.EXTRA_AUDIO_ENABLED, enabled)
            })
            AppLog.info("------------- 手机调整应用声音开关 ${enabled} -------------")
        } catch (failure: RuntimeException) {
            AppLog.error("手机无法更改声音共享", failure)
            Toast.makeText(activity, R.string.audio_failed, Toast.LENGTH_SHORT).show()
        }
    }

    /** 同步实际开关及说明。无参数、无返回值。没有系统录屏时禁用，程序刷新不触发授权。 */
    fun render() {
        val connected = sessionId != null
        rendering = true
        toggle.isChecked = connected && MirrorState.audioEnabled
        rendering = false
        toggle.isEnabled = connected && (playbackAvailable || toggle.isChecked)
        val message = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q -> R.string.audio_unsupported
            MirrorState.recoveryId != null -> R.string.audio_restore
            !MirrorState.clientConnected -> R.string.audio_wait
            !connected -> R.string.audio_update
            else -> R.string.audio_connected
        }
        hint.setText(message)
        error.text = MirrorState.audioError
        error.visibility = if (connected && error.text.isNotBlank()) View.VISIBLE else View.GONE
    }

    private companion object {
        const val STATE_SESSION = "pendingAudioSession"
    }
}
