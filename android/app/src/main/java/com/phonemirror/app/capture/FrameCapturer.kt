package com.phonemirror.app.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import com.phonemirror.app.util.AppLog
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * 通过系统录屏连续采集主屏，最多约每秒 30 帧。context 提供屏幕尺寸，projection 是本次授权。
 * captureEpoch 返回当前可见会话编号；onFrame 交付 JPEG，onSizeChanged 报告真实尺寸，onEnded 在主线程报告采集结束。
 * 只在采集线程操作虚拟屏和图片。授权不能复用，重连、旋转和恢复共享都只更换读取器。
 */
class FrameCapturer(
    private val context: Context,
    internal val projection: MediaProjection,
    private val captureEpoch: () -> Long?,
    private val onFrame: (Long, ByteArray) -> Unit,
    private val onSizeChanged: (Int, Int) -> Unit,
    private val onEnded: (FrameCapturer) -> Unit,
) : ScreenCapturer {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var projectionEnded = false
    private val callback = object : MediaProjection.Callback() {
        /** 系统结束本次录屏时通知服务。无参数和返回值，迟到回调不能影响新采集器。 */
        override fun onStop() {
            projectionEnded = true
            if (!stopped) onEnded(this@FrameCapturer)
        }
    }

    init {
        projection.registerCallback(callback, mainHandler)
    }

    private val thread = HandlerThread("pm-capture").apply { start() }
    private val handler = Handler(thread.looper)
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var readerEpoch: Long? = null
    private var width = 0
    private var height = 0
    private var bitmap: Bitmap? = null
    private var rows: ByteBuffer? = null
    private val jpeg = ByteArrayOutputStream(128 * 1024)
    private var scheduled = false
    private val capture = Runnable {
        scheduled = false
        readLatest()
    }
    private var nextFrameAt = 0L
    @Volatile private var stopped = false

    /** 启动或恢复采集。无参数，返回是否接受启动。及时消费授权，电脑验证通过前不接收图像。 */
    override fun start(): Boolean {
        refresh()
        return !stopped
    }

    /** 共享策略或尺寸变化时刷新画布。无参数、无返回值。每次执行都以最新授权为准，避免处理过期通知。 */
    override fun refresh() {
        handler.post {
            if (stopped) return@post
            try {
                syncDisplay()
            } catch (error: Exception) {
                AppLog.error("更新投屏画布失败", error)
                mainHandler.post { if (!stopped) onEnded(this) }
            }
        }
    }

    /** 更新虚拟屏输出。无参数、无返回值。断开或遮挡时摘掉画布，恢复时即使手机画面静止也能收到新帧。 */
    private fun syncDisplay() {
        val token = captureEpoch()
        if (token == null && display != null) {
            if (reader != null) detachReader()
            return
        }
        val (realWidth, realHeight) = DisplaySize.realPixels(context)
        val resized = width != realWidth || height != realHeight
        if (display != null && token == readerEpoch && !resized) return
        if (reader != null) detachReader()

        // ------------ 同一份系统许可只创建一个虚拟屏 ---------------
        val scale = minOf(1f, 1280f / maxOf(realWidth, realHeight))
        val w = maxOf(2, (realWidth * scale).toInt() / 2 * 2)
        val h = maxOf(2, (realHeight * scale).toInt() / 2 * 2)
        val dpi = maxOf(120, (context.resources.displayMetrics.densityDpi * scale).toInt())
        // 即使 Mac 很晚才连接，也在授权后立即创建唯一的虚拟屏。空 Surface 不产生待传像素。
        val current = display
        if (current == null) {
            display = checkNotNull(projection.createVirtualDisplay(
                "phonemirror", w, h, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                null, null, handler,
            ))
        } else if (resized) {
            current.resize(w, h, dpi)
        }
        width = realWidth
        height = realHeight
        if (token == null) return
        if (resized) onSizeChanged(width, height)
        val source = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        reader = source
        readerEpoch = token
        source.setOnImageAvailableListener({ current ->
            // 只预约一次读取，等到时间再取最新图，不能丢掉静止前的最后一帧。
            if (!stopped && current === reader && !scheduled) {
                scheduled = handler.postAtTime(capture, maxOf(SystemClock.uptimeMillis(), nextFrameAt))
            }
        }, handler)
        checkNotNull(display).surface = source.surface
        AppLog.info("------------- 连续采集 ${w}x${h}，手机 ${width}x${height} -------------")
    }

    /** 读取最新帧并交给发送端复核。无参数、无返回值。旧画布不能给新连接或解除遮挡后的画面供图。 */
    private fun readLatest() {
        val token = readerEpoch ?: return
        if (stopped) return
        try {
            if (captureEpoch() != token) return
            val image = reader?.acquireLatestImage() ?: return
            nextFrameAt = SystemClock.uptimeMillis() + 33L
            val frame = image.use { copyPixels(it) }
            jpeg.reset()
            check(frame.compress(Bitmap.CompressFormat.JPEG, 60, jpeg))
            if (!stopped) onFrame(token, jpeg.toByteArray())
        } catch (error: Exception) {
            AppLog.error("读取投屏画面失败", error)
            mainHandler.post { if (!stopped) onEnded(this) }
        }
    }

    /**
     * 将参数 image 的 RGBA 像素写入复用位图并返回。位图仅在采集线程有效。
     * 部分设备有行尾填充，最后一行还可能没有填充，按有效字节拷贝，避免逐帧创建裁剪位图。
     */
    private fun copyPixels(image: Image): Bitmap {
        val plane = image.planes.first()
        check(plane.pixelStride == 4)
        val frame = bitmap ?: Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888).also { bitmap = it }
        val pixels = plane.buffer
        val line = image.width * 4
        if (plane.rowStride == line) {
            frame.copyPixelsFromBuffer(pixels)
        } else {
            val buffer = rows ?: ByteBuffer.allocateDirect(line * image.height).also { rows = it }
            buffer.clear()
            for (row in 0 until image.height) {
                val offset = row * plane.rowStride
                pixels.limit(offset + line)
                pixels.position(offset)
                buffer.put(pixels)
            }
            buffer.flip()
            frame.copyPixelsFromBuffer(buffer)
        }
        return frame
    }

    /** 不再使用当前画布。无参数、无返回值。只在采集线程执行，取消上次预约，下一帧无需等待。 */
    private fun detachReader() {
        handler.removeCallbacks(capture)
        scheduled = false
        nextFrameAt = 0L
        readerEpoch = null
        display?.surface = null
        reader?.setOnImageAvailableListener(null, null)
        reader?.close()
        reader = null
        bitmap?.recycle()
        bitmap = null
        rows = null
    }

    /** 终止采集。无参数、无返回值。立即拦截新帧，在编码结束后异步释放，避免阻塞主线程。 */
    override fun stop() {
        if (stopped) return
        stopped = true
        projection.unregisterCallback(callback)
        handler.post {
            try {
                display?.release()
            } catch (error: Exception) {
                AppLog.error("释放虚拟屏失败", error)
            } finally {
                display = null
                detachReader()
                thread.quitSafely()
            }
        }
        try {
            if (!projectionEnded) projection.stop()
        } catch (error: RuntimeException) {
            AppLog.error("停止系统录屏失败", error)
        }
    }
}
