package com.wzqvip.glxsscast.dlna

/** 上屏节奏统计：平均帧率满也可能卡顿，要看相邻两帧的间隔。线程安全。 */
class Cadence {
    private val ms = FloatArray(1024)
    private var n = 0
    private var last = 0L

    /** 一帧视频画面开始上屏 */
    @Synchronized
    fun mark(nowNs: Long) {
        if (last != 0L && n < ms.size) ms[n++] = (nowNs - last) / 1e6f
        last = nowNs
    }

    /** 取出并清空；没有数据返回 null */
    @Synchronized
    fun take(): String? {
        if (n < 10) {
            n = 0
            return null
        }
        val a = ms.copyOf(n).also { it.sort() }
        val mid = a[n / 2]
        val uneven = a.count { it < mid * 0.7f || it > mid * 1.4f }
        n = 0
        return "间隔 中位 %.0f p5 %.0f p95 %.0f 最大 %.0f ms，不均匀 %d%%"
            .format(mid, a[a.size / 20], a[a.size * 19 / 20], a.last(), uneven * 100 / a.size)
    }
}
