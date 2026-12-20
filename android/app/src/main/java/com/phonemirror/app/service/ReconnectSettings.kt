package com.phonemirror.app.service

import android.content.Context
import android.content.SharedPreferences
import com.phonemirror.app.util.AppLog

/**
 * 保存手机允许 Mac 重连的时长。无需构造参数，由页面和服务共用。
 * 只保存用户选的分钟数；一次投屏的授权和截止时间都不写入磁盘。
 */
object ReconnectSettings {
    private const val PREFS = "phonemirror"
    private const val KEY = "reconnectMinutes"
    /** 永久等待的持久化取值，与「关闭」使用的 0 区分。 */
    const val PERMANENT = -1
    val durations = listOf(0, 1, 5, 10, 15, 30, 60, PERMANENT)

    /** 从 context 读取分钟数或 PERMANENT。首次使用或设置无效时返回 0，表示关闭。 */
    fun minutes(context: Context): Int {
        val value = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY, 0)
        return if (value in durations) value else 0
    }

    /** 用 context 保存选定的 minutes。无返回值，只接受页面提供的分钟数、关闭或永久。 */
    fun setMinutes(context: Context, minutes: Int) {
        require(minutes in durations)
        val label = if (minutes == PERMANENT) "永久" else "${minutes} 分钟"
        AppLog.info("------------- 设置断开后允许重连的时长为 ${label} -------------")
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY, minutes).apply()
    }

    /**
     * 使用 context 登记设置监听，时长变化时在主线程调用 onChanged。
     * 返回取消监听的函数。调用方需持有它以保留监听对象，并在服务停止时调用。
     */
    fun listen(context: Context, onChanged: () -> Unit): () -> Unit {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY || key == null) onChanged()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}
