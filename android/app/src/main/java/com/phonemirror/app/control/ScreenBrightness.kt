package com.phonemirror.app.control

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.phonemirror.app.util.AppLog

/**
 * 按 Mac 滑块改手机自己的屏幕亮度。
 * 功能：第一次改之前先记住原来的亮度和自动亮度开关，Mac 断开或点了恢复时再写回去。
 * 注意：三星只改系统设置，屏幕常常不变，所以还要用小窗口把亮度定住。
 * 荣耀的小窗口会把屏幕直接关掉，荣耀只改系统设置。
 * 改系统设置要用户允许「修改系统设置」。三星即使没允许，小窗口也能调。
 */
object ScreenBrightness {
    private const val PREF = "phonemirror"
    private const val KEY_HELD = "brightnessHeld"
    private const val KEY_MODE = "brightnessMode"
    private const val KEY_VALUE = "brightnessValue"
    /** 这台手机系统亮度的上限。荣耀是 255，有的手机更大，启动时问一次。 */
    private var maxValue = 255
    private var askedPermission = false

    /**
     * 把亮度定在某个百分比，或者交还给手机。
     * 参数 context 用来读写系统设置。level 是 0 到 100，null 表示恢复原来的亮度。
     * 成功返回 null。还没允许修改系统设置时，返回一句给 Mac 看的提示。
     */
    fun apply(context: Context, level: Int?): String? {
        if (level == null) {
            restore(context)
            return null
        }
        val windowOk = useOverlay() && MirrorAccessibilityService.setOverlayBrightness(level)
        return try {
            if (!Settings.System.canWrite(context)) {
                if (windowOk) return null
                askPermission(context)
                return "要调手机亮度，请在手机上允许「手镜」修改系统设置，然后再拖一次滑块"
            }
            askedPermission = false
            remember(context)
            write(context, level.coerceIn(0, 100))
            null
        } catch (error: Exception) {
            AppLog.error("调整屏幕亮度失败", error)
            if (windowOk) null else "手机亮度没调成"
        }
    }

    /** 荣耀、华为的小窗口会把屏幕关掉，这两家不用窗口亮度。三星和其他手机用。 */
    private fun useOverlay(): Boolean {
        val brand = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase()
        return !brand.contains("honor") && !brand.contains("huawei")
    }

    /**
     * 如果上次没来得及恢复，启动时先把亮度交还给手机。
     * 参数 context 用来读之前存下的亮度。
     */
    fun restoreIfHeld(context: Context) {
        if (prefs(context).getBoolean(KEY_HELD, false)) restore(context)
    }

    /** 记住改之前的亮度和自动亮度开关。已经记过就不再覆盖，免得把 Mac 调过的值当成原来的。 */
    private fun remember(context: Context) {
        val prefs = prefs(context)
        if (prefs.getBoolean(KEY_HELD, false)) return
        val resolver = context.contentResolver
        val mode = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        val value = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        prefs.edit()
            .putBoolean(KEY_HELD, true)
            .putInt(KEY_MODE, mode)
            .putInt(KEY_VALUE, value)
            .apply()
        AppLog.info("------------- 记下原来的亮度 ${value}，自动亮度 ${mode} -------------")
    }

    /**
     * 写成手动亮度。
     * 参数 context 用于写入系统设置，level 是 0 到 100，无返回值。
     * 滑块最左端写入系统最低有效值 1，避免部分手机把 0 当成关屏并结束录屏。
     */
    private fun write(context: Context, level: Int) {
        val resolver = context.contentResolver
        maxValue = maxValue.coerceAtLeast(Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 1))
        val value = (maxValue * level / 100).coerceAtLeast(1)
        Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, value)
        AppLog.info("------------- 屏幕亮度定在 ${level}%，系统值 ${value} -------------")
    }

    /** 把亮度、自动亮度开关都恢复成改之前的样子。没改过就什么都不做。 */
    private fun restore(context: Context) {
        if (useOverlay()) MirrorAccessibilityService.setOverlayBrightness(null)
        val prefs = prefs(context)
        if (!prefs.getBoolean(KEY_HELD, false)) return
        try {
            val resolver = context.contentResolver
            if (Settings.System.canWrite(context)) {
                Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, prefs.getInt(KEY_VALUE, 128))
                Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE, prefs.getInt(KEY_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL))
            }
            AppLog.info("------------- 屏幕亮度交还给手机 -------------")
        } catch (error: Exception) {
            AppLog.error("恢复屏幕亮度失败", error)
        }
        prefs.edit().putBoolean(KEY_HELD, false).apply()
    }

    /** 打开「修改系统设置」页面。已经打开过就不再反复弹。 */
    private fun askPermission(context: Context) {
        if (askedPermission) return
        askedPermission = true
        AppLog.info("------------- 需要允许修改系统设置才能调亮度 -------------")
        val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${context.packageName}"))
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (error: Exception) {
            AppLog.error("打开修改系统设置页面失败", error)
        }
    }

    /** 亮度相关的记录和验证码放在同一个小本子里。 */
    private fun prefs(context: Context) = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
}
