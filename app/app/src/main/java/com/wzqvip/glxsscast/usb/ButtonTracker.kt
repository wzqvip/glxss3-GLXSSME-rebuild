package com.wzqvip.glxsscast.usb

/**
 * Fn 键判定，按时间算，和报告间隔无关（中断端点 16 ms 一包，控制请求 300 ms 一包）。
 *
 * - 按住满 [longMs] 立刻报长按，不等松手；
 * - 没到长按就松开报单击。
 */
class ButtonTracker(private val longMs: Long = 800) {
    enum class Result { NONE, CLICK, LONG }

    private var prev = -1
    private var pressedAt = 0L
    private var longFired = false

    fun reset() {
        prev = -1
        longFired = false
    }

    fun update(status: Int, nowMs: Long): Result {
        val was = prev
        prev = status
        if (status == 1) {
            if (was != 1) {
                pressedAt = nowMs
                // 启动时就按着：不知道按了多久，这一次不算
                longFired = was == -1
            } else if (!longFired && nowMs - pressedAt >= longMs) {
                longFired = true
                return Result.LONG
            }
            return Result.NONE
        }
        return if (was == 1 && !longFired) Result.CLICK else Result.NONE
    }
}
