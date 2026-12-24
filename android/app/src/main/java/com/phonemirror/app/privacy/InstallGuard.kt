package com.phonemirror.app.privacy

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.phonemirror.app.util.AppLog

/**
 * 根据 service 暴露的可交互窗口限制电脑输入，不修改手机自身的安装权限。
 * 窗口查询在主线程进行，画面和网络线程只读 blocked，避免每帧反复查询系统。
 */
internal class InstallGuard(private val service: AccessibilityService) {
    @Volatile var blocked = false
        private set
    private val discovered = mutableSetOf<String>()
    private val handler = Handler(Looper.getMainLooper())
    private var protectedWindow: Int? = null
    private var windowReady = false
    private var resumeAt = 0L
    private val recheck = Runnable {
        if (refresh()) onChanged?.invoke()
    }
    var onChanged: (() -> Unit)? = null

    /** 投屏启动时查一次本机能打开应用市场和 APK 的程序。无参数、无返回值，忽略接收任意文件的普通应用。 */
    fun prepare() {
        discovered.clear()
        try {
            val market = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MARKET)
            val details = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=${service.packageName}"))
            val apk = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://${service.packageName}/app.apk"), APK)
            for (intent in listOf(market, details, apk)) {
                val matches = service.packageManager.queryIntentActivities(intent, PackageManager.GET_RESOLVED_FILTER)
                for (match in matches) {
                    if (intent === apk && match.filter?.typesIterator()?.asSequence()?.contains(APK) != true) continue
                    discovered.add(match.activityInfo.packageName)
                }
            }
            AppLog.info("------------- 已识别 ${discovered.size} 个系统登记的安装和商店入口 -------------")
        } catch (error: RuntimeException) {
            AppLog.error("读取安装器列表失败，继续检查已知安装器和当前页面", error)
        }
        refresh()
    }

    /** 投屏或辅助服务结束时取消延迟复核。无参数、无返回值，不能保留旧连接的回调。 */
    fun clear() {
        handler.removeCallbacks(recheck)
        onChanged = null
        protectedWindow = null
        resumeAt = 0L
        windowReady = false
        blocked = false
    }

    /**
     * 结合可选的窗口事件 event 复核前台和分屏窗口。返回只读状态是否变化，供调用方立即取消旧手势。
     * 安装器属于银行保护里的临时窗口，这里单独检查，不能因为上层弹窗解除下层原有的隐私遮挡。
     */
    fun refresh(event: AccessibilityEvent? = null): Boolean {
        val changedWindow = event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        val eventPackage = event?.packageName?.toString().orEmpty()
        val eventClass = event?.className?.toString().orEmpty()
        val installEvent = changedWindow && (InstallRules.isInstaller(eventPackage, discovered) || InstallRules.isInstallScreen(eventClass))
        if (installEvent) protectedWindow = event.windowId
        else if (changedWindow && event.windowId == protectedWindow && eventClass.endsWith("Activity")) protectedWindow = null
        val next = try {
            val root = service.rootInActiveWindow
            windowReady = root != null
            val visible = service.windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            if (!installEvent && root != null && root.windowId != protectedWindow && visible.none { it.id == protectedWindow }) {
                protectedWindow = null
            }
            when {
                installEvent || protectedWindow != null -> true
                root == null -> blocked
                protectedRoot(root) -> true
                else -> visible.any { it.id != root.windowId && it.root?.let(::protectedRoot) == true }
            }
        } catch (error: RuntimeException) {
            AppLog.error("安装窗口检查失败，暂时停止远程输入", error)
            true
        }
        // 安装器切换确认页时可能短暂露出下层窗口，等切换稳定后再放开，防止连点穿透。
        if (next) resumeAt = 0L
        if (!next && blocked) {
            val now = SystemClock.uptimeMillis()
            if (resumeAt == 0L) resumeAt = now + 240L
            handler.removeCallbacks(recheck)
            if (now < resumeAt) {
                handler.postAtTime(recheck, resumeAt)
                return false
            }
            resumeAt = 0L
        }
        // 等待异步布局完成再核对一次。原地关闭弹窗也可能没有窗口事件，保护期间需定时复核。
        if (onChanged != null && (next || event != null)) {
            handler.removeCallbacks(recheck)
            handler.postDelayed(recheck, if (next) 600 else 320)
        }
        if (next == blocked) return false
        blocked = next
        AppLog.info("------------- 安装和更新页面只读 ${next} -------------")
        return true
    }

    /** 新触摸和按键执行前再次核验。无参数，返回能否输入。窗口正在切换时丢弃这次输入，不延后补点。 */
    fun allowsInput(): Boolean {
        if (refresh()) onChanged?.invoke()
        return !blocked && windowReady
    }

    /** 检查 root 下可见的操作控件。只读标签，不记录内容。Compose 的标签可能在可点击容器的子节点上。 */
    private fun protectedRoot(root: AccessibilityNodeInfo): Boolean {
        val packageName = root.packageName?.toString().orEmpty()
        if (InstallRules.isInstaller(packageName, discovered)) return true
        if (InstallRules.isInstallScreen(root.className?.toString().orEmpty())) return true
        // 使用系统预取的节点树，避免每个关键词都跨进程查一遍。长列表只检查当前可见区域。
        val nodes = ArrayDeque<AccessibilityNodeInfo>()
        nodes.add(root)
        var remaining = 160
        while (nodes.isNotEmpty() && remaining-- > 0) {
            val node = nodes.removeFirst()
            if (node.isPassword || node.isEditable) continue
            if (node.isVisibleToUser && (InstallRules.isInstallAction(node.text?.toString().orEmpty()) ||
                    InstallRules.isInstallAction(node.contentDescription?.toString().orEmpty()))) {
                val parent = node.parent
                if (node.isClickable || node.className?.toString()?.endsWith("Button") == true || parent?.isCheckable == true ||
                    (parent?.isClickable == true && parent.className == "android.view.View")) return true
            }
            val count = minOf(node.childCount, remaining - nodes.size)
            for (index in 0 until count) node.getChild(index)?.let(nodes::addLast)
        }
        return false
    }

    private companion object {
        const val APK = "application/vnd.android.package-archive"
    }
}
