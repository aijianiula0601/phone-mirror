package com.phonemirror.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import androidx.core.content.ContextCompat
import com.phonemirror.app.control.MirrorAccessibilityService
import com.phonemirror.app.util.AppLog

/**
 * 恢复用户在手机上授权的永久待机。系统无参构造此接收器。
 * 仅保存共享范围，验证码沿用原配置，活动连接的凭据不会写入磁盘。
 */
class PermanentStandby : BroadcastReceiver() {
    /** 处理系统启动或应用更新。参数 context、intent 由系统提供，无返回值，仅在用户解锁存储后恢复。 */
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            restore(context)
        }
    }

    companion object {
        private const val PREFS = "permanentStandby"
        private const val SCOPE = "scope"
        private const val WHOLE_SCREEN = "*"

        /** 保存本次有效授权。参数 shareAll、packages 是手机上选定的共享范围，无返回值。空名单不能授权。 */
        internal fun save(context: Context, shareAll: Boolean, packages: List<String>) {
            val scope = if (shareAll) WHOLE_SCREEN else packages.joinToString("\n")
            require(scope.isNotBlank())
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (prefs.getString(SCOPE, null) != scope) {
                prefs.edit().putString(SCOPE, scope).commit()
                AppLog.info("------------- 已保存永久待机的共享范围 -------------")
            }
        }

        /** 撤销持久授权。参数 context 用于读取应用私有存储，无返回值，落盘后才允许停止服务。 */
        fun clear(context: Context) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (prefs.contains(SCOPE)) {
                prefs.edit().remove(SCOPE).commit()
                AppLog.info("------------- 已撤销永久待机 -------------")
            }
        }

        /** 读取有效授权并返回启动参数。参数 context 为应用上下文；无授权、尚未解锁或权限已撤销时返回 null。 */
        internal fun read(context: Context): Intent? {
            if (!context.getSystemService(UserManager::class.java).isUserUnlocked ||
                ReconnectSettings.minutes(context) != ReconnectSettings.PERMANENT
            ) return null
            val scope = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(SCOPE, null) ?: return null
            if (scope.isBlank() || !MirrorAccessibilityService.isEnabled(context)) {
                clear(context)
                return null
            }
            val shareAll = scope == WHOLE_SCREEN
            return Intent(context, MirrorService::class.java)
                .putExtra(MirrorService.EXTRA_SHARE_ALL, shareAll)
                .putStringArrayListExtra(MirrorService.EXTRA_PACKAGES, if (shareAll) arrayListOf() else ArrayList(scope.lines()))
        }

        /** 请求系统恢复前台服务。参数 context 为广播或页面上下文，无返回值；服务执行时会再次核对授权。 */
        fun restore(context: Context) {
            if (MirrorState.running || read(context) == null) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, MirrorService::class.java).setAction(MirrorService.ACTION_RESTORE))
            } catch (error: IllegalStateException) {
                AppLog.error("系统暂不允许后台恢复投屏，打开手镜后会重试", error)
            } catch (error: SecurityException) {
                AppLog.error("系统未允许启动永久待机", error)
            }
        }
    }
}
