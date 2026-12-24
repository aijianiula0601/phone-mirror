package com.phonemirror.app.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.InputMethod
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi
import com.phonemirror.app.capture.DisplaySize
import com.phonemirror.app.net.PointerCommand
import com.phonemirror.app.net.Protocol
import com.phonemirror.app.privacy.BankGuard
import com.phonemirror.app.privacy.InstallGuard
import com.phonemirror.app.util.AppLog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * 把 Mac 上的鼠标和键盘变成手机上的手势。
 * 功能：点击、滑动、返回、主页、最近任务、锁屏，以及往输入框里打字。
 * 注意：用户必须在系统设置里亲手打开这个服务。没打开时只能看画面，不能点。
 */
class MirrorAccessibilityService : AccessibilityService() {
    @Volatile
    private var alive = false
    private var brightnessView: View? = null
    internal val installGuard = InstallGuard(this)
    private val pointerController = PointerController(this) { token ->
        alive && inputSession?.invoke() === token && !BankGuard.blocked()
    }
    /** 仅记系统标记的密码输入焦点，不读取密码文本。给截图、键盘和手势共用。 */
    @Volatile var passwordFocused = false
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        alive = true
        instance = this
        AppLog.info("------------- 辅助功能已连接 -------------")
        BankGuard.prepare(this)
        watchInstallations()
        onAvailabilityChanged?.invoke()
    }

    override fun onDestroy() {
        alive = false
        installGuard.clear()
        pointerController.cancel()
        applyOverlayBrightness(null)
        if (instance === this) instance = null
        AppLog.info("------------- 辅助功能已断开 -------------")
        onAvailabilityChanged?.invoke()
        super.onDestroy()
    }

    /**
     * 用一个看不见的小窗口改这块屏幕的亮度。三星要靠这个，只改系统设置屏幕往往不变。
     * 参数 level 是 0 到 100。null 表示撤掉小窗口，亮度交还给系统。只在主线程调用。
     * 注意：最暗使用 1/255，三星收到 0 会关屏。荣耀、华为由调用方跳过窗口亮度设置。
     */
    private fun applyOverlayBrightness(level: Int?) {
        if (level != null && (!alive || instance !== this)) return
        val current = brightnessView
        try {
            val manager = getSystemService(WINDOW_SERVICE) as WindowManager
            if (level == null) {
                if (current != null) {
                    brightnessView = null
                    manager.removeView(current)
                    AppLog.info("------------- 窗口亮度已撤掉 -------------")
                }
                return
            }
            val params = (current?.layoutParams as? WindowManager.LayoutParams) ?: WindowManager.LayoutParams(
                1,
                1,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.TRANSLUCENT,
            ).apply { gravity = Gravity.TOP or Gravity.START }
            // 只调整手机背光，不叠加会一起传到电脑的黑色遮罩。
            params.screenBrightness = (level / 100f).coerceIn(1f / 255f, 1f)
            if (current == null) {
                val view = View(this)
                manager.addView(view, params)
                brightnessView = view
                view.postDelayed({
                    // 系统可能在两次刷新间撤走窗口；延迟回调单独处理异常，避免整个进程退出。
                    if (alive && brightnessView === view && view.isAttachedToWindow) {
                        try {
                            manager.updateViewLayout(view, view.layoutParams)
                        } catch (error: RuntimeException) {
                            AppLog.error("系统已无法刷新亮度窗口", error)
                        }
                    }
                }, 250)
            } else {
                manager.updateViewLayout(current, params)
            }
            AppLog.info("------------- 窗口亮度定在 ${level}% -------------")
        } catch (error: Exception) {
            AppLog.error("调整窗口亮度失败", error)
        }
    }

    /** 仅在投屏期间监听安装窗口。无参数、无返回值，辅助服务重连后也要先检查已有窗口。 */
    private fun watchInstallations() {
        installGuard.clear()
        val refresh = onWindowChanged ?: return
        installGuard.onChanged = refresh
        installGuard.prepare()
    }

    /**
     * 窗口切换时核对当前应用、密码和安装界面。安装窗口只读，银行和未共享应用继续遮挡。
     * 参数 event 是系统送来的辅助功能事件。空事件忽略。
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val type = event?.eventType ?: return
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && type != AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
            type != AccessibilityEvent.TYPE_VIEW_FOCUSED && type != AccessibilityEvent.TYPE_VIEW_CLICKED) return
        passwordFocused = try {
            (type == AccessibilityEvent.TYPE_VIEW_FOCUSED && event.isPassword) ||
                rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.isPassword == true
        } catch (error: RuntimeException) {
            AppLog.error("无法确认输入焦点的隐私状态", error)
            true
        }
        if (onWindowChanged != null && (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || type == AccessibilityEvent.TYPE_WINDOWS_CHANGED)) {
            installGuard.refresh(event)
        }
        BankGuard.onForeground(event.packageName?.toString())
        BankGuard.syncFromAccessibility()
        onWindowChanged?.invoke()
    }

    /** 系统要求中断时结束原触点。无参数和返回值，避免继续发送移动。 */
    override fun onInterrupt() = pointerController.cancel()

    /**
     * 在主线程执行一段操作，最多等 800 毫秒。
     * 参数 block 的返回值是要告诉 Mac 的失败原因，成功时返回 null。
     * 注意：不要在主线程里调用，否则会卡住。
     */
    private fun runOnMain(block: () -> String?): String? {
        val token = inputSession?.invoke() ?: return "当前连接已结束或需要解锁"
        val box = AtomicReference<String?>(null)
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                val allowed = !phoneSettingsVisible && installGuard.allowsInput() && inputSession?.invoke() === token && !BankGuard.blocked()
                box.set(if (allowed) block() else "当前画面不能操作")
            } catch (error: Exception) {
                AppLog.error("执行手机操作失败", error)
                box.set("这次操作失败了")
            } finally {
                latch.countDown()
            }
        }
        latch.await(800, TimeUnit.MILLISECONDS)
        return box.get()
    }

    /** 点击。参数是以左上角为原点的比例坐标。无返回值，短按只持续 20 毫秒，避免额外等待抬手。 */
    private fun performTap(xNorm: Float, yNorm: Float) {
        if (!alive) return
        val (x, y) = toPixel(xNorm, yNorm)
        dispatchPath(x, y, x + 1f, y, 20)
    }

    /** 滑动或长按。起点终点几乎重合时当成按住。durationMs 是按住的毫秒数。 */
    private fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Int) {
        if (!alive) return
        val (px1, py1) = toPixel(x1, y1)
        var (px2, py2) = toPixel(x2, y2)
        if (abs(px1 - px2) < 1f && abs(py1 - py2) < 1f) px2 = px1 + 1f
        dispatchPath(px1, py1, px2, py2, durationMs.coerceIn(40, 5000).toLong())
    }

    /** 把比例坐标换成这块屏幕上的像素。 */
    private fun toPixel(xNorm: Float, yNorm: Float): Pair<Float, Float> {
        val (width, height) = DisplaySize.realPixels(this)
        val x = xNorm.coerceIn(0f, 1f) * (width - 1)
        val y = yNorm.coerceIn(0f, 1f) * (height - 1)
        return x to y
    }

    /** 发出一条手势。失败只记日志，不打断投屏。 */
    private fun dispatchPath(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        pointerController.reset()
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCancelled(gestureDescription: GestureDescription?) {
                AppLog.error("手势被系统取消")
            }
        }, null)
        if (!accepted) AppLog.error("系统没有接受这次手势")
    }

    /**
     * 拿到系统给辅助功能的打字通道，可以像输入法一样在光标处写字、删字、按回车。
     * 返回 null 表示用不了：系统低于安卓 13，或者手机上现在没有输入框在等输入。
     */
    private fun typingChannel(): InputMethod.AccessibilityInputConnection? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        val method = inputMethod ?: return null
        return if (method.currentInputStarted) method.currentInputConnection else null
    }

    /**
     * 通过打字通道执行一个按键，效果和手机接了一把实体键盘一样。
     * 参数 channel 是打字通道，code 用 Protocol.KEY_ 开头的常量，modifiers 用 Protocol.MOD_ 开头的常量。
     * 回车的规矩：输入框自己带「发送」「搜索」这类动作就触发它。没有的话看输入框旁边有没有「发送」按钮，
     * 有就替用户点一下（微信聊天就是这种），都没有才换行。
     */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun pressKey(channel: InputMethod.AccessibilityInputConnection, code: Int, modifiers: Int) {
        val shift = modifiers and Protocol.MOD_SHIFT != 0
        val word = modifiers and Protocol.MOD_WORD != 0
        when (code) {
            Protocol.KEY_BACKSPACE -> sendKey(channel, KeyEvent.KEYCODE_DEL, false, word)
            Protocol.KEY_DELETE -> sendKey(channel, KeyEvent.KEYCODE_FORWARD_DEL, false, word)
            Protocol.KEY_TAB -> sendKey(channel, KeyEvent.KEYCODE_TAB, shift, false)
            Protocol.KEY_LEFT -> sendKey(channel, KeyEvent.KEYCODE_DPAD_LEFT, shift, word)
            Protocol.KEY_RIGHT -> sendKey(channel, KeyEvent.KEYCODE_DPAD_RIGHT, shift, word)
            Protocol.KEY_UP -> sendKey(channel, KeyEvent.KEYCODE_DPAD_UP, shift, false)
            Protocol.KEY_DOWN -> sendKey(channel, KeyEvent.KEYCODE_DPAD_DOWN, shift, false)
            Protocol.KEY_LINE_START -> sendKey(channel, KeyEvent.KEYCODE_MOVE_HOME, shift, false)
            Protocol.KEY_LINE_END -> sendKey(channel, KeyEvent.KEYCODE_MOVE_END, shift, false)
            Protocol.KEY_TEXT_START -> sendKey(channel, KeyEvent.KEYCODE_MOVE_HOME, shift, true)
            Protocol.KEY_TEXT_END -> sendKey(channel, KeyEvent.KEYCODE_MOVE_END, shift, true)
            Protocol.KEY_SELECT_ALL -> channel.performContextMenuAction(android.R.id.selectAll)
            Protocol.KEY_COPY -> channel.performContextMenuAction(android.R.id.copy)
            Protocol.KEY_CUT -> channel.performContextMenuAction(android.R.id.cut)
            Protocol.KEY_UNDO -> channel.performContextMenuAction(android.R.id.undo)
            Protocol.KEY_REDO -> channel.performContextMenuAction(android.R.id.redo)
            Protocol.KEY_ENTER -> {
                val options = inputMethod?.currentInputEditorInfo?.imeOptions ?: 0
                val action = options and EditorInfo.IME_MASK_ACTION
                val hasAction = options and EditorInfo.IME_FLAG_NO_ENTER_ACTION == 0 &&
                    action != EditorInfo.IME_ACTION_NONE &&
                    action != EditorInfo.IME_ACTION_UNSPECIFIED
                // 先找旁边的「发送」。微信聊天框有时也声明了发送动作，但真正发出去靠的是旁边那个按钮
                when {
                    clickSendButton() -> Unit
                    hasAction -> channel.performEditorAction(action)
                    else -> sendKey(channel, KeyEvent.KEYCODE_ENTER, false, false)
                }
            }
        }
    }

    /**
     * 按下再松开一个键。
     * 参数 keyCode 用 KeyEvent.KEYCODE_ 开头的常量。shift 为 true 是按着 Shift，用来选中文字。
     * ctrl 为 true 是按着 Ctrl，安卓里表示按词移动、按词删除，或者跳到全文开头结尾。
     * 注意：输入框是靠真的收到 Shift 键按下才开始选中的，所以 Shift 要单独按下、最后再松开。
     */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun sendKey(channel: InputMethod.AccessibilityInputConnection, keyCode: Int, shift: Boolean, ctrl: Boolean) {
        val now = SystemClock.uptimeMillis()
        val shiftMeta = if (shift) KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON else 0
        val meta = shiftMeta or (if (ctrl) KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON else 0)
        if (shift) channel.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, 0, shiftMeta))
        channel.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, meta))
        channel.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, meta))
        if (shift) channel.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT, 0, 0))
    }

    /**
     * 打字通道用不了时的按键处理。
     * 方向键当成滑动，用来翻页。退格和回车用老办法改输入框。其他按键需要先点中一个输入框。
     */
    private fun pressKeyWithoutChannel(code: Int): String? {
        when (code) {
            Protocol.KEY_UP -> performSwipe(0.5f, 0.62f, 0.5f, 0.38f, 180)
            Protocol.KEY_DOWN -> performSwipe(0.5f, 0.38f, 0.5f, 0.62f, 180)
            Protocol.KEY_LEFT -> performSwipe(0.62f, 0.5f, 0.38f, 0.5f, 180)
            Protocol.KEY_RIGHT -> performSwipe(0.38f, 0.5f, 0.62f, 0.5f, 180)
            else -> {
                val node = findEditable() ?: return "先在画面里点一下输入框"
                when (code) {
                    Protocol.KEY_BACKSPACE -> {
                        val current = currentText(node)
                        if (current.isNotEmpty() && !setText(node, dropLastCodePoint(current))) return "这个输入框删不掉字"
                    }
                    Protocol.KEY_ENTER -> {
                        val entered = clickSendButton() || Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                        if (!entered) return "这个输入框没有回车"
                    }
                }
            }
        }
        return null
    }

    /**
     * 替用户点一下输入框旁边的「发送」按钮。
     * 微信这类聊天输入框，回车默认只是换行，要发出去得点旁边的按钮，所以回车时先来这里找一找。
     * 返回 true 表示点到了。旁边没有发送按钮时返回 false，调用方再按普通回车处理。
     * 注意：只认输入框右边、和输入框差不多高的「发送」。聊天记录里别人发的「发送」两个字、写邮件时顶上的发送，都不算。
     */
    private fun clickSendButton(): Boolean {
        val input = findEditable()
        val root = input?.window?.root ?: rootInActiveWindow ?: return false
        val inputBounds = Rect()
        input?.getBoundsInScreen(inputBounds)
        val screenHeight = DisplaySize.realPixels(this).second
        val bounds = Rect()
        for (label in SEND_LABELS) {
            for (node in root.findAccessibilityNodeInfosByText(label)) {
                if (!looksLikeSend(node, label)) continue
                node.getBoundsInScreen(bounds)
                if (!besideInput(bounds, input, inputBounds, screenHeight)) continue
                if (pressSend(node, label)) return true
            }
        }
        return false
    }

    /**
     * 这个节点是不是「发送」按钮本身。
     * 参数 node 是找到的节点，label 是要核对的字。
     * 名字必须一字不差，而且节点得看得见、能用。聊天内容那种又宽又高的文字不算按钮。
     */
    private fun looksLikeSend(node: AccessibilityNodeInfo, label: String): Boolean {
        // findAccessibilityNodeInfosByText 是按「包含」找的，这里再要求一字不差
        val name = (node.text?.takeIf { it.isNotBlank() } ?: node.contentDescription)?.toString()?.trim()
        if (!label.equals(name, ignoreCase = true) || !node.isEnabled) return false
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (bounds.width() <= 0 || bounds.height() <= 0) return false
        // 有的应用不把按钮标成「对用户可见」，但位置是对的，所以不拿 isVisibleToUser 卡死
        val screenHeight = DisplaySize.realPixels(this).second
        return bounds.height() < screenHeight / 4
    }

    /**
     * 发送按钮是不是就在输入框旁边。
     * 参数 bounds 是按钮位置，input 是输入框，没有输入框时为 null，inputBounds 是输入框位置，screenHeight 是屏幕高度。
     * 有输入框时：按钮要和输入框在同一条横带上，并且在输入框右边。
     * 没有输入框时：按钮要在屏幕下半截，聊天输入栏就在那里。
     */
    private fun besideInput(bounds: Rect, input: AccessibilityNodeInfo?, inputBounds: Rect, screenHeight: Int): Boolean {
        if (input == null) return bounds.centerY() > screenHeight * 0.55f
        val slack = (inputBounds.height() * 0.6f).toInt().coerceAtLeast(24)
        val sameBand = bounds.bottom > inputBounds.top - slack && bounds.top < inputBounds.bottom + slack
        val onTheRight = bounds.centerX() >= inputBounds.centerX()
        return sameBand && onTheRight
    }

    /**
     * 点这个发送按钮。自己能点就点自己，否则往上找能点的父节点。都点不动时，改成在按钮中心点一下。
     * 参数 node 是发送按钮，label 只用来写日志。
     * 返回 true 表示已经点了，或者已经发出了点击手势。
     */
    private fun pressSend(node: AccessibilityNodeInfo, label: String): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 5) {
            if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                AppLog.info("------------- 回车：替用户点了「${label}」 -------------")
                return true
            }
            current = current.parent
            depth += 1
        }
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val (width, height) = DisplaySize.realPixels(this)
        if (bounds.isEmpty || width <= 1 || height <= 1) return false
        performTap(bounds.exactCenterX() / width, bounds.exactCenterY() / height)
        AppLog.info("------------- 回车：在「${label}」上点了一下 -------------")
        return true
    }

    /**
     * 找到当前正在输入的框。没有聚焦的输入框时返回 null。
     * 注意：微信的输入框有时不把自己标成可编辑，但它是 EditText，这里也认。
     */
    private fun findEditable(): AccessibilityNodeInfo? {
        focusedInput(findFocus(AccessibilityNodeInfo.FOCUS_INPUT))?.let { return it }
        val root = rootInActiveWindow ?: return null
        return focusedInput(root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT))
    }

    /** 这个节点是不是正在输入的框。可编辑，或者类名是输入框，都算。参数 node 可以为 null。 */
    private fun focusedInput(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable) return node
        val name = node.className?.toString() ?: return null
        return if (name.endsWith("EditText")) node else null
    }

    /** 输入框里现在的文字。框是空的、只显示灰色提示语时返回空字符串。 */
    private fun currentText(node: AccessibilityNodeInfo): String {
        return if (node.isShowingHintText) "" else node.text?.toString() ?: ""
    }

    /** 用辅助功能把输入框的文字整段换掉。返回值 false 表示这个框不让程序写。 */
    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /** 删掉最后一个字，表情符号按一个字算，不会拆成半个。 */
    private fun dropLastCodePoint(text: String): String {
        if (text.isEmpty()) return text
        val cut = text.offsetByCodePoints(text.length, -1)
        return text.substring(0, cut)
    }

    companion object {
        /** 各种语言里「发送」按钮上写的字。 */
        private val SEND_LABELS = listOf("发送", "傳送", "Send")
        private const val DISABLED = "手机上还没允许电脑操作，现在只能看不能点。打开手机上的「手镜」，按第 1 步做"
        private val mainHandler = Handler(Looper.getMainLooper())

        @Volatile
        var instance: MirrorAccessibilityService? = null

        /** 投屏服务提供的实时检查。延迟到主线程的输入执行前还要确认手机仍已解锁、连接仍获授权。 */
        @Volatile var onWindowChanged: (() -> Unit)? = null
            set(value) {
                field = value
                instance?.watchInstallations()
            }
        @Volatile var inputSession: (() -> Any?)? = null
        /** 手机设置页和它弹出的权限对话框只能在本机操作，远程键盘和手势不能给自己授权。 */
        @Volatile var phoneSettingsVisible = false
            set(value) {
                field = value
                if (value) instance?.pointerController?.cancel()
            }

        /** 在主线程复核输入。systemButton 表示系统导航，pointer 交给触点控制器在按下前检查，action 不跨连接执行。返回拒绝提示或 null。 */
        private fun postInput(systemButton: Boolean = false, pointer: Boolean = false, action: (Any) -> Unit): String? {
            if (!systemButton && phoneSettingsVisible) return "请在手机上操作手镜设置"
            val token = inputSession?.invoke() ?: return "当前连接已结束或需要解锁"
            mainHandler.post {
                if (!pointer && instance?.installGuard?.allowsInput() != true) return@post
                if ((systemButton || !phoneSettingsVisible) && inputSession?.invoke() === token && !BankGuard.blocked()) action(token)
            }
            return null
        }

        /** 将 command 交给主线程的手势控制器，返回错误提示或 null。每条输入都要重新核对画面权限。 */
        fun pointer(command: PointerCommand): String? {
            val service = instance ?: return DISABLED
            val receivedAt = SystemClock.uptimeMillis()
            return postInput(pointer = true) { token -> service.pointerController.accept(command, token, receivedAt) }
        }

        /** 释放 token 对应的触点。无返回值，在主线程处理，过期回调不影响后来连接的电脑。 */
        fun cancelPointer(token: Any) {
            val service = instance ?: return
            mainHandler.post { service.pointerController.cancel(token) }
        }

        /** 辅助功能被打开或关掉时通知投屏服务。只在投屏过程中有人听。 */
        @Volatile
        var onAvailabilityChanged: (() -> Unit)? = null

        /**
         * 用小窗口改屏幕亮度。三星上只改系统设置，屏幕常常不动，所以要走这里。
         * 参数 level 是 0 到 100，null 表示撤掉。辅助功能没开时返回 false。
         */
        fun setOverlayBrightness(level: Int?): Boolean {
            val service = instance ?: return level == null
            mainHandler.post { service.applyOverlayBrightness(level) }
            return true
        }

        /**
         * 系统设置里是否已经允许手镜。
         * 参数 context 用来读系统设置。返回值 true 表示开关是开的。
         * 注意：开关刚打开的一瞬间，服务可能还没连上。
         */
        fun isEnabled(context: Context): Boolean {
            val component = ComponentName(context, MirrorAccessibilityService::class.java)
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false
            return enabled.split(':').any { part ->
                ComponentName.unflattenFromString(part) == component
            }
        }

        /** 点击。成功返回 null，辅助功能没开时返回一句给 Mac 看的说明。 */
        fun tap(x: Float, y: Float): String? {
            if (BankGuard.blocked()) return BankGuard.refuseMessage()
            val service = instance ?: return DISABLED
            return postInput { service.performTap(x, y) }
        }

        /** 滑动。坐标都是 0 到 1。 */
        fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Int): String? {
            if (BankGuard.blocked()) return BankGuard.refuseMessage()
            val service = instance ?: return DISABLED
            return postInput { service.performSwipe(x1, y1, x2, y2, durationMs) }
        }

        /**
         * 把 Mac 上打的字写进手机当前的输入框。
         * 优先走打字通道，写在光标所在的位置。通道用不了时退回老办法，接在原有文字的最后面。
         * 成功返回 null，否则返回一句给 Mac 看的提示。
         */
        fun insertText(text: String): String? {
            if (BankGuard.blocked()) return BankGuard.refuseMessage()
            val service = instance ?: return DISABLED
            return service.runOnMain {
                val channel = service.typingChannel()
                if (channel != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    channel.commitText(text, 1, null)
                    return@runOnMain null
                }
                AppLog.info("打字通道用不了，改用整段替换的老办法")
                val node = service.findEditable() ?: return@runOnMain "先在画面里点一下输入框，再打字"
                if (service.setText(node, service.currentText(node) + text)) null else "这个输入框不让写入"
            }
        }

        /**
         * 键盘上不是文字的按键：退格、回车、方向键、全选、复制、撤销等。
         * 参数 code 用 Protocol.KEY_ 开头的常量，modifiers 用 Protocol.MOD_ 开头的常量。
         * 成功返回 null，否则返回一句给 Mac 看的提示。
         */
        fun key(code: Int, modifiers: Int): String? {
            if (BankGuard.blocked()) return BankGuard.refuseMessage()
            val service = instance ?: return DISABLED
            return service.runOnMain {
                val channel = service.typingChannel()
                if (channel != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    service.pressKey(channel, code, modifiers)
                    null
                } else {
                    service.pressKeyWithoutChannel(code)
                }
            }
        }

        /**
         * 输入框里现在选中的文字，复制、剪切时用来同步给 Mac 的剪贴板。
         * 没选中东西、没有输入框在输入、或者系统低于安卓 13 时返回 null。
         */
        fun selectedText(): String? {
            if (BankGuard.blocked()) return null
            val service = instance ?: return null
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
            val box = AtomicReference<String?>(null)
            service.runOnMain {
                // 前后各取 0 个字，拿回来的就只有选中的那一段
                val around = service.typingChannel()?.getSurroundingText(0, 0, 0)
                if (around != null) {
                    box.set(around.text.subSequence(around.selectionStart, around.selectionEnd).toString())
                }
                null
            }
            return box.get()?.takeIf { it.isNotEmpty() }
        }

        /** 手机上正开着的应用的包名，比如微信。辅助功能没开或者读不到时返回 null。 */
        fun foregroundPackage(): String? {
            return instance?.rootInActiveWindow?.packageName?.toString()
        }

        /** 返回、主页、最近任务或锁屏。code 来自 BUTTON 常量，返回错误提示或 null，锁屏后由服务处理重连。 */
        fun button(code: Int): String? {
            if (BankGuard.blocked()) return BankGuard.refuseMessage()
            val service = instance ?: return DISABLED
            if (code == Protocol.BUTTON_LOCK && Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                return "这台手机的系统太旧，不能从电脑锁屏"
            }
            return postInput(systemButton = true) {
                service.pointerController.cancel()
                when (code) {
                    Protocol.BUTTON_BACK -> service.performGlobalAction(GLOBAL_ACTION_BACK)
                    Protocol.BUTTON_HOME -> service.performGlobalAction(GLOBAL_ACTION_HOME)
                    Protocol.BUTTON_RECENTS -> service.performGlobalAction(GLOBAL_ACTION_RECENTS)
                    Protocol.BUTTON_LOCK -> service.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                }
            }
        }

        /** 回到桌面。第一次连上时用，避免验证码一直占着画面。 */
        fun home() {
            button(Protocol.BUTTON_HOME)
        }
    }
}
