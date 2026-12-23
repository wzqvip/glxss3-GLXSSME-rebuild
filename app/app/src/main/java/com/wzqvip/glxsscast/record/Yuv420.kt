package com.wzqvip.glxsscast.record

/** 摄像头直接给出的 I420（BT.601，full range）在编码前的处理 */
internal object Yuv420 {
    /** 把 ARGB（不预乘）图的 [from]..[to] 行叠到 I420 上，透明的地方不动 */
    fun overlay(argb: IntArray, yuv: ByteArray, w: Int, h: Int, from: Int, to: Int) {
        val ys = w * h
        val cs = ys / 4
        for (y in from until to) for (x in 0 until w) {
            val p = argb[y * w + x]
            val a = p ushr 24
            if (a == 0) continue
            val r = p shr 16 and 255; val g = p shr 8 and 255; val b = p and 255
            mix(yuv, y * w + x, (77 * r + 150 * g + 29 * b) shr 8, a)
            if (x and 1 == 0 && y and 1 == 0) {
                val c = ys + y / 2 * (w / 2) + x / 2
                mix(yuv, c, ((-43 * r - 85 * g + 128 * b) shr 8) + 128, a)
                mix(yuv, c + cs, ((128 * r - 107 * g - 21 * b) shr 8) + 128, a)
            }
        }
    }

    private fun mix(d: ByteArray, i: Int, v: Int, a: Int) {
        val o = d[i].toInt() and 255
        d[i] = (o + (v - o) * a / 255).coerceIn(0, 255).toByte()
    }

    private val LUMA = ByteArray(256) { (16 + (it * 219 + 127) / 255).toByte() }
    private val CHROMA = ByteArray(256) { Math.round(128 + (it - 128) * 224 / 255f).toByte() }

    /** full range → limited range：播放器默认按后者解释 */
    fun limit(yuv: ByteArray, w: Int, h: Int) {
        val ys = w * h
        for (i in 0 until ys) yuv[i] = LUMA[yuv[i].toInt() and 255]
        for (i in ys until ys * 3 / 2) yuv[i] = CHROMA[yuv[i].toInt() and 255]
    }
}
