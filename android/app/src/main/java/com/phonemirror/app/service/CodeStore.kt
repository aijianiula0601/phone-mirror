package com.phonemirror.app.service

import android.content.Context
import java.security.SecureRandom

/**
 * 这台手机的验证码。
 * 功能：第一次用的时候随机生成 6 位数字并存下来，以后一直是这一个，锁屏、重启都不变。
 * 注意：只有卸载应用或清除应用数据才会换一个新的。
 */
object CodeStore {
    private const val PREFS = "phonemirror"
    private const val KEY = "code"

    /**
     * 取出验证码，没有就生成一个存起来。
     * 参数 context 用来读写应用自己的存储。返回值是 6 位数字。
     */
    fun code(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY, null)
        if (saved != null && saved.length == 6) return saved
        val fresh = (SecureRandom().nextInt(900_000) + 100_000).toString()
        prefs.edit().putString(KEY, fresh).apply()
        return fresh
    }
}
