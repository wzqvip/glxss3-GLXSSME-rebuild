package com.wzqvip.glxsscast.ai

import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 画面上的一个标记，坐标 0–1。[box] 和 [x]/[y] 都可以没有。
 * @param links 点之间的连线；[show] 为 false 的点不画
 * @param fixed 不跟着画面动（例如“中间放大”的范围框）
 * @param stale 这次没认出、沿用旧的：位置以跟踪到的为准
 */
class Mark(
    val label: String = "", val box: RectF? = null,
    val x: FloatArray = FloatArray(0), val y: FloatArray = FloatArray(0),
    val links: List<Pair<Int, Int>> = emptyList(), val show: BooleanArray? = null,
    val fixed: Boolean = false, val stale: Boolean = false,
) {
    /** 跟踪用的点：自己的点 + 连线中点；只有框时在框里撒 5×5 个 */
    private val n = x.size
    private val px: FloatArray
    private val py: FloatArray
    /** 整体速度，每秒（0–1 坐标） */
    var vx = 0f; private set
    var vy = 0f; private set

    init {
        val b = box
        if (n == 0 && b != null) {
            px = FloatArray(25) { b.left + (b.right - b.left) * (it % 5 + .5f) / 5 }
            py = FloatArray(25) { b.top + (b.bottom - b.top) * (it / 5 + .5f) / 5 }
        } else {
            val seen = links.filter { (i, j) -> visible(i) && visible(j) }
            px = FloatArray(n + seen.size) { if (it < n) x[it] else seen[it - n].let { (i, j) -> (x[i] + x[j]) / 2 } }
            py = FloatArray(n + seen.size) { if (it < n) y[it] else seen[it - n].let { (i, j) -> (y[i] + y[j]) / 2 } }
        }
    }

    fun visible(i: Int) = show == null || show[i]
    val cx get() = if (px.isEmpty()) 0f else px.average().toFloat()
    val cy get() = if (py.isEmpty()) 0f else py.average().toFloat()

    fun advance(a: Gray, b: Gray, seconds: Float) {
        if (fixed || px.isEmpty()) return
        val d = Flow.move(a, b, px, py)
        for (i in 0 until n) { x[i] = px[i]; y[i] = py[i] }
        box?.offset(d[0], d[1])
        if (seconds > 0) {
            vx += (d[0] / seconds - vx) * .5f
            vy += (d[1] / seconds - vy) * .5f
        }
    }

    /** 和同一物体之前跟踪到的位置 [old] 融合：差得少时多信旧的（不抖），差得多时直接用新的 */
    fun blend(old: Mark) {
        vx = old.vx; vy = old.vy
        if (stale) {
            val dx = old.cx - cx; val dy = old.cy - cy
            for (i in px.indices) { px[i] += dx; py[i] += dy }
            for (i in 0 until n) { x[i] = px[i]; y[i] = py[i] }
            box?.offset(dx, dy)
            return
        }
        fun mix(o: Float, v: Float, far: Float) = o + (v - o) * (.45f + far * 18f).coerceAtMost(1f)
        if (old.n == n) for (i in 0 until n) if (visible(i) && old.visible(i)) {
            val far = hypot(x[i] - old.x[i], y[i] - old.y[i])
            x[i] = mix(old.x[i], x[i], far); y[i] = mix(old.y[i], y[i], far)
            px[i] = x[i]; py[i] = y[i]
        }
        val b = box; val o = old.box
        if (b != null && o != null) {
            val far = abs(b.left - o.left) + abs(b.right - o.right)
            b.set(mix(o.left, b.left, far), mix(o.top, b.top, far), mix(o.right, b.right, far), mix(o.bottom, b.bottom, far))
        }
    }

    /** 按当前速度提前 [seconds] 秒的样子，用于显示 */
    fun ahead(seconds: Float): Mark {
        val dx = if (fixed) 0f else vx * seconds; val dy = if (fixed) 0f else vy * seconds
        return Mark(label, box?.let { RectF(it.left + dx, it.top + dy, it.right + dx, it.bottom + dy) },
            FloatArray(n) { x[it] + dx }, FloatArray(n) { y[it] + dy }, links, show, fixed)
    }
}

/**
 * 识别要一两百毫秒，出结果时画面已经变了。这里保存最近的视频帧：
 * 结果来了先从它对应的那一帧推到现在，之后每来一帧视频再推一帧，直到下一次结果来纠正。
 */
class Follower {
    private class Frame(val time: Long, val gray: Gray)

    private val frames = ArrayDeque<Frame>()
    private var marks = emptyList<Mark>()
    /** 排查用：上次识别出的位置（没有跟踪时会一直画在这里），和两种画法到下次结果时的误差 */
    private var raw = emptyList<Pair<Float, Float>>()
    private var plain = 0f
    private var tracked = 0f
    private var count = 0

    /** 来了一帧视频；[time] 毫秒 */
    @Synchronized
    fun video(gray: Gray, time: Long) {
        val f = Frame(time, gray)
        frames.lastOrNull()?.let { step(marks, it, f) }
        frames.addLast(f)
        while (frames.size > KEEP) frames.removeFirst()
    }

    private fun step(m: List<Mark>, a: Frame, b: Frame) = m.forEach { it.advance(a.gray, b.gray, (b.time - a.time) / 1000f) }

    /** 新的识别结果，它看到的是 [time] 时刻的画面。追赶在调用者的线程里做，不挡视频 */
    fun put(now: List<Mark>, time: Long) {
        val list = synchronized(this) { frames.toList() }
        val seen = now.filter { !it.fixed && !it.stale }.map { it.cx to it.cy }
        // 从最接近 time 的那一帧开始
        var at = list.minByOrNull { abs(it.time - time) }
        if (at != null) for (f in list) if (f.time > at!!.time) { step(now, at, f); at = f }
        synchronized(this) {
            for (f in frames) if (at != null && f.time > at.time) { step(now, at, f); at = f }
            val left = marks.filter { !it.fixed }.toMutableList()
            for (m in now) if (!m.fixed) {
                val o = left.filter { it.links === m.links && hypot(it.cx - m.cx, it.cy - m.cy) < (if (m.stale) .5f else .15f) }
                    .minByOrNull { hypot(it.cx - m.cx, it.cy - m.cy) } ?: continue
                left -= o
                if (!m.stale) raw.minOfOrNull { hypot(it.first - m.cx, it.second - m.cy) }?.takeIf { it < .3f }?.let {
                    plain += it; tracked += hypot(o.cx - m.cx, o.cy - m.cy); count++
                }
                m.blend(o)
            }
            marks = now
            raw = seen
        }
    }

    /** 平均误差，占画面宽度的千分之几：不跟踪 / 跟踪 */
    @Synchronized
    fun report(): String {
        if (count == 0) return ""
        return "误差 ‰：不跟踪 %.1f，跟踪 %.1f（%d 次）".format(plain / count * 1000, tracked / count * 1000, count)
            .also { plain = 0f; tracked = 0f; count = 0 }
    }

    @Synchronized
    fun clear() { marks = emptyList() }

    /** 现在该画的标记，按速度提前 [lead] 秒 */
    @Synchronized
    fun now(lead: Float): List<Mark> = marks.map { it.ahead(lead) }

    private companion object { const val KEEP = 16 }
}
