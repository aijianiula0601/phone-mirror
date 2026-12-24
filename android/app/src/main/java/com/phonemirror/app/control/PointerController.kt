package com.phonemirror.app.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewConfiguration
import com.phonemirror.app.capture.DisplaySize
import com.phonemirror.app.net.PointerCommand
import com.phonemirror.app.util.AppLog
import kotlin.math.abs
import kotlin.math.sign

/**
 * 将 Mac 的实时位置串成一次单指触摸。service 提供系统手势接口，allowed 核对连接及共享权限。
 * 只在主线程运行。系统一次执行一段，执行期间只保留最新目标，松手后不回放积压轨迹。
 */
internal class PointerController(
    private val service: MirrorAccessibilityService,
    private val allowed: (Any) -> Boolean,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var active: Touch? = null

    /**
     * 收到通过验证的 command，token 标识当前连接和可操作画面，receivedAt 是网络收包的单调毫秒。无返回值。
     * 只有开始拖动和滚轮能建立新触点。迟到的移动、抬起不能在另一个页面重新按下。
     */
    fun accept(command: PointerCommand, token: Any, receivedAt: Long) {
        val current = active?.takeIf { it.token === token }
        when (command.phase) {
            PointerCommand.BEGIN -> begin(command, token, receivedAt)
            PointerCommand.WHEEL -> {
                if (command.y2 == 0f) return
                if (current == null || current.ending || !current.track.wheel || !current.track.update(command, receivedAt)) {
                    begin(command, token, receivedAt)
                } else {
                    current.advance(false)
                }
            }
            PointerCommand.MOVE, PointerCommand.END -> {
                if (current == null || current.track.wheel || current.ending) return
                current.track.update(command, receivedAt)
                current.advance(command.phase == PointerCommand.END)
            }
            PointerCommand.CANCEL -> current?.cancelPending()
        }
    }

    /** 用 command 和到包时间 receivedAt 启动 token 对应的手势。无返回值，边缘处不够滑动距离时不模拟点击。 */
    private fun begin(command: PointerCommand, token: Any, receivedAt: Long) {
        // 只在建立新触点前检查窗口内容，同一滚轮手势的连续事件走已有权限标识。
        if (!service.installGuard.allowsInput() || !allowed(token)) return
        val (width, height) = DisplaySize.realPixels(service)
        val slop = ViewConfiguration.get(service).scaledTouchSlop
        val track = PointerTrack(command, width, height, slop, receivedAt)
        val delta = maxOf(abs(track.target.x - track.start.x), abs(track.target.y - track.start.y))
        if (delta <= slop) {
            active?.cancelPending()
            return
        }
        // 新手势会让 Android 取消上一条触摸。先停止旧回调，避免它反过来打断新手势。
        reset()
        val touch = Touch(track, token)
        active = touch
        touch.advance(false)
    }

    /** 新点击或独立手势即将替代原触点。无参数、无返回值，旧手势的回调自动失效。 */
    fun reset() {
        active = null
        handler.removeCallbacksAndMessages(null)
    }

    /** 取消 token 对应的触点，传 null 表示服务结束。无返回值，只释放原指针，绝不发起新的点击。 */
    fun cancel(token: Any? = null) {
        val touch = active ?: return
        if (token != null && token !== touch.token) return
        reset()
        touch.release(false)
    }

    /**
     * 同一个触点的生命周期。track 保存坐标，token 用于在下一段开始前重新验权。
     * 所有回调都检查身份，系统取消或用户切换应用时丢弃未发出的移动。
     */
    private inner class Touch(val track: PointerTrack, val token: Any) : AccessibilityService.GestureResultCallback() {
        private var stroke: GestureDescription.StrokeDescription? = null
        private var sent = track.start
        private var moving = false
        private var lastMotion = 0L
        var ending = false
            private set
        private val idle = Runnable { advance(true) }
        private val nextMove = Runnable { pump() }
        private var cancelling = false
        private var flickStarted = false
        private val timeout = Runnable {
            if (active === this && moving) {
                AppLog.info("连续手势未收到系统回调，释放触点")
                cancel(token)
            }
        }
        private val lift = Runnable {
            if (active === this) finish()
        }

        /** 根据 end 登记松手或下一次静止超时。无返回值，拖动暂时停住时维持原触点，不重复发送同点移动。 */
        fun advance(end: Boolean) {
            ending = end
            handler.removeCallbacks(lift)
            handler.removeCallbacks(idle)
            if (!end) handler.postDelayed(idle, if (track.wheel) 90L else 15_000L)
            pump()
        }

        /** 鼠标失焦或用户取消。无参数和返回值，丢弃尚未送出的位移，当前段完成后只抬手。 */
        fun cancelPending() {
            cancelling = true
            advance(true)
        }

        /** 发送最新一段。无参数和返回值，同一时刻至多一段在途，每段起点与上段终点精确相同。 */
        private fun pump() {
            if (moving || active !== this) return
            handler.removeCallbacks(nextMove)
            if (!allowed(token)) {
                cancel(token)
                return
            }
            if (cancelling || flickStarted || sent == track.target) {
                if (ending) scheduleLift()
                return
            }
            // Android 会对相隔 2～20 毫秒的触点预测下一位置，导致停住后列表冲过目标再回弹。
            // 首段直接落到目标，后续按最大约 45 次/秒取最新位置，实际触点与目标一致。
            val nextAt = lastMotion + 21L
            if (stroke != null && SystemClock.uptimeMillis() < nextAt) {
                handler.postAtTime(nextMove, nextAt)
                return
            }
            move(track.target)
        }

        /** 移动到参数 point 并保持按下。无返回值，下一步需等系统回调，拒绝时只释放原触点。 */
        private fun move(point: TouchPoint) {
            moving = true
            if (dispatch(point, true)) handler.postDelayed(timeout, 1_000L) else cancel(token)
        }

        /** 无参数、无返回值。先让 Android 清除快速定位时的旧速度，再根据松手动作安排最后两次采样。 */
        private fun scheduleLift() {
            handler.removeCallbacks(lift)
            val delay = when {
                cancelling || track.flickEnd == null -> 65L
                flickStarted -> PointerTrack.FLICK_INTERVAL_MS
                else -> 46L
            }
            handler.postAtTime(lift, lastMotion + delay)
        }

        /**
         * 在原触点上结束输入。无参数、无返回值。只有用户快甩时才产生末速，滚轮、慢拖和取消仍精确停住。
         * 新触摸可随时替换本次操作，两次采样前都要重新验权，不能把未完成的甩动带到下一页。
         */
        private fun finish() {
            val canMove = allowed(token)
            val end = track.flickEnd?.takeIf { canMove && !cancelling }
            if (end != null && !flickStarted) {
                // 同点移动会被系统过滤。先沿甩动方向挪一个像素，再按实测速度移动短短一段后松手。
                flickStarted = true
                move(TouchPoint(sent.x + (end.x - sent.x).sign, sent.y + (end.y - sent.y).sign))
                return
            }
            reset()
            if (end == null) release(canMove) else dispatch(end, false)
        }

        /** 结束原触点。brake 为 true 时刷新末速，失权后只允许原地抬起。无返回值。 */
        fun release(brake: Boolean) {
            if (stroke != null) dispatch(if (brake) track.releasePoint(sent) else sent, false, if (brake) 1L else 65L)
        }

        /** 发送到达 point 的路径，keepDown 决定是否保持按下，duration 是毫秒数。返回系统是否接收，失败后禁止重放。 */
        private fun dispatch(point: TouchPoint, keepDown: Boolean, duration: Long = 1L): Boolean {
            return try {
                val path = Path().apply {
                    moveTo(sent.x.toFloat(), sent.y.toFloat())
                    lineTo(point.x.toFloat(), point.y.toFloat())
                }
                val next = stroke?.continueStroke(path, 0, duration, keepDown)
                    ?: GestureDescription.StrokeDescription(path, 0, duration, keepDown)
                val gesture = GestureDescription.Builder().addStroke(next).build()
                if (!service.dispatchGesture(gesture, if (keepDown) this else null, null)) {
                    AppLog.error("系统未接受连续手势")
                    return false
                }
                stroke = next
                sent = point
                true
            } catch (error: RuntimeException) {
                AppLog.error("连续手势执行失败", error)
                false
            }
        }

        /** 系统已送完参数 gestureDescription 的最后一段。无返回值，仅当前触点继续追踪最新位置。 */
        override fun onCompleted(gestureDescription: GestureDescription?) {
            if (active !== this) return
            handler.removeCallbacks(timeout)
            moving = false
            lastMotion = SystemClock.uptimeMillis()
            pump()
        }

        /** 系统取消参数 gestureDescription 对应的触摸。无返回值，用户在手机上操作时立即让出控制。 */
        override fun onCancelled(gestureDescription: GestureDescription?) {
            if (active !== this) return
            AppLog.info("系统已取消连续手势")
            reset()
        }
    }
}
