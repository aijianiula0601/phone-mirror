package com.phonemirror.app.util

import android.util.Log

/**
 * 手镜统一日志。
 * 功能：关键流程打一条能在 logcat 里搜到的记录，标签固定为 PhoneMirror。
 * 注意：不要把验证码打进日志。
 */
object AppLog {
    private const val TAG = "PhoneMirror"

    /** 记录正常流程。参数 message 是已经拼好的一句中文。 */
    fun info(message: String) {
        Log.i(TAG, message)
    }

    /** 记录失败。参数 error 可以为空，只留一句说明。 */
    fun error(message: String, error: Throwable? = null) {
        if (error == null) {
            Log.e(TAG, message)
        } else {
            Log.e(TAG, message, error)
        }
    }
}
