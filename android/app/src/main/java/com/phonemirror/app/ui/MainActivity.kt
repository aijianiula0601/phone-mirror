package com.phonemirror.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.phonemirror.app.R
import com.phonemirror.app.control.MirrorAccessibilityService
import com.phonemirror.app.net.NetAddresses
import com.phonemirror.app.service.CodeStore
import com.phonemirror.app.service.MirrorService
import com.phonemirror.app.service.MirrorState
import com.phonemirror.app.service.PermanentStandby
import com.phonemirror.app.service.ReconnectSettings
import com.phonemirror.app.service.ShareSession
import com.phonemirror.app.util.AppLog

/**
 * 手镜首页。
 * 功能：显示固定验证码，带着用户两步走：先允许电脑操作手机，再开始投屏。
 * 注意：验证码由 CodeStore 保管，这个页面只负责显示和开始/停止。
 */
class MainActivity : AppCompatActivity() {
    private lateinit var errorText: TextView
    private lateinit var codeText: TextView
    private lateinit var ipText: TextView
    private lateinit var accessibilityText: TextView
    private lateinit var guideGroup: View
    private lateinit var toggleButton: MaterialButton
    private lateinit var shareHint: TextView
    private lateinit var restoreFramesButton: MaterialButton
    private lateinit var reconnectButton: MaterialButton
    private lateinit var audioControls: AudioControls
    private var reconnectDialog: AlertDialog? = null
    private var shareModeDialog: AlertDialog? = null
    private val reconnectTick = Runnable { renderReconnectButton() }
    private var stopListen: (() -> Unit)? = null

    /** 首次从设置开启永久待机时，等用户选完共享范围才保存该选项。 */
    private var pendingPermanent = false
    private var pendingRecoveryId: String? = null

    /** 首次确认才能启动共享。接续期间取消确认不改变连接，过期的授权结果不允许另开会话。 */
    private val projectionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val recoveryId = pendingRecoveryId
        pendingRecoveryId = null
        val data = result.data
        if (result.resultCode != RESULT_OK || data == null) {
            pendingPermanent = false
            if (recoveryId == null) MirrorState.lastError = "已取消录屏，投屏未开始"
            render()
            return@registerForActivityResult
        }
        if (!ensureAccessibility()) return@registerForActivityResult
        if (recoveryId == null) {
            startSharing(data)
        } else if (MirrorState.running && MirrorState.recoveryId == recoveryId) {
            startService(Intent(this, MirrorService::class.java).apply {
                action = MirrorService.ACTION_RESTORE_FRAMES
                putExtra(MirrorService.EXTRA_RECOVERY_ID, recoveryId)
                putExtra(MirrorService.EXTRA_PROJECTION, data)
            })
        }
    }

    private val pickLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val packages = result.data?.getStringArrayListExtra(AppPickActivity.EXTRA_PACKAGES)
        if (result.resultCode != RESULT_OK || packages.isNullOrEmpty()) {
            pendingPermanent = false
            MirrorState.lastError = "先选择要共享的应用，再开始投屏"
            render()
            return@registerForActivityResult
        }
        ShareSession.chooseApps(packages)
        requestProjection()
    }

    private val notificationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        chooseShareMode()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        audioControls = AudioControls(this, savedInstanceState)
        errorText = findViewById(R.id.errorText)
        codeText = findViewById(R.id.codeText)
        ipText = findViewById(R.id.ipText)
        accessibilityText = findViewById(R.id.accessibilityText)
        guideGroup = findViewById(R.id.guideGroup)
        toggleButton = findViewById(R.id.toggleButton)
        shareHint = findViewById(R.id.shareHint)
        restoreFramesButton = findViewById(R.id.restoreFramesButton)
        restoreFramesButton.setOnClickListener {
            MirrorState.recoveryId?.let { requestProjection(it) }
        }
        reconnectButton = findViewById(R.id.reconnectButton)
        toggleButton.setOnClickListener {
            if (MirrorState.running) stopMirror() else startMirror()
        }
        reconnectButton.setOnClickListener { chooseReconnectDuration() }
        findViewById<MaterialButton>(R.id.accessibilityButton).setOnClickListener {
            openAccessibility()
        }
        findViewById<MaterialButton>(R.id.appInfoButton).setOnClickListener {
            openAppInfo()
        }
        pendingPermanent = savedInstanceState?.getBoolean(STATE_PENDING_PERMANENT) == true
        pendingRecoveryId = savedInstanceState?.getString(STATE_RECOVERY_ID)
        if (savedInstanceState?.getBoolean(STATE_SHARE_MODE_DIALOG) == true) chooseShareMode()
        if (savedInstanceState?.getBoolean(STATE_RECONNECT_DIALOG) == true) chooseReconnectDuration()
        autoStartIfAsked(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        autoStartIfAsked(intent)
    }

    /** 首页可见期间禁止从电脑操作手机设置。无参数和返回值，权限对话框短暂遮挡时仍保留保护。 */
    override fun onStart() {
        MirrorAccessibilityService.phoneSettingsVisible = true
        super.onStart()
        stopListen = MirrorState.listen { render() }
        PermanentStandby.restore(this)
        render()
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    /** 首页完全不可见后恢复电脑操作。无参数和返回值，暂停时仍可能有录音权限弹窗。 */
    override fun onStop() {
        stopListen?.invoke()
        stopListen = null
        reconnectButton.removeCallbacks(reconnectTick)
        super.onStop()
        MirrorAccessibilityService.phoneSettingsVisible = false
    }

    /** 把当前选择步骤写入 outState。无返回值；旋转或进程重建后仍须由用户确认共享范围。 */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_RECONNECT_DIALOG, reconnectDialog?.isShowing == true)
        outState.putBoolean(STATE_SHARE_MODE_DIALOG, shareModeDialog?.isShowing == true)
        outState.putBoolean(STATE_PENDING_PERMANENT, pendingPermanent)
        outState.putString(STATE_RECOVERY_ID, pendingRecoveryId)
        audioControls.savePending(outState)
    }

    /** 释放绑定到当前页面窗口的设置弹窗。无参数、无返回值，页面重建后使用新窗口。 */
    override fun onDestroy() {
        reconnectDialog?.dismiss()
        shareModeDialog?.dismiss()
        super.onDestroy()
    }

    /**
     * 从「投屏停了」那条通知点进来时，重新选择共享方式。
     * 参数 intent 是打开这个页面的那一次请求。用过之后把标记去掉，避免旋转屏幕又弹一次。
     */
    private fun autoStartIfAsked(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_AUTO_START, false) != true) return
        intent.removeExtra(EXTRA_AUTO_START)
        if (!MirrorState.running) startMirror()
    }

    /** 申请通知权限并选择共享范围。enablePermanent 表示首次开启永久待机，无返回值，取消时保留原时限。 */
    private fun startMirror(enablePermanent: Boolean = false) {
        pendingPermanent = enablePermanent
        if (!enablePermanent && ReconnectSettings.minutes(this) != ReconnectSettings.PERMANENT && NetAddresses.preferredIpv4() == null) {
            MirrorState.lastError = "没连上 Wi-Fi，先和 Mac 连同一个网络"
            render()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        chooseShareMode()
    }

    /**
     * 先给出两个选择：共享某些应用，或共享整个屏幕。
     * 共享某些应用放在前面。选它才进入选应用页，而且可以勾多个。
     */
    private fun chooseShareMode() {
        shareModeDialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.share_mode_title))
            .setItems(
                arrayOf(getString(R.string.share_some_apps), getString(R.string.share_whole_screen)),
            ) { _, which ->
                if (ensureAccessibility()) {
                    if (which == 0) {
                        pickLauncher.launch(Intent(this, AppPickActivity::class.java))
                    } else {
                        ShareSession.chooseAll()
                        requestProjection()
                    }
                }
            }
            .setNegativeButton(R.string.share_cancel) { _, _ -> pendingPermanent = false }
            .setOnCancelListener { pendingPermanent = false }
            .setOnDismissListener { shareModeDialog = null }
            .show()
    }

    /** 没打开允许电脑操作时，截不了屏，也不能认出当前应用。 */
    private fun ensureAccessibility(): Boolean {
        if (MirrorAccessibilityService.isEnabled(this)) return true
        pendingPermanent = false
        MirrorState.lastError = "先打开「允许电脑操作」，才能开始共享"
        render()
        return false
    }

    /**
     * 请求一次系统录屏授权。recoveryId 仅用于恢复原会话的高帧率，为空时表示首次开始。无返回值。
     * 手势坐标以整个屏幕为准，Android 14 起要求采集主屏；指定应用仍由手镜按名单遮挡。
     */
    private fun requestProjection(recoveryId: String? = null) {
        pendingRecoveryId = recoveryId
        val manager = getSystemService(MediaProjectionManager::class.java)
        try {
            val request = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else {
                manager.createScreenCaptureIntent()
            }
            projectionLauncher.launch(request)
        } catch (error: RuntimeException) {
            AppLog.error("请求系统录屏失败", error)
            pendingRecoveryId = null
            pendingPermanent = false
            MirrorState.lastError = "无法申请系统录屏，请稍后重试"
            render()
        }
    }

    /** 启动已选择范围的投屏。参数 projection 是一次性授权。无返回值，不保存录屏凭据。 */
    private fun startSharing(projection: Intent) {
        if (!ShareSession.shareAll && ShareSession.packages.isEmpty()) {
            MirrorState.lastError = "请重新选择共享范围"
            render()
            return
        }
        if (pendingPermanent) {
            ReconnectSettings.setMinutes(this, ReconnectSettings.PERMANENT)
            pendingPermanent = false
        }
        val serviceIntent = Intent(this, MirrorService::class.java).apply {
            putStringArrayListExtra(MirrorService.EXTRA_PACKAGES, ShareSession.packages)
            putExtra(MirrorService.EXTRA_SHARE_ALL, ShareSession.shareAll)
            putExtra(MirrorService.EXTRA_PROJECTION, projection)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
        AppLog.info("------------- 已按所选方式开始共享 -------------")
    }

    /** 通知服务停止。服务没在跑时什么都不做。 */
    private fun stopMirror() {
        if (!MirrorState.running) return
        startService(Intent(this, MirrorService::class.java).setAction(MirrorService.ACTION_STOP))
    }

    /**
     * 打开重连时限选择框，选中后保存并刷新首页。无参数、无返回值。
     * 当前没有投屏时，选择「永久」会直接进入共享范围选择。取消选择会保留原有时限。
     */
    private fun chooseReconnectDuration() {
        val options = ReconnectSettings.durations
        val selected = options.indexOf(ReconnectSettings.minutes(this))
        reconnectDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.reconnect_title)
            .setSingleChoiceItems(options.map(::durationLabel).toTypedArray(), selected) { dialog, index ->
                val minutes = options[index]
                if (minutes == ReconnectSettings.PERMANENT && !MirrorState.running) {
                    dialog.dismiss()
                    startMirror(enablePermanent = true)
                } else {
                    if (minutes != ReconnectSettings.PERMANENT) PermanentStandby.clear(this)
                    ReconnectSettings.setMinutes(this, minutes)
                    render()
                }
            }
            .setPositiveButton(R.string.reconnect_done, null)
            .setOnDismissListener { reconnectDialog = null }
            .show()
    }

    /** 将设置值 minutes 转为按钮或选项文字；0 显示关闭，永久待机显示「永久」。 */
    private fun durationLabel(minutes: Int): String {
        return when (minutes) {
            0 -> getString(R.string.reconnect_off)
            ReconnectSettings.PERMANENT -> getString(R.string.reconnect_permanent)
            else -> getString(R.string.reconnect_minutes, minutes)
        }
    }

    /**
     * 打开系统的「辅助功能」页面，用户在里面找到「手镜」把开关打开。
     * 系统不让普通应用直接跳到某个应用的开关页，所以只能到这一层。
     */
    private fun openAccessibility() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    /** 打开系统里「手镜」的应用信息页，右上角三个点里有「允许受限制的设置」。 */
    private fun openAppInfo() {
        val detail = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        startActivity(detail)
    }

    /** 按当前状态刷新验证码、IP、两步的说明和按钮。 */
    private fun render() {
        renderReconnectButton()
        audioControls.render()
        val error = MirrorState.lastError
        errorText.text = error
        errorText.visibility = if (error.isBlank()) View.GONE else View.VISIBLE
        val allowed = MirrorAccessibilityService.isEnabled(this)
        accessibilityText.text = if (allowed) "已打开，电脑可以操作这台手机" else "请先打开，才能开始投屏"
        accessibilityText.setTextColor(getColor(if (allowed) R.color.ok else R.color.warning))
        guideGroup.visibility = if (allowed) View.GONE else View.VISIBLE
        codeText.text = formatCode(CodeStore.code(this))
        val recovering = MirrorState.running && MirrorState.recoveryId != null
        shareHint.setText(if (recovering) R.string.recovery_hint else R.string.step2_hint)
        restoreFramesButton.visibility = if (recovering) View.VISIBLE else View.GONE
        if (!MirrorState.running) {
            val ip = NetAddresses.preferredIpv4()
            ipText.text = if (ip == null) "还没连上 Wi-Fi" else "本机 IP $ip"
            toggleButton.text = getString(R.string.start)
            return
        }
        val port = if (MirrorState.port > 0) ":${MirrorState.port}" else ""
        ipText.text = if (MirrorState.host.isEmpty()) "等待 Wi-Fi" else "Mac 找不到手机时，手动填 ${MirrorState.host}$port"
        toggleButton.text = getString(R.string.stop)
    }

    /**
     * 刷新重连按钮。无参数、无返回值。等待重连时显示分秒，其余时间显示设定的时长。
     * 按服务的单调时钟截止时间计算，回到前台会直接显示正确的剩余时间。
     */
    private fun renderReconnectButton() {
        reconnectButton.removeCallbacks(reconnectTick)
        val remaining = MirrorState.reconnectDeadlineElapsed - SystemClock.elapsedRealtime()
        val label = if (remaining > 0) {
            // 不足一秒按一秒显示，下一次刷新对齐数字变化的时刻。
            val seconds = (remaining + 999) / 1000
            if (stopListen != null) reconnectButton.postDelayed(reconnectTick, (remaining - 1) % 1000 + 1)
            getString(R.string.reconnect_countdown, seconds / 60, seconds % 60)
        } else {
            durationLabel(ReconnectSettings.minutes(this))
        }
        reconnectButton.text = getString(R.string.reconnect_setting, label)
    }

    /** 6 位验证码显示成 123 456，方便念。实际连接不用空格。 */
    private fun formatCode(code: String): String {
        return code.substring(0, 3) + " " + code.substring(3)
    }

    companion object {
        const val EXTRA_AUTO_START = "autoStart"
        private const val STATE_RECONNECT_DIALOG = "reconnectDialog"
        private const val STATE_SHARE_MODE_DIALOG = "shareModeDialog"
        private const val STATE_PENDING_PERMANENT = "pendingPermanent"
        private const val STATE_RECOVERY_ID = "recoveryId"
    }
}
