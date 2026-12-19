package com.phonemirror.app.files

import android.content.Context
import com.phonemirror.app.util.AppLog
import java.io.File
import java.io.FileOutputStream

/**
 * 接收 Mac 拖过来的文件。
 * 功能：一次拖进来的一个或几个文件先存到应用自己的缓存目录，全部收完后交给 FileSharer 去发。
 * 注意：只在收消息的那一个线程里用，不要多线程同时调用。
 */
class FileReceiver(private val context: Context) {
    private val batch = mutableListOf<File>()
    private var folder: File? = null
    private var output: FileOutputStream? = null
    private var expected = 0L
    private var written = 0L

    /**
     * 开始收一个文件。
     * 参数 name 是 Mac 上的文件名，size 是字节数。
     * 返回 null 表示可以开始收，否则是一句给 Mac 看的失败原因。
     */
    fun begin(name: String, size: Long): String? {
        closeCurrent()
        return try {
            val dir = folder ?: File(context.cacheDir, "${FOLDER}/${System.currentTimeMillis()}").also { folder = it }
            dir.mkdirs()
            val file = uniqueFile(dir, safeName(name))
            output = FileOutputStream(file)
            batch.add(file)
            expected = size
            written = 0
            AppLog.info("------------- 开始接收文件 ${file.name}，共 ${size} 字节 -------------")
            null
        } catch (error: Exception) {
            AppLog.error("创建文件失败", error)
            reset()
            "手机上存不下这个文件"
        }
    }

    /**
     * 收到文件的一段内容，接着写进去。
     * 返回 null 表示写好了。前面已经失败过时直接忽略，也返回 null。
     */
    fun chunk(bytes: ByteArray): String? {
        val stream = output ?: return null
        return try {
            stream.write(bytes)
            written += bytes.size
            null
        } catch (error: Exception) {
            AppLog.error("写文件失败", error)
            reset()
            "手机空间不够，文件没收完"
        }
    }

    /**
     * 一个文件发完了。
     * 参数 last 为 true 表示这一次拖进来的文件全部到齐，可以去发了。
     * 返回值是一句给 Mac 看的话，不需要说什么时返回 null。
     */
    fun end(last: Boolean): String? {
        if (output == null) return null
        closeCurrent()
        if (written != expected) {
            AppLog.error("文件不完整，应有 ${expected} 字节，只收到 ${written} 字节")
            reset()
            return "文件没收完整，再拖一次试试"
        }
        AppLog.info("------------- 文件接收完成，${written} 字节 -------------")
        if (!last) return null
        val files = batch.toList()
        batch.clear()
        folder = null
        return FileSharer.share(context, files)
    }

    /** 电脑断开或出错时调用：关掉正在写的文件，把这一批没收完的删掉。 */
    fun reset() {
        closeCurrent()
        folder?.deleteRecursively()
        folder = null
        batch.clear()
    }

    /** 关掉正在写的文件。没有在写就什么都不做。 */
    private fun closeCurrent() {
        try {
            output?.close()
        } catch (error: Exception) {
            AppLog.error("关闭文件失败", error)
        }
        output = null
    }

    /** 去掉文件名里的路径，免得写到别的目录去。空名字换成「文件」。 */
    private fun safeName(name: String): String {
        val plain = name.substringAfterLast('/').substringAfterLast('\\').trim()
        return if (plain.isEmpty() || plain == "." || plain == "..") "文件" else plain
    }

    /** 同一批里有重名文件时，在前面加上序号。 */
    private fun uniqueFile(dir: File, name: String): File {
        var file = File(dir, name)
        var index = 2
        while (file.exists()) {
            file = File(dir, "${index}-${name}")
            index += 1
        }
        return file
    }

    companion object {
        /** 缓存目录里放收到文件的子目录，要和 res/xml/file_paths.xml 里写的一致。 */
        const val FOLDER = "incoming"

        /** 每次开始投屏时清掉以前收到的文件，免得越积越多。 */
        fun clearOld(context: Context) {
            File(context.cacheDir, FOLDER).deleteRecursively()
        }
    }
}
