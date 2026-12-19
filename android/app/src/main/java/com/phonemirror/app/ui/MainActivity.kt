package com.phonemirror.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.phonemirror.app.R
import com.phonemirror.app.control.MirrorAccessibilityService
import com.phonemirror.app.net.NetAddresses
import com.phonemirror.app.service.CodeStore
import com.phonemirror.app.service.MirrorService
import com.phonemirror.app.service.MirrorState

/**
 * 手镜首页。
 * 功能：显示固定验证码，带着用户两步走：先允许电脑操作手机，再开始投屏。
 * 注意：验证码由 CodeStore 保管，这个页面只负责显示和开始/停止。
 */
class MainActivity : AppCompatActivity() {
    private lateinit var statusText: TextView
    private lateinit var codeText: TextView
    private lateinit var ipText: TextView
    private lateinit var accessibilityText: TextView
    private lateinit var guideGroup: View
    private lateinit var toggleButton: MaterialButton
    private var stopListen: (() -> Unit)? = null

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode != RESULT_OK || data == null) {
            MirrorState.lastError = "你取消了录屏授权，再点一次开始"
            render()
            return@registerForActivityResult
        }
        val serviceIntent = Intent(this, MirrorService::class.java).apply {
            putExtra(MirrorService.EXTRA_RESULT_CODE, result.resultCode)
            putExtra(MirrorService.EXTRA_DATA, data)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
    }

    private val notificationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        launchCapture()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        statusText = findViewById(R.id.statusText)
        codeText = findViewById(R.id.codeText)
        ipText = findViewById(R.id.ipText)
        accessibilityText = findViewById(R.id.accessibilityText)
        guideGroup = findViewById(R.id.guideGroup)
        toggleButton = findViewById(R.id.toggleButton)
        toggleButton.setOnClickListener {
            if (MirrorState.running) stopMirror() else startMirror()
        }
        findViewById<MaterialButton>(R.id.accessibilityButton).setOnClickListener {
            openAccessibility()
        }
        findViewById<MaterialButton>(R.id.appInfoButton).setOnClickListener {
            openAppInfo()
        }
        autoStartIfAsked(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        autoStartIfAsked(intent)
    }

    override fun onStart() {
        super.onStart()
        stopListen = MirrorState.listen { render() }
        render()
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onStop() {
        stopListen?.invoke()
        stopListen = null
        super.onStop()
    }

    /**
     * 从「投屏停了」那条通知点进来时，直接弹出录屏确认。
     * 参数 intent 是打开这个页面的那一次请求。用过之后把标记去掉，避免旋转屏幕又弹一次。
     */
    private fun autoStartIfAsked(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_AUTO_START, false) != true) return
        intent.removeExtra(EXTRA_AUTO_START)
        if (!MirrorState.running) startMirror()
    }

    /** 先要通知权限，再弹出系统录屏确认。通知被拒绝也继续，只是通知栏可能不显示。 */
    private fun startMirror() {
        if (NetAddresses.preferredIpv4() == null) {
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
        launchCapture()
    }

    /**
     * 弹出系统的录屏确认框。用户点允许之后，结果会回到 captureLauncher。
     * Android 14 起直接指定录整个屏幕，省掉「单个应用 / 整个屏幕」那一步选择。
     */
    private fun launchCapture() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val request = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        captureLauncher.launch(request)
    }

    /** 通知服务停止。服务没在跑时什么都不做。 */
    private fun stopMirror() {
        if (!MirrorState.running) return
        startService(Intent(this, MirrorService::class.java).setAction(MirrorService.ACTION_STOP))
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
        val allowed = MirrorAccessibilityService.isEnabled(this)
        accessibilityText.text = if (allowed) "已打开，电脑可以操作这台手机" else "还没打开，现在电脑只能看，不能点"
        accessibilityText.setTextColor(getColor(if (allowed) R.color.ok else R.color.warning))
        guideGroup.visibility = if (allowed) View.GONE else View.VISIBLE
        codeText.text = formatCode(CodeStore.code(this))
        if (!MirrorState.running) {
            val ip = NetAddresses.preferredIpv4()
            ipText.text = if (ip == null) "还没连上 Wi-Fi" else "本机 IP $ip"
            toggleButton.text = getString(R.string.start)
            statusText.text = MirrorState.lastError.ifBlank { "按下面两步做，然后在 Mac 上输入验证码" }
            return
        }
        val port = if (MirrorState.port > 0) ":${MirrorState.port}" else ""
        ipText.text = "Mac 找不到手机时，手动填 ${MirrorState.host}$port"
        toggleButton.text = getString(R.string.stop)
        statusText.text = if (MirrorState.clientConnected) "电脑已连上" else "正在等 Mac 连接"
    }

    /** 6 位验证码显示成 123 456，方便念。实际连接不用空格。 */
    private fun formatCode(code: String): String {
        return code.substring(0, 3) + " " + code.substring(3)
    }

    companion object {
        const val EXTRA_AUTO_START = "autoStart"
    }
}
