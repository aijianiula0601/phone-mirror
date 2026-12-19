package com.phonemirror.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.phonemirror.app.R
import com.phonemirror.app.capture.FrameCapturer
import com.phonemirror.app.control.MirrorAccessibilityService
import com.phonemirror.app.control.ScreenBrightness
import com.phonemirror.app.files.FileReceiver
import com.phonemirror.app.net.ControlServer
import com.phonemirror.app.net.DiscoveryResponder
import com.phonemirror.app.net.NetAddresses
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
    private var projection: MediaProjection? = null
    private var capturer: FrameCapturer? = null
    private var server: ControlServer? = null
    private var discovery: DiscoveryResponder? = null
    /** Mac 上现在定的亮度百分比。null 是没定，用手机自己的亮度。电脑一断开就回到 null。 */
    @Volatile private var brightnessWanted: Int? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var cpuLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var autoHomed = false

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
     * 参数 intent 里带着用户刚点过的录屏许可。缺了许可就停掉并告诉页面。
     */
    private fun begin(intent: Intent) {
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, RESULT_CANCELED)
        val data = projectionIntent(intent)
        if (resultCode != RESULT_OK || data == null) {
            shutdown("没有录屏许可")
            return
        }
        val host = NetAddresses.preferredIpv4()
        if (host == null) {
            shutdown("没找到 Wi-Fi 地址，先和 Mac 连同一个网络")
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
        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mediaProjection = manager.getMediaProjection(resultCode, data)
            if (mediaProjection == null) {
                shutdown("系统没有给出录屏许可")
                return
            }
            mediaProjection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    AppLog.info("------------- 系统停止了录屏 -------------")
                    shutdown("投屏被系统停掉了，手机一锁屏就会这样。解锁后再点一次开始，验证码不变", offerRestart = true)
                }
            }, mainHandler)
            projection = mediaProjection
            val frameCapturer = FrameCapturer(
                context = this,
                projection = mediaProjection,
                onFrame = { jpeg -> server?.offerFrame(jpeg) },
                onSizeChanged = { width, height -> server?.sendScreen(width, height) },
            )
            capturer = frameCapturer
            if (!frameCapturer.start()) {
                shutdown("画面采集没有启动")
                return
            }
            val controlServer = ControlServer(
                code = code,
                sizeProvider = { frameCapturer.realSize() },
                files = FileReceiver(this),
                onBrightness = { level -> onBrightnessRequested(level) },
                onConnectionChanged = { connected -> onConnectionChanged(connected) },
            )
            val port = controlServer.start()
            server = controlServer
            MirrorState.port = port
            MirrorState.publish()
            val responder = DiscoveryResponder(code) { controlServer.port }
            responder.start()
            discovery = responder
            MirrorAccessibilityService.onAvailabilityChanged = { onControlAvailabilityChanged() }
            AppLog.info("------------- 验证码已就绪，等待 Mac -------------")
        } catch (error: Exception) {
            AppLog.error("投屏启动失败", error)
            shutdown("投屏启动失败：${error.message ?: "未知原因"}")
        }
    }

    /** 从启动参数里取出录屏许可。Android 13 之后要用带类型的读法。 */
    private fun projectionIntent(intent: Intent): Intent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_DATA)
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
     * 连上：第一次连上会回到桌面。断开：Mac 调过的亮度交还给手机。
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
        }
        if (connected && !autoHomed) {
            autoHomed = true
            mainHandler.postDelayed({ MirrorAccessibilityService.home() }, 600)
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
        try {
            projection?.stop()
        } catch (closeError: Exception) {
            AppLog.error("停止录屏失败", closeError)
        }
        projection = null
        releaseLocks()
        MirrorState.reset(error)
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (offerRestart) notifyRestart()
        stopSelf()
    }

    /** 进入前台，系统才允许继续录屏。通知通道在这里顺手建好。 */
    private fun startAsForeground() {
        ensureChannel()
        val notification = buildNotification(MirrorState.clientConnected)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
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
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        private const val CHANNEL_ID = "phonemirror"
        private const val NOTIF_ID = 17
        private const val RESTART_NOTIF_ID = 18
        private const val RESULT_CANCELED = 0
        private const val RESULT_OK = -1
    }
}
