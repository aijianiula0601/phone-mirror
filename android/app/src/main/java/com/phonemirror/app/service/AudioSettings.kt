package com.phonemirror.app.service

import android.content.Context
import androidx.annotation.MainThread
import com.phonemirror.app.util.AppLog

/**
 * 保存手机用户的共享声音选择。无构造参数，首次默认关闭。
 * 只保存开关，不保存系统权限、录屏令牌、连接信息或采集器状态。
 */
internal object AudioSettings {
    private const val KEY = "shareAudio"

    /** 投屏服务在主线程登记和移除，重新授权时即使开关没变也要复查。 */
    var onChanged: (() -> Unit)? = null

    /** 读取 context 对应的本机偏好。返回是否希望投屏时共享声音，已有录音权限不代表用户已开启。 */
    fun enabled(context: Context): Boolean =
        context.getSharedPreferences("phonemirror", Context.MODE_PRIVATE).getBoolean(KEY, false)

    /** 仅手机页面调用。用 context 保存 enabled 并同步当前连接，无返回值，离线修改不启动投屏服务。 */
    @MainThread
    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("phonemirror", Context.MODE_PRIVATE).edit().putBoolean(KEY, enabled).apply()
        AppLog.info("------------- 手机设置共享声音 ${enabled} -------------")
        onChanged?.invoke()
    }
}
