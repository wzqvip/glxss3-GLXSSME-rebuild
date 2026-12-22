package com.wzqvip.glxsscast.usb

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * 磁罗盘：硬铁偏移 + 各轴缩放校准，倾斜补偿后算磁方位。
 * 算法参考 glxss-client 的 interaction.py，坐标约定 +Y 朝下、+Z 朝前。
 */
class Compass {
    private val lo = IntArray(3)
    private val hi = IntArray(3)

    var collecting = false; private set
    var samples = 0; private set
    var offset = FloatArray(3); private set
    var scale = floatArrayOf(1f, 1f, 1f); private set
    var valid = false; private set

    fun start() {
        collecting = true
        samples = 0
        lo.fill(Int.MAX_VALUE)
        hi.fill(Int.MIN_VALUE)
    }

    fun add(m: IntArray) {
        if (!collecting || m.all { it == 0 }) return
        samples++
        for (i in 0..2) {
            lo[i] = minOf(lo[i], m[i])
            hi[i] = maxOf(hi[i], m[i])
        }
    }

    /** 三轴已经转出的跨度 */
    fun spans(): IntArray = if (samples == 0) IntArray(3) else IntArray(3) { hi[it] - lo[it] }

    /** 结束采集；转得不够返回 false，保留原来的校准 */
    fun finish(): Boolean {
        collecting = false
        val s = spans()
        if (samples < 60 || s.min() < 40 || s.min() < s.max() * 0.2) return false
        val mean = s.sum() / 3f
        offset = FloatArray(3) { (lo[it] + hi[it]) / 2f }
        scale = FloatArray(3) { mean / s[it] }
        valid = true
        return true
    }

    fun save(): String = (offset + scale).joinToString(",")

    fun load(text: String?) {
        val v = text?.split(",")?.mapNotNull { it.toFloatOrNull() } ?: return
        if (v.size != 6 || v.any { !it.isFinite() } || v.drop(3).any { it <= 0f }) return
        offset = v.take(3).toFloatArray()
        scale = v.drop(3).toFloatArray()
        valid = true
    }

    /** 磁方位（度，北=0，顺时针）；没有磁场 / 重力数据，或正对上下方时返回 null */
    fun heading(mag: IntArray, acc: IntArray): Float? {
        if (mag.all { it == 0 }) return null
        val g = sqrt(acc.sumOf { it.toDouble() * it })
        if (g < 1) return null
        val d = DoubleArray(3) { acc[it] / g }
        val m = DoubleArray(3) { (mag[it] - offset[it]).toDouble() * scale[it] }
        // 前方 (0,0,1) 投影到水平面
        val f = doubleArrayOf(-d[2] * d[0], -d[2] * d[1], 1 - d[2] * d[2])
        val fl = sqrt(f.sumOf { it * it })
        if (fl < 0.1) return null
        for (i in 0..2) f[i] /= fl
        val r = doubleArrayOf(
            d[1] * f[2] - d[2] * f[1], d[2] * f[0] - d[0] * f[2], d[0] * f[1] - d[1] * f[0]
        )
        val north = m[0] * f[0] + m[1] * f[1] + m[2] * f[2]
        val east = -(m[0] * r[0] + m[1] * r[1] + m[2] * r[2])
        if (hypot(north, east) < 1e-6) return null
        return ((Math.toDegrees(atan2(east, north)) + 360) % 360).toFloat()
    }

    companion object {
        private val NAMES = arrayOf("北", "东北", "东", "东南", "南", "西南", "西", "西北")
        fun name(deg: Float): String = NAMES[(((abs(deg) + 22.5f) / 45f).toInt()) % 8]
    }
}
