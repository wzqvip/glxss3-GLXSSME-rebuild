package com.wzqvip.glxsscast.ai

import kotlin.math.abs

/** 一帧缩小的亮度图：320×180、160×90、80×45 三层 */
class Gray(val levels: Array<FloatArray>) {
    companion object {
        const val W = 320
        const val H = 180

        /** 1280×720 画面的亮度部分 → 三层小图 */
        fun of(f: ByteArray): Gray {
            val a = FloatArray(W * H)
            for (y in 0 until H) {
                val p = (y * 4 + 1) * G26Ai.WIDTH
                val q = p + 2 * G26Ai.WIDTH
                for (x in 0 until W) {
                    val k = x * 4 + 1
                    a[y * W + x] = ((f[p + k].toInt() and 255) + (f[p + k + 2].toInt() and 255) +
                        (f[q + k].toInt() and 255) + (f[q + k + 2].toInt() and 255)) * .25f
                }
            }
            return of(a)
        }

        internal fun of(a: FloatArray) = half(a, W, H).let { Gray(arrayOf(a, it, half(it, W / 2, H / 2))) }

        private fun half(a: FloatArray, w: Int, h: Int): FloatArray {
            val o = FloatArray(w / 2 * (h / 2))
            for (y in 0 until h / 2) for (x in 0 until w / 2) {
                val p = y * 2 * w + x * 2
                o[y * (w / 2) + x] = (a[p] + a[p + 1] + a[p + w] + a[p + w + 1]) * .25f
            }
            return o
        }
    }
}

/** 光流（金字塔 Lucas-Kanade）：看一个点周围的花纹在下一帧移到了哪里 */
object Flow {
    private const val R = 4
    private const val N = (2 * R + 1) * (2 * R + 1)

    private fun at(a: FloatArray, w: Int, x: Float, y: Float): Float {
        val i = x.toInt(); val j = y.toInt()
        val u = x - i; val v = y - j
        val p = j * w + i
        return (a[p] * (1 - u) + a[p + 1] * u) * (1 - v) + (a[p + w] * (1 - u) + a[p + w + 1] * u) * v
    }

    /** 单个点（320×180 像素坐标）的位移写进 [out]；花纹不够或对不上时返回 false */
    internal fun point(a: Gray, b: Gray, x: Float, y: Float, out: FloatArray, tmp: FloatArray = FloatArray(N * 3)): Boolean {
        var dx = 0f; var dy = 0f
        var good = false
        for (l in 2 downTo 0) {
            val w = Gray.W shr l; val h = Gray.H shr l
            val p = a.levels[l]; val q = b.levels[l]
            // 第 l 层的像素中心对应关系
            val s = 1f / (1 shl l)
            val cx = (x + .5f) * s - .5f; val cy = (y + .5f) * s - .5f
            dx *= 2; dy *= 2
            good = false
            if (cx < R + 1 || cy < R + 1 || cx >= w - R - 2 || cy >= h - R - 2) continue
            var xx = 0f; var xy = 0f; var yy = 0f
            var n = 0
            for (j in -R..R) for (i in -R..R) {
                val gx = (at(p, w, cx + i + 1, cy + j) - at(p, w, cx + i - 1, cy + j)) / 2
                val gy = (at(p, w, cx + i, cy + j + 1) - at(p, w, cx + i, cy + j - 1)) / 2
                tmp[n] = at(p, w, cx + i, cy + j); tmp[n + N] = gx; tmp[n + 2 * N] = gy
                xx += gx * gx; xy += gx * gy; yy += gy * gy
                n++
            }
            val det = xx * yy - xy * xy
            // 较小的特征值 ≈ det / (xx+yy)：太小说明只有一条边或一片纯色
            if (det <= 0f || det / (xx + yy) < N * 1.5f) continue
            var err = 0f
            var inside = true
            for (step in 0 until 6) {
                val nx = cx + dx; val ny = cy + dy
                if (nx < R || ny < R || nx >= w - R - 1 || ny >= h - R - 1) { inside = false; break }
                var bx = 0f; var by = 0f
                err = 0f
                n = 0
                for (j in -R..R) for (i in -R..R) {
                    val e = tmp[n] - at(q, w, nx + i, ny + j)
                    bx += e * tmp[n + N]; by += e * tmp[n + 2 * N]; err += abs(e)
                    n++
                }
                val mx = (yy * bx - xy * by) / det
                val my = (xx * by - xy * bx) / det
                dx += mx; dy += my
                if (abs(mx) + abs(my) < .03f) break
            }
            good = inside && err / N < 14f
        }
        out[0] = dx; out[1] = dy
        return good
    }

    /**
     * 把同一个物体上的点一起往后推一帧，坐标 0–1，原地修改。
     * 跟不上的点、和大家差太多的点，用整体的中位数位移。@return 整体位移（0–1）
     */
    fun move(a: Gray, b: Gray, x: FloatArray, y: FloatArray): FloatArray {
        val n = x.size
        val dx = FloatArray(n); val dy = FloatArray(n)
        val ok = BooleanArray(n)
        val out = FloatArray(2); val tmp = FloatArray(N * 3)
        for (i in 0 until n) {
            ok[i] = point(a, b, x[i] * Gray.W, y[i] * Gray.H, out, tmp)
            dx[i] = out[0]; dy[i] = out[1]
        }
        val good = (0 until n).filter { ok[it] }
        if (good.size < 2) return floatArrayOf(0f, 0f)
        val mx = good.map { dx[it] }.sorted()[good.size / 2]
        val my = good.map { dy[it] }.sorted()[good.size / 2]
        for (i in 0 until n) {
            val own = ok[i] && abs(dx[i] - mx) + abs(dy[i] - my) < LOCAL
            x[i] += (if (own) dx[i] else mx) / Gray.W
            y[i] += (if (own) dy[i] else my) / Gray.H
        }
        return floatArrayOf(mx / Gray.W, my / Gray.H)
    }

    /** 单个点一帧内最多比整体多走这么多像素（320 宽） */
    private const val LOCAL = 10f
}
