package com.phonemirror.app.files

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.phonemirror.app.control.MirrorAccessibilityService
import com.phonemirror.app.util.AppLog
import java.io.File

/**
 * 把收到的文件交给别的应用去发，比如微信。
 * 功能：手机上正开着的应用能接收文件，就直接交给它。否则弹出系统的分享面板让用户选。
 * 注意：安卓不允许把文件直接塞进某个聊天窗口，只能走「分享」，所以微信会先让选发给谁。
 */
object FileSharer {
    /**
     * 打开分享。
     * 参数 files 是刚收完的一个或几个文件。
     * 返回值是一句给 Mac 看的话。
     */
    fun share(context: Context, files: List<File>): String {
        if (files.isEmpty()) return "没有收到文件"
        return try {
            // ------------ 给文件生成别的应用能读的地址 ---------------
            val uris = ArrayList(files.map { FileProvider.getUriForFile(context, "${context.packageName}.files", it) })
            val types = files.map { mimeType(it) }.distinct()
            val send = if (uris.size == 1) {
                Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            }
            send.type = if (types.size == 1) types[0] else "*/*"
            val clip = ClipData.newRawUri(null, uris[0])
            uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
            send.clipData = clip
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

            // ------------ 正开着的应用能收就直接给它，否则让用户选 ---------------
            val front = MirrorAccessibilityService.foregroundPackage()?.takeIf { it != context.packageName }
            // 一个应用可能有几个入口，比如微信有「发送给朋友」和「收藏」，取排在最前面的那个，省得再选一次
            val target = front?.let {
                context.packageManager.queryIntentActivities(Intent(send).setPackage(it), 0).firstOrNull()?.activityInfo
            }
            val launch = if (target != null) send.setClassName(target.packageName, target.name) else Intent.createChooser(send, "发送到")
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            // 从辅助功能服务里打开页面，系统才允许应用在后台弹出界面
            (MirrorAccessibilityService.instance ?: context).startActivity(launch)
            AppLog.info("------------- 已打开分享，${files.size} 个文件，交给 ${target?.name ?: "系统分享面板"} -------------")
            "文件到手机了，在画面里选发给谁"
        } catch (error: Exception) {
            AppLog.error("打开分享失败", error)
            "文件到手机了，但是没能打开分享"
        }
    }

    /** 按扩展名猜文件类型。猜不出来就说是普通文件。 */
    private fun mimeType(file: File): String {
        val extension = file.extension.lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
    }
}
