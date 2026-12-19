package com.phonemirror.app.capture

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display

/**
 * 读取手机屏幕的真实像素。
 * 功能：点击坐标和录屏都用这一份尺寸，避免画面和手指对不齐。
 * 返回值：宽、高，至少是 1。
 * 注意：直接问当前这块屏幕，折叠、展开、旋转之后拿到的都是最新的。
 */
object DisplaySize {
    fun realPixels(context: Context): Pair<Int, Int> {
        val manager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val display = manager.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        if (display == null) {
            metrics.setTo(context.resources.displayMetrics)
        } else {
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
        }
        return metrics.widthPixels.coerceAtLeast(1) to metrics.heightPixels.coerceAtLeast(1)
    }
}
