package com.phonemirror.app.service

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
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.phonemirror.app.R
import com.phonemirror.app.capture.ScreenshotCapturer
import com.phonemirror.app.control.MirrorAccessibilityService
import com.phonemirror.app.control.ScreenBrightness
import com.phonemirror.app.files.FileReceiver
import com.phonemirror.app.net.ControlServer
import com.phonemirror.app.net.DiscoveryResponder
import com.phonemirror.app.net.NetAddresses
import com.phonemirror.app.privacy.BankGuard
import com.phonemirror.app.ui.MainActivity
import com.phonemirror.app.util.AppLog
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 投屏前台服务。
 * 功能：拿录屏许可、抓画面、在局域网里等 Mac 输入验证码。投屏期间手机不自动熄屏。屏幕亮度可以在 Mac 上用滑块调。
 * 注意：录屏许可只能用一次。手机一锁屏，系统就会收回许可，需要解锁后再点一次开始。验证码不会因此改变。
 */
class MirrorService : Service() {
    private val closed = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var capturer: ScreenshotCapturer? = null
    private var server: ControlServer? = null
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
    /** 手机锁屏时停掉投屏，避免电脑在锁屏后还能自己连回来。亮度调到最低时屏幕可能闪一下，要再确认一次。 */
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_SCREEN_OFF) return
            AppLog.info("------------- 手机屏幕灭了，确认是不是锁屏 -------------")
            mainHandler.postDelayed({
                if (closed.get()) return@postDelayed
                val interactive = (getSystemService(POWER_SERVICE) as PowerManager).isInteractive
                if (interactive) {
                    AppLog.info("屏幕还亮着，继续投屏")
                    return@postDelayed
                }
                AppLog.info("------------- 手机锁屏，停止投屏 -------------")
                shutdown("手机已锁屏，请重新开始投屏")
            }, 800)
        }
    }
    private var screenOffRegistered = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        if (intent == null) {
            shutdown("投屏被系统停掉了，再点一次开始")
            return START_NOT_STICKY
        }
        if (intent.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        if (MirrorState.running && !closed.get()) {
            AppLog.info("已经在投屏，忽略重复开始")
            return START_NOT_STICKY
        }
        begin(intent)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    /** 屏幕旋转、折叠、展开时系统会来通知，这时让画面跟上新尺寸。 */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        capturer?.refreshSize()
    }

    /**
     * 真正开始投屏。
     * 参数 intent 里带着这次要共享整个屏幕，还是只共享某些应用。
     */
    private fun begin(intent: Intent) {
        val host = NetAddresses.preferredIpv4()
        if (host == null) {
            shutdown("没找到 Wi-Fi 地址，先和 Mac 连同一个网络")
            return
        }
        shareAll = intent.getBooleanExtra(EXTRA_SHARE_ALL, ShareSession.shareAll)
        val shared = intent.getStringArrayListExtra(EXTRA_PACKAGES) ?: ShareSession.packages
        if (!shareAll && shared.isEmpty()) {
            shutdown("没有选择要共享的应用")
            return
        }
        // ------------ 取出固定验证码并开始投屏 ---------------
        val code = CodeStore.code(this)
        closed.set(false)
        autoHomed = false
        MirrorState.running = true
        MirrorState.host = host
        MirrorState.port = 0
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
            val frameCapturer = ScreenshotCapturer(
                context = this,
                onFrame = { jpeg ->
                    BankGuard.syncFromAccessibility()
                    server?.offerFrame(jpeg)
                },
                onSizeChanged = { width, height -> server?.sendScreen(width, height) },
            )
            capturer = frameCapturer
            if (!frameCapturer.start()) {
                shutdown("画面采集没有启动。请确认已打开「允许电脑操作」，并关掉再打开一次")
                return
            }
            val controlServer = ControlServer(
                code = code,
                sizeProvider = { frameCapturer.realSize() },
                files = FileReceiver(this),
                onBrightness = { level -> onBrightnessRequested(level) },
                onConnectionChanged = { connected -> onConnectionChanged(connected) },
                onSessionEnded = { mainHandler.post { shutdown("电脑已断开，请在手机上重新开始投屏") } },
            )
            registerScreenOff()
            val port = controlServer.start()
            server = controlServer
            MirrorState.port = port
            MirrorState.publish()
            val responder = DiscoveryResponder(code) { controlServer.port }
            responder.start()
            discovery = responder
            MirrorAccessibilityService.onAvailabilityChanged = { onControlAvailabilityChanged() }
            BankGuard.onChanged = { server?.refreshPrivacy() }
            AppLog.info("------------- 验证码已就绪，等待 Mac -------------")
        } catch (error: Exception) {
            AppLog.error("投屏启动失败", error)
            shutdown("投屏启动失败：${error.message ?: "未知原因"}")
        }
    }

    /**
     * Mac 上拖了亮度滑块。记下来并马上照做。
     * 参数 level 是 0 到 100 的百分比，null 表示恢复手机自己的亮度。
     * 成功返回 null，调不了时返回一句给 Mac 看的提示。
     */
    private fun onBrightnessRequested(level: Int?): String? {
        brightnessWanted = level
        return ScreenBrightness.apply(this, level)
    }

    /**
     * 电脑连上或断开时更新通知。
     * 连上：共享整个屏幕时回到桌面，只共享某些应用时打开其中一个。断开：交还亮度，并停掉投屏。
     */
    private fun onConnectionChanged(connected: Boolean) {
        // 停止投屏时连接也会断一次，这时候不要再把通知发回来
        if (closed.get()) return
        MirrorState.clientConnected = connected
        MirrorState.publish()
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIF_ID, buildNotification(connected))
        if (!connected) {
            brightnessWanted = null
            ScreenBrightness.apply(this, null)
            return
        }
        if (connected && !autoHomed) {
            autoHomed = true
            mainHandler.postDelayed({
                if (BankGuard.firstShared() == null) MirrorAccessibilityService.home() else openSharedApp()
            }, 600)
        }
    }

    /** 开始听锁屏。锁屏后必须停掉投屏，不能继续等电脑重连。 */
    private fun registerScreenOff() {
        if (screenOffRegistered) return
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenOffReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenOffReceiver, filter)
        }
        screenOffRegistered = true
    }

    /** 停止听锁屏。没登记过就跳过。 */
    private fun unregisterScreenOff() {
        if (!screenOffRegistered) return
        try {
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
        server?.sendControl(MirrorAccessibilityService.instance != null)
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
        MirrorAccessibilityService.onAvailabilityChanged = null
        unregisterScreenOff()
        BankGuard.reset()
        ScreenBrightness.apply(this, null)
        try {
            discovery?.close()
        } catch (closeError: Exception) {
            AppLog.error("停止发现失败", closeError)
        }
        discovery = null
        try {
            server?.close()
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

    /** 进入前台，系统才允许投屏服务在后台继续跑。通知通道在这里顺手建好。 */
    private fun startAsForeground() {
        ensureChannel()
        val notification = buildNotification(MirrorState.clientConnected)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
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

    /** 常驻通知。参数 connected 决定文案是等待还是已连上。 */
    private fun buildNotification(connected: Boolean): Notification {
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
        val text = if (connected) "电脑已连上。屏幕很暗的话，是在 Mac 上把亮度调低了" else "等待电脑输入验证码"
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
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "phonemirror:screen",
            )
            screen.setReferenceCounted(false)
            screen.acquire()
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
        const val EXTRA_PACKAGES = "packages"
        const val EXTRA_SHARE_ALL = "shareAll"
        private const val CHANNEL_ID = "phonemirror"
        private const val NOTIF_ID = 17
        private const val RESTART_NOTIF_ID = 18
    }
}
