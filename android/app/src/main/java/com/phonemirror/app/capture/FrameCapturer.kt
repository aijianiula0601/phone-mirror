package com.phonemirror.app.capture

import android.content.Context
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.phonemirror.app.util.AppLog
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 把手机屏幕收成一帧帧 JPEG。
 * 功能：用系统录屏创建一个虚拟屏，缩放后压缩，交给网络层发送。
 * 注意：银行、支付页面系统会给黑屏，这不是压缩坏了。用完必须 stop。
 */
class FrameCapturer(
    private val context: Context,
    private val projection: MediaProjection,
    private val onFrame: (ByteArray) -> Unit,
    private val onSizeChanged: (Int, Int) -> Unit,
) {
    private val thread = HandlerThread("pm-capture")
    private val handler: Handler
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reusable: Bitmap? = null
    private var lastFrameAt = 0L
    private var lastWidth = 0
    private var lastHeight = 0
    private var loggedFirstFrame = false

    init {
        thread.start()
        handler = Handler(thread.looper)
    }

    /**
     * 当前屏幕真实宽高。
     * 返回值给协议层告诉 Mac，不是 JPEG 的像素尺寸。
     */
    fun realSize(): Pair<Int, Int> = DisplaySize.realPixels(context)

    /**
     * 开始抓屏。失败时返回 false，调用方应停止投屏。
     * 注意：必须先让前台服务进入 mediaProjection 类型，再调用这里。
     */
    fun start(): Boolean {
        val ready = CountDownLatch(1)
        val ok = booleanArrayOf(false)
        handler.post {
            ok[0] = applySize()
            ready.countDown()
        }
        ready.await(3, TimeUnit.SECONDS)
        if (ok[0]) {
            AppLog.info("------------- 开始采集画面 -------------")
        }
        return ok[0]
    }

    /**
     * 屏幕旋转、折叠、展开之后调用，让画面跟上新的尺寸。
     * 注意：要等系统把新配置交给应用之后再调，太早读到的还是旧尺寸。由投屏服务在配置变化时调用。
     */
    fun refreshSize() {
        handler.post { resizeIfNeeded() }
    }

    /**
     * 停止采集并释放虚拟屏。
     * 可以重复调用。会等到采集线程把当前这帧收完，最多等 1 秒。
     */
    fun stop() {
        val done = CountDownLatch(1)
        handler.post {
            releaseDisplay()
            done.countDown()
            thread.quitSafely()
        }
        done.await(1, TimeUnit.SECONDS)
    }

    /** 尺寸没变就不动，变了就把虚拟屏调到新尺寸。只在采集线程上调用。 */
    private fun resizeIfNeeded() {
        val (width, height) = DisplaySize.realPixels(context)
        if (width == lastWidth && height == lastHeight) return
        AppLog.info("屏幕尺寸变成 ${width}x${height}，调整画面")
        applySize()
    }

    /**
     * 按长边不超过 1280 准备虚拟屏和 ImageReader。
     * 第一次是创建；之后屏幕尺寸变了只改大小、换画布。
     * 返回值 false 表示系统拒绝，常见于录屏授权已失效。
     * 注意：一次录屏许可只能创建一次虚拟屏，所以尺寸变化时不能拆掉重建。
     */
    private fun applySize(): Boolean {
        val (realWidth, realHeight) = DisplaySize.realPixels(context)
        val longSide = maxOf(realWidth, realHeight).coerceAtLeast(1)
        val scale = minOf(1f, 1280f / longSide.toFloat())
        val capWidth = maxOf(2, (realWidth * scale).toInt() / 2 * 2)
        val capHeight = maxOf(2, (realHeight * scale).toInt() / 2 * 2)
        val dpi = maxOf(120, (context.resources.displayMetrics.densityDpi * scale).toInt())
        return try {
            val reader = ImageReader.newInstance(capWidth, capHeight, android.graphics.PixelFormat.RGBA_8888, 3)
            reader.setOnImageAvailableListener({ imageReader ->
                onImage(imageReader)
            }, handler)
            val current = virtualDisplay
            if (current == null) {
                val created = projection.createVirtualDisplay(
                    "phonemirror",
                    capWidth,
                    capHeight,
                    dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.surface,
                    null,
                    handler,
                )
                if (created == null) {
                    reader.close()
                    AppLog.error("系统没有创建虚拟屏")
                    return false
                }
                virtualDisplay = created
            } else {
                current.resize(capWidth, capHeight, dpi)
                current.surface = reader.surface
            }
            // 新画布接上之后再关旧的，避免中间有一段没地方画
            val old = imageReader
            imageReader = reader
            old?.setOnImageAvailableListener(null, null)
            old?.close()
            lastWidth = realWidth
            lastHeight = realHeight
            onSizeChanged(realWidth, realHeight)
            AppLog.info("虚拟屏 ${capWidth}x${capHeight}，屏幕 ${realWidth}x${realHeight}")
            true
        } catch (error: Exception) {
            AppLog.error("准备虚拟屏失败", error)
            false
        }
    }

    /** 释放虚拟屏、图片读取器和复用的位图。只在采集线程上调用。 */
    private fun releaseDisplay() {
        try {
            virtualDisplay?.release()
        } catch (error: Exception) {
            AppLog.error("释放虚拟屏失败", error)
        }
        virtualDisplay = null
        try {
            imageReader?.close()
        } catch (error: Exception) {
            AppLog.error("关闭画面读取器失败", error)
        }
        imageReader = null
        reusable?.recycle()
        reusable = null
    }

    /**
     * 取出最新一帧，压成 JPEG 再交出去。
     * 两帧之间至少隔 80 毫秒，大约每秒 12 帧。参数 reader 是系统回调给的读取器。
     */
    private fun onImage(reader: ImageReader) {
        var image: Image? = null
        try {
            image = reader.acquireLatestImage() ?: return
            val now = SystemClock.elapsedRealtime()
            if (now - lastFrameAt < 80) return
            lastFrameAt = now
            val jpeg = encodeJpeg(image) ?: return
            if (!loggedFirstFrame) {
                loggedFirstFrame = true
                AppLog.info("------------- 第一帧画面已编码 -------------")
            }
            onFrame(jpeg)
        } catch (error: Exception) {
            AppLog.error("编码画面失败", error)
        } finally {
            image?.close()
        }
    }

    /**
     * 把一帧 RGBA 压成 JPEG。
     * 参数 image 用完由调用方关闭。返回值是 JPEG 字节，失败时是 null。
     * 注意：行末可能有对齐填充，要按 stride 建位图再裁成真实宽度。
     */
    private fun encodeJpeg(image: Image): ByteArray? {
        val plane = image.planes.firstOrNull() ?: return null
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val width = image.width
        val height = image.height
        if (pixelStride <= 0 || width <= 0 || height <= 0) return null
        val bitmapWidth = width + (rowStride - pixelStride * width) / pixelStride
        val current = reusable
        val bitmap = if (current != null && !current.isRecycled && current.width == bitmapWidth && current.height == height) {
            current
        } else {
            current?.recycle()
            Bitmap.createBitmap(bitmapWidth, height, Bitmap.Config.ARGB_8888).also { reusable = it }
        }
        plane.buffer.rewind()
        bitmap.copyPixelsFromBuffer(plane.buffer)
        val stream = ByteArrayOutputStream()
        if (bitmapWidth == width) {
            bitmap.compress(Bitmap.CompressFormat.JPEG, 60, stream)
        } else {
            val cropped = Bitmap.createBitmap(bitmap, 0, 0, width, height)
            cropped.compress(Bitmap.CompressFormat.JPEG, 60, stream)
            cropped.recycle()
        }
        return stream.toByteArray()
    }
}
