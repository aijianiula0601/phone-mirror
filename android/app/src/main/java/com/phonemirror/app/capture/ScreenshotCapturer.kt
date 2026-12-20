package com.phonemirror.app.capture

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Display
import androidx.annotation.RequiresApi
import com.phonemirror.app.control.MirrorAccessibilityService
import com.phonemirror.app.util.AppLog
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 用辅助功能截屏，把手机画面收成一帧帧 JPEG。
 * 功能：用户在手镜里选完共享方式后直接开始，不再弹出系统录屏选择页。
 * 注意：系统限制大约每秒 3 帧。安卓 11 以下没有这个接口。用完必须 stop。
 */
class ScreenshotCapturer(
    private val context: Context,
    private val captureEpoch: () -> Long?,
    private val onFrame: (Long, ByteArray) -> Unit,
    private val onUnavailable: (Long) -> Unit,
    private val onSizeChanged: (Int, Int) -> Unit,
) {
    private val thread = HandlerThread("pm-shot")
    private val handler: Handler
    private val executor = Executors.newSingleThreadExecutor()
    private val running = AtomicBoolean(false)
    private val activeShot = AtomicLong(0)
    private var nextShot = 0L
    private var lastWidth = 0
    private var lastHeight = 0
    private var lastShotAt = 0L
    private var loggedFirstFrame = false

    init {
        thread.start()
        handler = Handler(thread.looper)
    }

    /** 当前屏幕真实宽高。 */
    fun realSize(): Pair<Int, Int> = DisplaySize.realPixels(context)

    /**
     * 开始按固定间隔截屏。
     * 返回值 false 表示系统太旧，或者辅助功能还没连上。
     */
    fun start(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            AppLog.info("系统低于安卓 11，不能用辅助功能截屏")
            return false
        }
        if (MirrorAccessibilityService.instance == null) {
            AppLog.info("辅助功能还没连上，暂时不能截屏")
            return false
        }
        if (!running.compareAndSet(false, true)) return true
        AppLog.info("------------- 开始截屏共享 -------------")
        handler.post { tick() }
        return true
    }

    /** 截屏每次都读最新尺寸，这里只在尺寸变了时通知 Mac。 */
    fun refreshSize() {
        handler.post { notifySizeIfNeeded() }
    }

    /** 停止截屏并关掉线程。可以重复调用。 */
    fun stop() {
        if (!running.compareAndSet(true, false)) {
            releaseThread()
            return
        }
        val done = CountDownLatch(1)
        handler.post {
            done.countDown()
            thread.quitSafely()
        }
        done.await(1, TimeUnit.SECONDS)
        executor.shutdownNow()
    }

    /** 到点就截一张。上一张还没回来就等下一轮。 */
    private fun tick() {
        if (!running.get()) return
        val token = captureEpoch()
        if (token == null) {
            handler.postDelayed({ tick() }, SHOT_INTERVAL_MS)
            return
        }
        notifySizeIfNeeded()
        val wait = (SHOT_INTERVAL_MS - (SystemClock.elapsedRealtime() - lastShotAt)).coerceAtLeast(0)
        if (wait > 0) {
            handler.postDelayed({ tick() }, wait)
            return
        }
        val service = MirrorAccessibilityService.instance
        if (service == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            handler.postDelayed({ tick() }, SHOT_INTERVAL_MS)
            return
        }
        lastShotAt = SystemClock.elapsedRealtime()
        val shot = ++nextShot
        activeShot.set(shot)
        // 少数系统在锁屏切换时不回调。超时后作废本次请求，让后续新帧继续；迟到的缓冲区仍会关闭。
        val timeout = Runnable {
            if (running.get() && activeShot.compareAndSet(shot, 0)) {
                AppLog.info("系统截屏回调超时，保留连接并重试")
                onUnavailable(token)
                tick()
            }
        }
        handler.postDelayed(timeout, 5_000)
        takeShot(service, token, shot, timeout)
    }

    /**
     * 向辅助功能要一张当前屏幕。
     * token 和 shot 区分会话与单次请求，timeout 负责回调丢失时重试。系统拒绝截图时通知电脑清屏。
     */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun takeShot(service: MirrorAccessibilityService, token: Long, shot: Long, timeout: Runnable) {
        try {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                executor,
                object : android.accessibilityservice.AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: android.accessibilityservice.AccessibilityService.ScreenshotResult) {
                        try {
                            if (!running.get() || activeShot.get() != shot || captureEpoch() != token) return
                            val jpeg = encode(screenshot)
                            if (jpeg != null) {
                                if (!loggedFirstFrame) {
                                    loggedFirstFrame = true
                                    AppLog.info("------------- 第一帧画面已编码 -------------")
                                }
                                if (activeShot.get() == shot) onFrame(token, jpeg)
                            } else if (activeShot.get() == shot) onUnavailable(token)
                        } catch (error: Exception) {
                            AppLog.error("编码截屏失败", error)
                            if (activeShot.get() == shot) onUnavailable(token)
                        } finally {
                            screenshot.hardwareBuffer.close()
                            handler.removeCallbacks(timeout)
                            if (running.get() && activeShot.compareAndSet(shot, 0)) handler.post { tick() }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        handler.removeCallbacks(timeout)
                        if (running.get() && activeShot.compareAndSet(shot, 0)) {
                            AppLog.info("系统未提供截屏，错误码 ${errorCode}")
                            onUnavailable(token)
                            handler.postDelayed({ tick() }, SHOT_INTERVAL_MS)
                        }
                    }
                },
            )
        } catch (error: Exception) {
            AppLog.error("发起截屏失败", error)
            handler.removeCallbacks(timeout)
            if (running.get() && activeShot.compareAndSet(shot, 0)) {
                onUnavailable(token)
                handler.postDelayed({ tick() }, SHOT_INTERVAL_MS)
            }
        }
    }

    /**
     * 把系统给的截屏压成 JPEG。
     * 长边超过 1280 就先缩小。失败返回 null。
     */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun encode(screenshot: android.accessibilityservice.AccessibilityService.ScreenshotResult): ByteArray? {
        val hardware = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace) ?: return null
        val software = hardware.copy(Bitmap.Config.ARGB_8888, false)
        hardware.recycle()
        if (software == null) return null
        val longSide = maxOf(software.width, software.height).coerceAtLeast(1)
        val scale = minOf(1f, 1280f / longSide.toFloat())
        val width = maxOf(2, (software.width * scale).toInt() / 2 * 2)
        val height = maxOf(2, (software.height * scale).toInt() / 2 * 2)
        val scaled = if (width == software.width && height == software.height) {
            software
        } else {
            Bitmap.createScaledBitmap(software, width, height, true).also {
                if (it !== software) software.recycle()
            }
        }
        val stream = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 60, stream)
        scaled.recycle()
        return stream.toByteArray()
    }

    /** 屏幕真实尺寸变了就告诉 Mac。只在截屏线程上调用。 */
    private fun notifySizeIfNeeded() {
        val (width, height) = realSize()
        if (width == lastWidth && height == lastHeight) return
        lastWidth = width
        lastHeight = height
        if (width > 0 && height > 0) onSizeChanged(width, height)
    }

    /** 线程可能已经停过，再关一次也不报错。 */
    private fun releaseThread() {
        try {
            thread.quitSafely()
        } catch (error: Exception) {
            AppLog.error("停止截屏线程失败", error)
        }
        executor.shutdownNow()
    }

    companion object {
        /** 系统规定两次截屏至少隔 333 毫秒，这里留一点余量。 */
        private const val SHOT_INTERVAL_MS = 360L
    }
}
