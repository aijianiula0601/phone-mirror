package com.phonemirror.app.ui

import android.icu.text.Transliterator
import android.os.Build
import java.util.Locale

/**
 * 按应用名字算出搜索和字母索引要用的字。
 * 功能：中文先转成拼音，再取首字母；搜索时名字和拼音都能对上。
 * 注意：转不出来的符号、数字归到 #。
 */
object AppNameIndex {
    private val latin = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        Transliterator.getInstance("Any-Latin; Latin-ASCII")
    } else {
        null
    }

    /**
     * 应用名字的首字母。
     * 参数 label 是桌面上看到的名字。返回值是 A 到 Z，其它情况是 #。
     */
    fun letter(label: String): Char {
        val key = sortKey(label)
        val first = key.firstOrNull { it.isLetter() } ?: return '#'
        return first.uppercaseChar()
    }

    /**
     * 用来排序的拼音或英文。
     * 参数 label 是应用名字。返回小写拼音，Android 10 以下缺少转换接口时按原名搜索。
     */
    fun sortKey(label: String): String {
        val key = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) latin?.transliterate(label) else null
        return (key ?: label).lowercase(Locale.US)
    }

    /**
     * 这个应用能不能被当前搜索词找到。
     * 参数 label 是应用名字，query 是用户输入的搜索词。空搜索词表示全部留下。
     */
    fun matches(label: String, query: String): Boolean {
        val needle = query.trim()
        if (needle.isEmpty()) return true
        if (label.contains(needle, ignoreCase = true)) return true
        val key = sortKey(label).replace(" ", "")
        val compact = needle.lowercase(Locale.US).replace(" ", "")
        return key.contains(compact)
    }
}
