package com.phonemirror.app.privacy

import android.content.Context

/**
 * 记住上次勾选要共享的应用。
 * 功能：下次开始投屏时，选择页把这些应用先勾上。
 * 注意：只存在应用自己的存储里。卸载或清除数据后就没了。
 */
object ShareStore {
    private const val PREFS = "phonemirror"
    private const val KEY = "sharedApps"

    /**
     * 读出上次勾选的包名。
     * 参数 context 用来读存储。没有记过时返回空集合。
     */
    fun load(context: Context): Set<String> {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY, emptySet())
        return saved?.toSet() ?: emptySet()
    }

    /**
     * 保存这次勾选的包名。
     * 参数 context 用来写存储，packages 是用户勾上的应用。
     */
    fun save(context: Context, packages: Collection<String>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(KEY, packages.toSet())
            .apply()
    }
}
