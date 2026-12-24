package com.phonemirror.app.service

import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.database.ContentObserver
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import androidx.core.app.NotificationCompat
import androidx.core.content.IntentCompat
import com.phonemirror.app.R
import com.phonemirror.app.capture.DisplaySize
import com.phonemirror.app.capture.FrameCapturer
import com.phonemirror.app.capture.ScreenCapturer
import com.phonemirror.app.capture.ScreenshotCapturer
import com.phonemirror.app.control.MirrorAccessibilityService
import com.phonemirror.app.control.ScreenBrightness
import com.phonemirror.app.files.FileReceiver
import com.phonemirror.app.net.ControlServer
import com.phonemirror.app.net.DisplayStatus
import com.phonemirror.app.net.DiscoveryResponder
import com.phonemirror.app.net.NetAddresses
import com.phonemirror.app.privacy.BankGuard
import com.phonemirror.app.ui.MainActivity
import com.phonemirror.app.util.AppLog
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 投屏前台服务。
 * 功能：用户手动开始后，在局域网内验证 Mac 并共享已授权的手机画面。
 * 注意：主动锁屏与 Mac 主动断开共用重连时限，贴耳临时熄屏只暂停画面与操作。
 */
class MirrorService : Service() {
    private val closed = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var capturer: ScreenCapturer? = null
    @Volatile private var server: ControlServer? = null
    private val sound = AudioSharing(this, ::refreshNotification)
    private var discovery: DiscoveryResponder? = null
    /** Mac 上现在定的亮度百分比。null 是没定，用手机自己的亮度。电脑一断开就回到 null。 */
    @Volatile private var brightnessWanted: Int? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var cpuLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var autoHomed = false
    /** 这次是不是要共享整个屏幕。 */
    private var shareAll = false
    private val power by lazy { getSystemService(PowerManager::class.java) }
    private val displays by lazy { getSystemService(DisplayManager::class.java) }
    @Volatile private var displayOn = false
    private val keyguard by lazy { getSystemService(KeyguardManager::class.java) }
    @Volatile private var window = ReconnectWindow(SystemClock::elapsedRealtime)
    private var stopSettingsListener: (() -> Unit)? = null
    private val checkDeadline = Runnable { updateSession() }
    private var watchingNetwork = false
    private val networkChanges = object : ConnectivityManager.NetworkCallback() {
        /** 局域网地址变化时刷新首页。参数由系统提供，无返回值；套接字监听所有本机地址，可继续使用。 */
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = updateHost()

        /** 网络失去时重新选取可用地址。参数 network 是刚失去的网络，无返回值。 */
        override fun onLost(network: Network) = updateHost()
    }

    /** 系统退出交互状态时处理锁屏。贴耳遮住距离传感器只会关闭显示器，不触发断开。 */
    private val screenOffReceiver = object : BroadcastReceiver() {
        /** 参数 context、intent 为系统广播，无返回值；使正在编码的旧帧失效。 */
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) handleScreenLock()
            refreshDisplay()
        }
    }
    /** 贴耳熄屏有时只会改变显示器状态，不发送熄屏广播；只监视用于截屏的主显示器。 */
    private val displayListener = object : DisplayManager.DisplayListener {
        /** 主显示器出现时读取状态；参数 displayId 是系统分配的编号，无返回值。 */
        override fun onDisplayAdded(displayId: Int) = onDisplayChanged(displayId)

        /** 主显示器移除后立即停止向电脑发送画面。参数 displayId 为被移除的显示器。 */
        override fun onDisplayRemoved(displayId: Int) = onDisplayChanged(displayId)

        /** 参数 displayId 为发生变化的显示器；只在主屏亮灭变化时丢弃旧截图。 */
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || closed.get()) return
            val on = displays.getDisplay(displayId)?.state == Display.STATE_ON
            if (on == displayOn) return
            displayOn = on
            refreshDisplay()
        }
    }

    /** 主动撤销辅助功能会立即结束本轮授权；系统短暂重绑且设置仍开启时可继续等待。 */
    private val accessObserver = object : ContentObserver(mainHandler) {
        /** 参数 selfChange 来自系统设置通知；只检查本应用的授权状态。 */
        override fun onChange(selfChange: Boolean) {
            if (!closed.get() && !MirrorAccessibilityService.isEnabled(this@MirrorService)) {
                PermanentStandby.clear(this@MirrorService)
                shutdown("手机已关闭「允许电脑操作」，投屏已停止")
            }
        }
    }

    private var screenOffRegistered = false

    override fun onBind(intent: Intent?): IBinder? = null

    /** 处理页面开始、显式停止和系统恢复。参数由系统提供，服务运行时返回可重建标志；重建只接受持久授权。 */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            PermanentStandby.clear(this)
            shutdown()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_RESTORE_FRAMES || intent?.action == ACTION_AUDIO) {
            // 系统授权页可能晚于用户停止操作返回，不能凭旧结果重新启动投屏。
            if (!MirrorState.running || closed.get()) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            if (intent.action == ACTION_AUDIO) changeAudio(intent) else restoreFrames(intent)
            return if (MirrorState.running) START_STICKY else START_NOT_STICKY
        }
        if (MirrorState.running && !closed.get()) {
            AppLog.info("已经在投屏，忽略重复开始")
            return START_STICKY
        }
        val start = when {
            intent == null || intent.action == ACTION_RESTORE -> PermanentStandby.read(this)
            intent.hasExtra(EXTRA_PROJECTION) -> intent
            else -> null
        }
        if (start == null) {
            shutdown()
            return START_NOT_STICKY
        }
        try {
            // ------------ 只有手机本次确认录屏时才启用录屏服务类型 ---------------
            startAsForeground(start.hasExtra(EXTRA_PROJECTION))
            begin(start)
        } catch (error: RuntimeException) {
            AppLog.error("无法启动投屏服务", error)
            shutdown("无法启动投屏，请重新确认授权")
        }
        // 用户可能在同一次服务运行时改成永久；即使收到系统的空 Intent 也必须重新核对授权。
        return if (MirrorState.running) START_STICKY else START_NOT_STICKY
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    /** 屏幕旋转、折叠、展开时系统会来通知，这时让画面跟上新尺寸。 */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        capturer?.refresh()
    }

    /**
     * 真正开始投屏。
     * 参数 intent 里带着这次要共享整个屏幕，还是只共享某些应用。
     */
    private fun begin(intent: Intent) {
        val host = NetAddresses.preferredIpv4()
        val permanent = ReconnectSettings.minutes(this) == ReconnectSettings.PERMANENT
        if (host == null && !permanent) {
            shutdown("没找到 Wi-Fi 地址，先和 Mac 连同一个网络")
            return
        }
        shareAll = intent.getBooleanExtra(EXTRA_SHARE_ALL, ShareSession.shareAll)
        val shared = intent.getStringArrayListExtra(EXTRA_PACKAGES) ?: ShareSession.packages
        if (!shareAll && shared.isEmpty()) {
            shutdown("没有选择要共享的应用")
            return
        }
        if (!MirrorAccessibilityService.isEnabled(this)) {
            PermanentStandby.clear(this)
            shutdown("手机已关闭「允许电脑操作」，投屏已停止")
            return
        }
        // ------------ 取出固定验证码并开始投屏 ---------------
        val code = CodeStore.code(this)
        closed.set(false)
        val session = ReconnectWindow(SystemClock::elapsedRealtime)
        window = session
        stopSettingsListener = ReconnectSettings.listen(this) {
            val minutes = ReconnectSettings.minutes(this)
            session.configure(minutes)
            if (minutes == ReconnectSettings.PERMANENT && session.available()) {
                PermanentStandby.save(this, shareAll, shared)
            } else {
                PermanentStandby.clear(this)
            }
            updateSession()
        }
        session.configure(ReconnectSettings.minutes(this))
        autoHomed = false
        MirrorState.running = true
        MirrorState.host = host.orEmpty()
        MirrorState.port = 0
        MirrorState.reconnectDeadlineElapsed = 0
        MirrorState.clientConnected = false
        MirrorState.lastError = ""
        MirrorState.publish()
        AppLog.info("------------- 开始投屏 -------------")
        getSystemService(NotificationManager::class.java).cancel(RESTART_NOTIF_ID)
        acquireLocks()
        ScreenBrightness.restoreIfHeld(this)
        FileReceiver.clearOld(this)
        BankGuard.setShareAll(shareAll)
        BankGuard.setSharedApps(shared)
        BankGuard.prepare(this)
        try {
            replaceCapturer(createCapturer(intent.takeIf { it.hasExtra(EXTRA_PROJECTION) }))
            val controlServer = ControlServer(
                code = code,
                sizeProvider = { DisplaySize.realPixels(this) },
                files = FileReceiver(this),
                onBrightness = { level -> onBrightnessRequested(level) },
                authorize = { resume, prepare, connectionOpen ->
                    // 检查解锁状态与登记连接须为同一操作，避免旧握手清掉锁屏时刚开始的倒计时。
                    synchronized(session) {
                        when {
                            closed.get() || !connectionOpen() || !session.available() -> session.endReason ?: "连接已结束"
                            !session.recovering && !session.allowsLockedConnection() && !screenUnlocked() -> "请先在手机上亮屏并解锁，再连接"
                            !session.recovering && MirrorAccessibilityService.instance == null &&
                                !(session.allowsLockedConnection() && MirrorAccessibilityService.isEnabled(this)) -> "请在手机上打开「允许电脑操作」"
                            prepare -> if (session.propose()) null else "已有投屏会话，请从原电脑恢复"
                            !session.connect(resume) -> session.endReason ?: "原连接凭证不匹配，请在手机上重新开始投屏"
                            else -> {
                                mainHandler.post { if (window === session) updateSession() }
                                null
                            }
                        }
                    }
                },
                sessionInfo = session::sessionInfo,
                displayStatus = { if (session.connected) screenStatus() else DisplayStatus.NO_ACCESS },
                onCaptureChanged = { capturer?.refresh() },
                onAudioChanged = {
                    // 网络线程可能持有当前连接的锁，录音与前台通知统一交给主线程。
                    mainHandler.post {
                        if (window === session && !closed.get()) {
                            server?.let { sound.sync(it, (capturer as? FrameCapturer)?.projection) }
                        }
                    }
                },
                onSessionEnded = { intentional ->
                    val changed = session.waitForReconnect("电脑已主动断开，请在手机上重新开始投屏", intentional)
                    if (changed) {
                        AppLog.info(if (intentional) "电脑已主动断开" else "网络中断，等待原电脑恢复会话")
                    }
                    if (window === session && !closed.get()) {
                        onBrightnessRequested(null)
                        if (changed) mainHandler.post { if (window === session) updateSession() }
                    }
                },
            )
            MirrorAccessibilityService.inputSession = controlServer::inputSession
            MirrorAccessibilityService.onWindowChanged = ::refreshDisplay
            registerScreenOff()
            server = controlServer
            BankGuard.onChanged = { controlServer.refreshPrivacy() }
            val port = controlServer.start()
            MirrorState.port = port
            MirrorState.publish()
            val responder = DiscoveryResponder(code) { if (session.available() && NetAddresses.preferredIpv4() != null) controlServer.port else 0 }
            responder.start()
            discovery = responder
            MirrorAccessibilityService.onAvailabilityChanged = { onControlAvailabilityChanged() }
            // ------------ 局域网可晚于开机或授权就绪，保留待机并更新显示的地址 ---------------
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
            getSystemService(ConnectivityManager::class.java).registerNetworkCallback(request, networkChanges, mainHandler)
            watchingNetwork = true
            if (permanent) PermanentStandby.save(this, shareAll, shared)
            AppLog.info("------------- 验证码已就绪，等待 Mac -------------")
        } catch (error: Exception) {
            AppLog.error("投屏启动失败", error)
            shutdown("投屏启动失败：${error.message ?: "未知原因"}")
        }
    }

    /**
     * 用参数 intent 中的新授权创建连续采集器。仅锁屏接续和恢复永久待机时传 null。
     * 返回值沿用原连接的权限检查，禁止保存或重放系统录屏许可。
     */
    private fun createCapturer(intent: Intent?): ScreenCapturer {
        val epoch = { server?.captureEpoch() }
        val send: (Long, ByteArray) -> Unit = { token, jpeg ->
            BankGuard.syncFromAccessibility()
            server?.offerFrame(token, jpeg)
        }
        val resize: (Int, Int) -> Unit = { width, height -> server?.sendScreen(width, height) }
        if (intent == null) {
            return ScreenshotCapturer(this, epoch, send, { server?.captureFailed(it) }, resize)
        }
        // ------------ 录屏许可只在本轮使用，系统恢复永久待机时不会重放 ---------------
        val data = requireNotNull(IntentCompat.getParcelableExtra(intent, EXTRA_PROJECTION, Intent::class.java))
        val manager = getSystemService(MediaProjectionManager::class.java)
        val current = checkNotNull(manager.getMediaProjection(Activity.RESULT_OK, data))
        return FrameCapturer(this, current, epoch, send, resize, ::onProjectionEnded)
    }

    /**
     * 在主线程切换到 next，保留原连接、共享范围、亮度和重连时限。无返回值。
     * 先让旧帧和在途回调失效。开机时辅助功能可能尚未绑定，绑定后再开始接续截图。
     */
    private fun replaceCapturer(next: ScreenCapturer) {
        val previous = capturer
        capturer = null
        server?.refreshPrivacy()
        previous?.stop()
        capturer = next
        val recovering = next is ScreenshotCapturer
        val awaitingAccess = recovering && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && MirrorAccessibilityService.instance == null
        check(awaitingAccess || next.start()) { "无法采集画面，请检查「允许电脑操作」" }
        MirrorState.recoveryId = if (recovering) UUID.randomUUID().toString() else null
        MirrorState.lastError = ""
        server?.refreshPrivacy()
        MirrorState.publish()
        AppLog.info(if (recovering) "------------- 辅助功能接续原投屏 -------------" else "------------- 开始连续采集 -------------")
    }

    /**
     * 处理 source 对应的录屏结束。无返回值，只在本轮服务收到当前采集器的回调时执行。
     * Android 不提供停止原因。只在设备已熄屏且仍有辅助功能权限时保留原会话，亮屏停止一律结束共享。
     */
    private fun onProjectionEnded(source: FrameCapturer) {
        if (closed.get() || capturer !== source) return
        val screenOff = !power.isInteractive || (!displayOn && keyguard.isKeyguardLocked)
        if (screenOff) handleScreenLock()
        if (closed.get()) return
        if (screenOff && window.available() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && MirrorAccessibilityService.isEnabled(this)) {
            try {
                // ------------ 录屏已失效，只在重连授权仍有效时准备接续画面 ---------------
                replaceCapturer(createCapturer(null))
                startAsForeground(useProjection = false)
                refreshDisplay()
                return
            } catch (error: RuntimeException) {
                AppLog.error("锁屏后接续画面失败", error)
            }
        }
        PermanentStandby.clear(this)
        shutdown("系统录屏已结束，请在手机上重新开始投屏")
    }

    /** 用 intent 的一次性新许可恢复高帧率。无返回值，过期弹窗不能改变当前会话，申请失败保留接续画面。 */
    private fun restoreFrames(intent: Intent) {
        val id = intent.getStringExtra(EXTRA_RECOVERY_ID) ?: return
        if (id != MirrorState.recoveryId || !window.available() || !screenUnlocked() || !MirrorAccessibilityService.isEnabled(this)) return
        try {
            startAsForeground(useProjection = true)
            replaceCapturer(createCapturer(intent))
            updateSession()
        } catch (error: RuntimeException) {
            AppLog.error("恢复连续录屏失败", error)
            MirrorState.lastError = "暂时无法恢复高帧率，原投屏仍在继续"
            MirrorState.publish()
            try {
                startAsForeground(useProjection = false)
            } catch (failure: RuntimeException) {
                AppLog.error("无法保持投屏前台服务", failure)
                shutdown("无法继续投屏，请重新开始")
            }
        }
    }

    /** 仅处理手机首页发来的 intent。无返回值，旧弹窗、已锁屏和后台请求均不允许开启应用声音。 */
    private fun changeAudio(intent: Intent) {
        val current = server ?: return
        val id = intent.getStringExtra(EXTRA_AUDIO_SESSION) ?: return
        val enabled = intent.getBooleanExtra(EXTRA_AUDIO_ENABLED, false)
        if (enabled && (!window.connected || !screenUnlocked() || !MirrorAccessibilityService.phoneSettingsVisible)) return
        sound.change(current, (capturer as? FrameCapturer)?.projection, id, enabled)
    }

    /** 在主线程更新显示及握手使用的局域网地址。无参数、无返回值，局域网暂时消失时保留前台服务。 */
    private fun updateHost() {
        if (closed.get()) return
        val host = NetAddresses.preferredIpv4().orEmpty()
        if (MirrorState.host != host) {
            MirrorState.host = host
            MirrorState.publish()
            AppLog.info("------------- 局域网地址已更新 ${host.ifEmpty { "等待网络" }} -------------")
        }
    }

    /**
     * Mac 上拖了亮度滑块。记下来并马上照做。
     * 参数 level 是 0 到 100 的百分比，null 表示恢复手机自己的亮度。
     * 成功返回 null，调不了时返回一句给 Mac 看的提示。
     */
    @Synchronized private fun onBrightnessRequested(level: Int?): String? {
        // 与断开恢复串行执行，迟到的调暗指令不能覆盖已经恢复的亮度。
        if (level != null && (closed.get() || !window.connected)) return null
        brightnessWanted = level
        return ScreenBrightness.apply(this, level)
    }

    /** 检查设备能否出画面和接受命令。无参数，只有手机亮屏且系统锁屏已解除时返回 true。 */
    private fun screenUnlocked(): Boolean = displayOn && power.isInteractive && !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked

    /**
     * 按当前重连时限处理锁屏。无参数、无返回值，录屏结束回调和熄屏广播先后顺序不固定。
     * 先撤销原连接权限，再通知电脑退出自动恢复。时限关闭时由正常停止流程断开电脑。
     */
    private fun handleScreenLock() {
        if (closed.get() || !window.onScreenLocked()) return
        AppLog.info("------------- 手机锁屏，按重连时限结束本次连接 -------------")
        if (window.available()) server?.disconnectClient("手机已锁屏，请解锁后重新连接")
        updateSession()
    }

    /** 亮灭屏、解锁和窗口变化后更新共享状态；已连接且本机解锁才恢复亮屏锁，不唤醒或切换手机应用。 */
    private fun refreshDisplay() {
        if (closed.get()) return
        server?.refreshPrivacy()
        if (!window.connected) return
        val lock = wakeLock ?: return
        if (screenUnlocked()) {
            if (!lock.isHeld) lock.acquire()
        } else if (lock.isHeld) {
            lock.release()
        }
    }

    /** 返回手机此刻的显示和输入权限。系统安全锁、密码输入和指定应用外的内容只显示暂停原因。 */
    private fun screenStatus(): DisplayStatus {
        if (!displayOn || !power.isInteractive) return DisplayStatus.SCREEN_OFF
        if (capturer == null) return DisplayStatus.WAITING_FRAME
        val access = MirrorAccessibilityService.instance ?: return DisplayStatus.NO_ACCESS
        if (keyguard.isKeyguardLocked || keyguard.isDeviceLocked) {
            if (!shareAll) return DisplayStatus.APP_LOCK
            if (keyguard.isKeyguardSecure || keyguard.isDeviceLocked) return DisplayStatus.SECURE_LOCK
            if (BankGuard.blocked()) return DisplayStatus.PRIVATE_APP
            return if (access.passwordFocused) DisplayStatus.PASSWORD else DisplayStatus.READ_ONLY_LOCK
        }
        if (BankGuard.blocked()) return DisplayStatus.PRIVATE_APP
        if (access.passwordFocused) return DisplayStatus.PASSWORD
        return if (access.installGuard.blocked) DisplayStatus.INSTALL else DisplayStatus.LIVE
    }

    /** 在主线程发布连接或等待状态并按单调时钟安排到期。过期、设置关闭或手动停止后不能再授权。 */
    private fun updateSession() {
        mainHandler.removeCallbacks(checkDeadline)
        if (closed.get()) return
        if (!window.available()) {
            // 重连时限结束属于正常停止，页面只需恢复按钮；协议仍向电脑返回具体结束原因。
            shutdown()
            return
        }
        val connected = window.connected
        val deadline = window.deadline
        MirrorState.clientConnected = connected
        MirrorState.reconnectDeadlineElapsed = deadline
        MirrorState.publish()
        refreshNotification()
        if (!connected) {
            releaseQuietly { wakeLock?.let { if (it.isHeld) it.release() } }
            if (deadline > 0) {
                val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)
                AppLog.info("------------- 主动断开，等待电脑重连 ${remaining / 1000} 秒 -------------")
                mainHandler.postDelayed(checkDeadline, remaining)
            }
        } else if (connected && screenUnlocked()) {
            wakeLock?.let { if (!it.isHeld) it.acquire() }
            if (!autoHomed) {
                autoHomed = true
                mainHandler.postDelayed({
                    if (!closed.get() && window.connected && screenUnlocked() && MirrorAccessibilityService.foregroundPackage() == packageName) {
                        if (BankGuard.firstShared() == null) MirrorAccessibilityService.home() else openSharedApp()
                    }
                }, 600)
            }
        }
    }

    /** 登记系统熄屏、亮屏和解锁广播；同一次服务只登记一次。 */
    private fun registerScreenOff() {
        if (screenOffRegistered) return
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenOffReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenOffReceiver, filter)
        }
        displays.registerDisplayListener(displayListener, mainHandler)
        displayOn = displays.getDisplay(Display.DEFAULT_DISPLAY)?.state == Display.STATE_ON
        contentResolver.registerContentObserver(Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, accessObserver)
        contentResolver.registerContentObserver(Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED), false, accessObserver)
        screenOffRegistered = true
    }

    /** 停止听锁屏。没登记过就跳过。 */
    private fun unregisterScreenOff() {
        if (!screenOffRegistered) return
        try {
            contentResolver.unregisterContentObserver(accessObserver)
            displays.unregisterDisplayListener(displayListener)
            unregisterReceiver(screenOffReceiver)
        } catch (error: Exception) {
            AppLog.error("取消锁屏监听失败", error)
        }
        screenOffRegistered = false
    }

    /** 打开这次共享名单里的第一个应用，免得电脑一直对着桌面黑屏。打不开就保持现状。 */
    private fun openSharedApp() {
        val packageName = BankGuard.firstShared() ?: return
        val launch = packageManager.getLaunchIntentForPackage(packageName) ?: return
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(launch)
            AppLog.info("------------- 已打开共享应用 -------------")
        } catch (error: Exception) {
            AppLog.error("打开共享应用失败", error)
        }
    }

    /** 投屏过程中「允许电脑操作」被打开或关掉：告诉电脑，并把 Mac 选的亮度补上。 */
    private fun onControlAvailabilityChanged() {
        if (MirrorAccessibilityService.instance == null && !MirrorAccessibilityService.isEnabled(this)) {
            PermanentStandby.clear(this)
            shutdown("手机已关闭「允许电脑操作」，投屏已停止")
            return
        }
        if (MirrorAccessibilityService.instance != null) capturer?.start()
        server?.sendControl(MirrorAccessibilityService.instance != null)
        server?.refreshPrivacy()
        ScreenBrightness.apply(this, brightnessWanted)
        MirrorState.publish()
    }

    /**
     * 停掉投屏并清状态。
     * 参数 error 为空是用户主动停止。offerRestart 为 true 时留一条通知，点它就重新开始。
     * 重复调用只会生效一次。
     */
    private fun shutdown(error: String = "", offerRestart: Boolean = false) {
        if (!closed.compareAndSet(false, true)) return
        AppLog.info("------------- 停止投屏 -------------")
        MirrorAccessibilityService.onWindowChanged = null
        MirrorAccessibilityService.inputSession = null
        MirrorAccessibilityService.onAvailabilityChanged = null
        unregisterScreenOff()
        if (watchingNetwork) {
            getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkChanges)
            watchingNetwork = false
        }
        window.stop(error)
        sound.close()
        stopSettingsListener?.invoke()
        stopSettingsListener = null
        mainHandler.removeCallbacksAndMessages(null)
        BankGuard.onChanged = null
        BankGuard.reset()
        onBrightnessRequested(null)
        try {
            discovery?.close()
        } catch (closeError: Exception) {
            AppLog.error("停止发现失败", closeError)
        }
        discovery = null
        try {
            server?.close(window.endReason.orEmpty().ifBlank { "手机已停止投屏，请在手机上重新开始" })
        } catch (closeError: Exception) {
            AppLog.error("停止连接失败", closeError)
        }
        server = null
        try {
            capturer?.stop()
        } catch (closeError: Exception) {
            AppLog.error("停止采集失败", closeError)
        }
        capturer = null
        releaseLocks()
        MirrorState.reset(error)
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (offerRestart) notifyRestart()
        stopSelf()
    }

    /** 根据 useProjection 声明投屏前台服务类型。无返回值，应用播放声复用录屏，无需麦克风服务。 */
    private fun startAsForeground(useProjection: Boolean) {
        ensureChannel()
        val notification = buildNotification(MirrorState.clientConnected, recovering = !useProjection)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            if (useProjection) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            startForeground(NOTIF_ID, notification, types)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    /** 通知通道。低优先级，避免每来一帧都响一声。 */
    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.channel_name),
            NotificationManager.IMPORTANCE_LOW,
        )
        channel.description = getString(R.string.channel_desc)
        manager.createNotificationChannel(channel)
    }

    /** 更新当前连接和应用声音提示。无参数、无返回值，切换声音不改变前台服务类型。 */
    private fun refreshNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(MirrorState.clientConnected))
    }

    /** 根据连接状态 connected 和接续状态 recovering 返回通知，手机端始终能发现和停止共享。 */
    private fun buildNotification(
        connected: Boolean,
        recovering: Boolean = MirrorState.recoveryId != null,
    ): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, MirrorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = when {
            connected && MirrorState.audioEnabled -> "已开启应用声音共享，点此返回手镜关闭"
            window.deadline > 0 -> "限时等待电脑重连，点「停止」可立即结束"
            recovering -> "已通过辅助功能接续投屏，打开手镜可恢复高帧率"
            connected -> "电脑已连上。屏幕很暗的话，是在 Mac 上把亮度调低了"
            window.allowsLockedConnection() -> "永久待机，等待电脑连接"
            window.recovering -> "网络中断，正在等待原电脑自动恢复"
            else -> "等待电脑输入验证码"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("手镜正在投屏")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "停止", stop)
            .build()
    }

    /** 投屏被系统停掉之后留一条通知。点它会打开手镜并直接弹出录屏确认，少点一步。 */
    private fun notifyRestart() {
        val open = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_AUTO_START, true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("投屏停了")
            .setContentText("解锁后点这里重新开始，验证码不变")
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        getSystemService(NotificationManager::class.java).notify(RESTART_NOTIF_ID, notification)
    }

    /**
     * 投屏期间让屏幕和 Wi-Fi 别睡，一直到停止为止。
     * 某个锁申请失败也不影响投屏本身。
     */
    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        try {
            val power = getSystemService(POWER_SERVICE) as PowerManager
            val screen = power.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK,
                "phonemirror:screen",
            )
            screen.setReferenceCounted(false)
            wakeLock = screen
            val cpu = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phonemirror:cpu")
            cpu.setReferenceCounted(false)
            cpu.acquire()
            cpuLock = cpu
        } catch (error: Exception) {
            AppLog.error("申请亮屏锁失败", error)
        }
        try {
            val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            val radio = wifi.createWifiLock(mode, "phonemirror:wifi")
            radio.setReferenceCounted(false)
            radio.acquire()
            wifiLock = radio
            val multicast = wifi.createMulticastLock("phonemirror:cast")
            multicast.setReferenceCounted(false)
            multicast.acquire()
            multicastLock = multicast
        } catch (error: Exception) {
            AppLog.error("申请 Wi-Fi 锁失败", error)
        }
    }

    /** 放开全部锁。没申请到的跳过。 */
    private fun releaseLocks() {
        releaseQuietly { wakeLock?.let { if (it.isHeld) it.release() } }
        releaseQuietly { cpuLock?.let { if (it.isHeld) it.release() } }
        releaseQuietly { wifiLock?.let { if (it.isHeld) it.release() } }
        releaseQuietly { multicastLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
        cpuLock = null
        wifiLock = null
        multicastLock = null
    }

    /** 释放资源时吞掉异常，避免停止流程被打断。 */
    private fun releaseQuietly(block: () -> Unit) {
        try {
            block()
        } catch (error: Exception) {
            AppLog.error("释放资源失败", error)
        }
    }

    companion object {
        const val ACTION_STOP = "com.phonemirror.app.STOP"
        internal const val ACTION_RESTORE = "com.phonemirror.app.RESTORE"
        internal const val ACTION_RESTORE_FRAMES = "com.phonemirror.app.RESTORE_FRAMES"
        internal const val EXTRA_RECOVERY_ID = "recoveryId"
        internal const val ACTION_AUDIO = "com.phonemirror.app.AUDIO"
        internal const val EXTRA_AUDIO_SESSION = "audioSession"
        internal const val EXTRA_AUDIO_ENABLED = "audioEnabled"
        const val EXTRA_PACKAGES = "packages"
        const val EXTRA_SHARE_ALL = "shareAll"
        const val EXTRA_PROJECTION = "projection"
        private const val CHANNEL_ID = "phonemirror"
        private const val NOTIF_ID = 17
        private const val RESTART_NOTIF_ID = 18
    }
}
