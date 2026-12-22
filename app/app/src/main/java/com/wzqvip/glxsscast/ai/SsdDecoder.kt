package com.wzqvip.glxsscast.ai

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * MobileNet-SSD 的后处理。眼镜输出一个长向量：1917×4 的框 + 1917×21 的类别得分；
 * softmax、框解码、去重在这里做。与 tools/ssd_convert.py 的 decode() 相同。
 */
object SsdDecoder {
    private val NAMES = ("背景 飞机 自行车 鸟 船 瓶子 公交车 汽车 猫 椅子 牛 餐桌 狗 马 摩托车 人 盆栽 羊 沙发 火车 显示器").split(" ")
    private const val CLASSES = 21
    private const val SIZE = 300f

    /** 坐标 0–1 */
    class Hit(val type: Int, val score: Float, val l: Float, val t: Float, val r: Float, val b: Float) {
        val name get() = NAMES[type]
    }

    private class Head(val n: Int, val lo: Float, val hi: Float, val ratios: FloatArray)

    /** 每个先验框 4 个数：中心 x、y，宽、高 */
    private val priors: FloatArray by lazy {
        val a = floatArrayOf(2f, 3f)
        val heads = listOf(
            Head(19, 60f, 0f, floatArrayOf(2f)), Head(10, 105f, 150f, a), Head(5, 150f, 195f, a),
            Head(3, 195f, 240f, a), Head(2, 240f, 285f, a), Head(1, 285f, 300f, a)
        )
        val out = ArrayList<Float>()
        for (h in heads) {
            val wh = arrayListOf(h.lo to h.lo)
            if (h.hi > 0) sqrt(h.lo * h.hi).let { wh += it to it }
            for (q in h.ratios) { val s = sqrt(q); wh += h.lo * s to h.lo / s; wh += h.lo / s to h.lo * s }
            for (y in 0 until h.n) for (x in 0 until h.n) for ((w, k) in wh) {
                out += (x + .5f) / h.n; out += (y + .5f) / h.n; out += w / SIZE; out += k / SIZE
            }
        }
        out.toFloatArray()
    }
    val count get() = priors.size / 4

    /** @return 按置信度从高到低；长度不对时返回 null */
    fun decode(v: FloatArray, least: Float = 0.5f): List<Hit>? {
        val n = count
        if (v.size != n * (4 + CLASSES)) return null
        val all = ArrayList<Hit>()
        val e = FloatArray(CLASSES)
        for (i in 0 until n) {
            val o = n * 4 + i * CLASSES
            var top = v[o]
            for (k in 1 until CLASSES) top = max(top, v[o + k])
            var sum = 0f
            for (k in 0 until CLASSES) { e[k] = exp(v[o + k] - top); sum += e[k] }
            for (k in 1 until CLASSES) if (e[k] / sum >= least) {
                val p = i * 4
                val cx = priors[p] + v[p] * .1f * priors[p + 2]
                val cy = priors[p + 1] + v[p + 1] * .1f * priors[p + 3]
                val w = priors[p + 2] * exp(v[p + 2] * .2f) / 2
                val h = priors[p + 3] * exp(v[p + 3] * .2f) / 2
                all += Hit(
                    k, e[k] / sum, (cx - w).coerceIn(0f, 1f), (cy - h).coerceIn(0f, 1f),
                    (cx + w).coerceIn(0f, 1f), (cy + h).coerceIn(0f, 1f)
                )
            }
        }
        val keep = ArrayList<Hit>()
        for (h in all.sortedByDescending { it.score }) if (keep.none { it.type == h.type && iou(it, h) >= .45f }) keep += h
        return keep
    }

    /** 防闪烁：新物体要 ≥ [enter]；上一帧 [last] 里同类、位置重叠的，低一些也保留（下限由 decode 的 least 决定） */
    fun steady(last: List<Hit>, now: List<Hit>, enter: Float = 0.5f) =
        now.filter { h -> h.score >= enter || last.any { it.type == h.type && iou(it, h) > .3f } }

    private fun iou(a: Hit, b: Hit): Float {
        val w = min(a.r, b.r) - max(a.l, b.l)
        val h = min(a.b, b.b) - max(a.t, b.t)
        if (w <= 0 || h <= 0) return 0f
        return w * h / ((a.r - a.l) * (a.b - a.t) + (b.r - b.l) * (b.b - b.t) - w * h)
    }
}
