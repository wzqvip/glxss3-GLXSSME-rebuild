package com.wzqvip.glxsscast.ai

import kotlin.math.exp
import kotlin.math.floor

/**
 * PoseNet 的后处理：从热力图里找关节点，再沿身体的连接关系拼成一个个人。
 * 与 tools/posenet_convert.py 的 decode() 相同（算法同 tfjs-models 的 decodeMultiplePoses）。
 */
object PoseDecoder {
    /**
     * 同一套权重可以用不同的输入大小，都是 16 的倍数（宽度是奇数时，固件缩放摄像头画面会把颜色错位）。
     * [FAST] 约 130 ms 一帧，[FAR] 约 200 ms 但能认出更小的人
     */
    class Input(val w: Int, val h: Int) { internal val cells = w / STRIDE * (h / STRIDE) }
    val FAST = Input(256, 144)
    val FAR = Input(352, 192)
    private const val STRIDE = 16
    private const val CHANNELS = 17 + 34 + 32 + 32
    fun size(i: Input) = i.cells * CHANNELS

    /** 从鼻子出发的树，顺序和模型的位移通道一致 */
    private val EDGES = arrayOf(
        0 to 1, 1 to 3, 0 to 2, 2 to 4, 0 to 5, 5 to 7, 7 to 9, 5 to 11, 11 to 13, 13 to 15,
        0 to 6, 6 to 8, 8 to 10, 6 to 12, 12 to 14, 14 to 16
    )
    /** 画出来的连线：四肢、躯干、脸 */
    val BONES = listOf(
        0 to 1, 1 to 3, 0 to 2, 2 to 4, 5 to 6, 5 to 7, 7 to 9, 6 to 8, 8 to 10,
        5 to 11, 6 to 12, 11 to 12, 11 to 13, 13 to 15, 12 to 14, 14 to 16
    )

    /** 关节坐标 0–1；[s] 是每个关节的置信度，[score] 是整个人的平均分 */
    class Pose(val x: FloatArray, val y: FloatArray, val s: FloatArray, val score: Float)

    /**
     * 去掉不可信的，免得多出“假人”（实测耳机之类的东西能到 0.35，真人半身照在 0.43 以上）：
     * 新出现的要 ≥ 0.4；上一帧 [last] 里附近就有的，≥ 0.25 就留着
     */
    fun people(all: List<Pose>, last: List<Pose>): List<Pose> = all.filter { p ->
        p.score >= .4f || (p.score >= .25f && last.any { kotlin.math.hypot(it.x.average() - p.x.average(), it.y.average() - p.y.average()) < .15 })
    }

    /** 长度不对时返回 null */
    fun decode(v: FloatArray, input: Input, least: Float = 0.5f, people: Int = 5, near: Float = 20f): List<Pose>? {
        if (v.size != size(input)) return null
        val gw = input.w / STRIDE
        val gh = input.h / STRIDE
        val n = gw * gh
        val off = 17 * n
        val fwd = off + 34 * n
        val bwd = fwd + 32 * n
        fun heat(c: Int, k: Int) = 1 / (1 + exp(-v[c * 17 + k]))
        fun cell(y: Float, x: Float) = floor(y / STRIDE + .5f).toInt().coerceIn(0, gh - 1) * gw +
            floor(x / STRIDE + .5f).toInt().coerceIn(0, gw - 1)
        fun atY(c: Int, k: Int) = (c / gw * STRIDE) + v[off + c * 34 + k]
        fun atX(c: Int, k: Int) = (c % gw * STRIDE) + v[off + c * 34 + 17 + k]

        // 起点：3×3 范围内最高的热力图点
        val seeds = ArrayList<Triple<Float, Int, Int>>()
        for (c in 0 until n) for (k in 0 until 17) {
            val s = v[c * 17 + k]
            if (heat(c, k) < least) continue
            val cy = c / gw; val cx = c % gw
            var top = true
            for (y in maxOf(cy - 1, 0)..minOf(cy + 1, gh - 1)) for (x in maxOf(cx - 1, 0)..minOf(cx + 1, gw - 1)) {
                if (v[(y * gw + x) * 17 + k] > s) top = false
            }
            if (top) seeds += Triple(heat(c, k), c, k)
        }
        seeds.sortByDescending { it.first }

        val found = ArrayList<Pose>() // 这里先存像素坐标
        fun taken(k: Int, y: Float, x: Float) = found.any {
            val a = it.y[k] - y; val b = it.x[k] - x
            a * a + b * b <= near * near
        }
        for ((s0, c0, k0) in seeds) {
            if (found.size >= people) break
            val py = FloatArray(17); val px = FloatArray(17); val ps = FloatArray(17)
            val has = BooleanArray(17)
            py[k0] = atY(c0, k0); px[k0] = atX(c0, k0); ps[k0] = s0; has[k0] = true
            if (taken(k0, py[k0], px[k0])) continue
            fun step(from: Int, to: Int, e: Int, disp: Int) {
                if (!has[from] || has[to]) return
                var c = cell(py[from], px[from])
                c = cell(py[from] + v[disp + c * 32 + e], px[from] + v[disp + c * 32 + 16 + e])
                c = cell(atY(c, to), atX(c, to))
                py[to] = atY(c, to); px[to] = atX(c, to)
                ps[to] = heat(cell(py[to], px[to]), to)
                has[to] = true
            }
            for (e in 15 downTo 0) step(EDGES[e].second, EDGES[e].first, e, bwd)
            for (e in 0..15) step(EDGES[e].first, EDGES[e].second, e, fwd)
            // 已被别人占住的关节不计分，避免同一个人出现两次
            var sum = 0f
            for (k in 0 until 17) if (!taken(k, py[k], px[k])) sum += ps[k]
            found += Pose(px, py, ps, sum / 17)
        }
        return found.map { p ->
            Pose(FloatArray(17) { p.x[it] / input.w }, FloatArray(17) { p.y[it] / input.h }, p.s, p.score)
        }
    }
}
