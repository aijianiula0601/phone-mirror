package com.phonemirror.app.control

import com.phonemirror.app.net.PointerCommand
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

/** 一次触摸的真实屏幕像素。x、y 从左上角起算，连续手势的前后两段必须使用完全相同的交接点。 */
internal data class TouchPoint(val x: Int, val y: Int)

/**
 * 计算一次拖动或一串滚轮事件的触摸目标。first 为首条指令，width、height 是真实屏幕尺寸，
 * slop 为系统识别拖动的最小距离，receivedAt 是首包到达手机的单调毫秒。换向时仍保留首次补偿的基准。
 * 只从拖动指令估计松手速度，滚轮已由 Mac 处理惯性，不能再叠加一次。
 */
internal class PointerTrack(
    first: PointerCommand,
    width: Int,
    height: Int,
    private val slop: Int,
    private val receivedAt: Long = 0L,
) {
    /** 一次实际改变位置的输入。point 为真实像素，time 为到包时间，保活和同点松手不刷新时间。 */
    private class Sample(val point: TouchPoint, val time: Long)

    private val recent = ArrayDeque<Sample>()
    val wheel = first.phase == PointerCommand.WHEEL
    private val maxX = width - 1
    private val maxY = height - 1
    private val originY = if (wheel) first.y1.coerceIn(0.35f, 0.65f) else first.y1
    val start = TouchPoint((first.x1 * maxX).roundToInt(), (originY * maxY).roundToInt())
    private val dx = if (wheel) 0f else (first.x2 - first.x1) * maxX
    private val dy = if (wheel) first.y2 * maxY else (first.y2 - first.y1) * maxY
    private val offsetX = if (abs(dx) > abs(dy)) dx.sign.toInt() * slop else 0
    private val offsetY = if (abs(dx) <= abs(dy)) dy.sign.toInt() * slop else 0
    private var wheelPixels = 0f
    var target = start
        private set
    /** 快甩时最后一小段的终点。仅收到明确的松手指令才赋值，空值表示精准停住。 */
    var flickEnd: TouchPoint? = null
        private set

    init {
        update(first, receivedAt)
    }

    /**
     * 用指令 command 和到包时间 time 更新绝对终点。滚轮按增量累计，保留触控板产生的小数像素。
     * 返回 false 表示继续滚动将进入屏幕边缘，需要在鼠标附近重新按下并重用本次增量。
     */
    fun update(command: PointerCommand, time: Long = 0L): Boolean {
        val x = if (wheel) start.x else (command.x2 * maxX).roundToInt() + offsetX
        val y = if (wheel) {
            val next = wheelPixels + command.y2 * maxY
            val position = start.y + offsetY + next.roundToInt()
            if (target != start && (position < maxY * 0.07f || position > maxY * 0.93f)) return false
            wheelPixels = next
            position
        } else {
            (command.y2 * maxY).roundToInt() + offsetY
        }
        target = TouchPoint(x.coerceIn(0, maxX), y.coerceIn(0, maxY))
        if (!wheel) {
            if (recent.lastOrNull()?.point != target) {
                while (recent.isNotEmpty() && (time - recent.first().time > 85L || recent.size >= 12)) recent.removeFirst()
                recent.addLast(Sample(target, time))
            }
            if (command.phase == PointerCommand.END) flickEnd = estimateFlick(time)
        }
        return true
    }

    /**
     * 按松手时间 time 估计最近的主轴速度，返回给系统测速的短续段终点。停留、慢拖或临松手回拉时返回 null。
     * 不用系统手势的 1 毫秒执行时间测速。对照整段与末段取较慢速度，避免网络把多个位置挤成一次猛甩。
     */
    private fun estimateFlick(time: Long): TouchPoint? {
        val last = recent.last()
        if (time - last.time !in 0L..50L) return null
        val first = recent.first()
        // 极快的拖动可能只有按下和同点抬起，排除阈值补偿，并给首段保留足够的时间下限。
        val single = recent.size == 1
        if (single && first.time != receivedAt) return null
        val from = if (single) TouchPoint(start.x + offsetX, start.y + offsetY) else first.point
        val horizontal = abs(target.x - from.x) > abs(target.y - from.y)
        val distance = if (horizontal) target.x - from.x else target.y - from.y
        val minimumDistance = if (single) slop * 4 else slop * 2
        if (abs(distance) < maxOf(3, minimumDistance)) return null
        val speed = abs(distance) / (time - first.time).coerceAtLeast(if (single) 60L else 36L).toFloat()
        var terminal = speed
        if (!single) {
            val previous = recent[recent.lastIndex - 1].point
            val delta = if (horizontal) target.x - previous.x else target.y - previous.y
            if (delta != 0 && delta.sign != distance.sign) return null
            val tail = recent.lastOrNull { last.time - it.time >= 24L } ?: first
            val remaining = if (horizontal) target.x - tail.point.x else target.y - tail.point.y
            if (remaining.sign != distance.sign) return null
            terminal = minOf(speed, abs(remaining) / (time - tail.time).coerceAtLeast(24L).toFloat())
        }
        // 每秒至少移动 18 个触摸阈值才算快甩。续段最多走屏长的 3.5%，后续衰减由目标应用处理。
        if (terminal < slop * 0.018f) return null
        val edge = if (horizontal) maxX else maxY
        val shift = distance.sign * minOf(terminal * FLICK_INTERVAL_MS, edge * 0.035f).roundToInt()
        val end = if (horizontal) {
            target.copy(x = (target.x + shift).coerceIn(0, maxX))
        } else {
            target.copy(y = (target.y + shift).coerceIn(0, maxY))
        }
        return end.takeIf { abs(it.x - target.x) + abs(it.y - target.y) >= 3 }
    }

    /**
     * 根据参数 point 返回抬手前最后一个像素。系统会合并完全重合的移动，无法刷新滑动速度。
     * 沿次轴向屏内挪一个像素，让垂直列表的最终纵向速度归零，横向拖动同理。
     */
    fun releasePoint(point: TouchPoint): TouchPoint {
        return if (abs(point.y - start.y) >= abs(point.x - start.x)) {
            point.copy(x = if (point.x < maxX) point.x + 1 else (point.x - 1).coerceAtLeast(0))
        } else {
            point.copy(y = if (point.y < maxY) point.y + 1 else (point.y - 1).coerceAtLeast(0))
        }
    }

    companion object {
        /** 两个末速采样之间的毫秒数，避开系统触点预测窗口，并保持在速度跟踪器的连续采样范围内。 */
        const val FLICK_INTERVAL_MS = 22L
    }
}
