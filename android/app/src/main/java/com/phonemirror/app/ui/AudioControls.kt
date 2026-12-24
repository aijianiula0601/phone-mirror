package com.phonemirror.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.phonemirror.app.R
import com.phonemirror.app.service.AudioSettings
import com.phonemirror.app.service.MirrorState
import com.phonemirror.app.util.AppLog

/**
 * 首页的「共享声音」开关。activity 是手机页面，savedState 用来接续旋转前的权限申请和说明展开状态。
 * 只在手机用户操作时申请权限。开关始终显示本机保存的偏好，断线或临时暂停不改动它。
 */
internal class AudioControls(private val activity: AppCompatActivity, savedState: Bundle?) {
    private val toggle = activity.findViewById<MaterialSwitch>(R.id.audioSwitch)
    private val details = activity.findViewById<MaterialButton>(R.id.audioDetailsButton)
    private val hint = activity.findViewById<TextView>(R.id.audioHint)
    private val grant = activity.findViewById<MaterialButton>(R.id.audioPermissionButton)
    private val error = activity.findViewById<TextView>(R.id.audioError)
    private var rendering = false
    private var requesting = savedState?.getBoolean(STATE_REQUESTING) == true

    private val permission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (!requesting) return@registerForActivityResult
        requesting = false
        if (allowed && hasPermission()) {
            // 补授权时原开关已经打开，仍需通知服务再试一次。
            save(true)
        } else {
            AppLog.info("手机未授予录音权限，保留原来的声音设置")
            Toast.makeText(activity, R.string.audio_denied, Toast.LENGTH_LONG).show()
            render()
        }
    }

    init {
        showDetails(savedState?.getBoolean(STATE_DETAILS) == true)
        details.setOnClickListener { showDetails(hint.visibility != View.VISIBLE) }
        grant.setOnClickListener { change(true) }
        toggle.setOnCheckedChangeListener { _, checked -> if (!rendering) change(checked) }
    }

    /** 将权限申请和说明状态写入 outState。无返回值，不保存开关副本，重建页面时不重新发起申请。 */
    fun savePending(outState: Bundle) {
        outState.putBoolean(STATE_REQUESTING, requesting)
        outState.putBoolean(STATE_DETAILS, hint.visibility == View.VISIBLE)
    }

    /** 按 expanded 展开或收起简短说明。无返回值，不触碰开关或系统权限。 */
    private fun showDetails(expanded: Boolean) {
        hint.visibility = if (expanded) View.VISIBLE else View.GONE
        details.setText(if (expanded) R.string.audio_details_hide else R.string.audio_details_show)
    }

    /** 检查安卓录音权限。无参数，返回当前是否允许采集应用播放声，不申请权限或使用麦克风。 */
    private fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** 手机用户要把声音设为 enabled。无返回值，允许离线设置，关闭或已有权限时直接保存。 */
    private fun change(enabled: Boolean) {
        if (activity.lifecycle.currentState != Lifecycle.State.RESUMED) {
            render()
            return
        }
        if (!enabled || hasPermission()) {
            requesting = false
            save(enabled)
            return
        }
        // ------------ 首次开启要等授权通过，补授权时保留原开关 ---------------
        render()
        if (requesting) return
        requesting = true
        AppLog.info("------------- 手机申请共享应用播放声 -------------")
        try {
            permission.launch(Manifest.permission.RECORD_AUDIO)
        } catch (failure: RuntimeException) {
            requesting = false
            AppLog.error("无法申请录音权限", failure)
            Toast.makeText(activity, R.string.audio_failed, Toast.LENGTH_SHORT).show()
        }
    }

    /** 将 enabled 写入手机偏好并通知服务。无返回值，操作失败时按实际保存结果刷新开关。 */
    private fun save(enabled: Boolean) {
        try {
            AudioSettings.setEnabled(activity, enabled)
        } catch (failure: RuntimeException) {
            AppLog.error("手机无法更改声音共享", failure)
            Toast.makeText(activity, R.string.audio_failed, Toast.LENGTH_SHORT).show()
        }
        render()
    }

    /** 同步保存的开关及异常提示。无参数、无返回值。程序刷新不触发授权，权限丢失时仅显示补授权入口。 */
    fun render() {
        val enabled = AudioSettings.enabled(activity)
        val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val needsGrant = supported && enabled && !hasPermission()
        rendering = true
        toggle.isChecked = enabled
        rendering = false
        toggle.isEnabled = supported || enabled
        grant.visibility = if (needsGrant) View.VISIBLE else View.GONE
        val message = when {
            !supported -> activity.getString(R.string.audio_unsupported)
            !enabled || needsGrant -> ""
            MirrorState.recoveryId != null -> activity.getString(R.string.audio_restore)
            !MirrorState.clientConnected -> ""
            MirrorState.audioSessionId == null -> activity.getString(R.string.audio_update)
            else -> MirrorState.audioError
        }
        error.text = message
        error.visibility = if (message.isBlank()) View.GONE else View.VISIBLE
    }

    private companion object {
        const val STATE_REQUESTING = "requestingAudioPermission"
        const val STATE_DETAILS = "audioDetailsExpanded"
    }
}
