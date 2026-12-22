package com.wzqvip.glxsscast.ai

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 二维码解码（纯 Kotlin，无依赖）：版本 1–40，四种纠错等级，允许透视变形；不支持 Micro QR。 */
object QrDecoder {
    private class Pt(val x: Double, val y: Double, val m: Double, var n: Int = 1)

    /** 解码 [g] 里 [x0],[y0] 起 [rw]×[rh] 的区域；[stride] 是整图行宽。找不到返回 null */
    fun decode(g: ByteArray, stride: Int, x0: Int, y0: Int, rw: Int, rh: Int): String? {
        if (rw < 21 || rh < 21) return null
        // 局部阈值窗口：大窗口适合大码，小窗口适合光照不均
        val sets = intArrayOf(max(rw, rh) / 4, max(rw, rh) / 12).map { win ->
            val img = Bin(g, stride, x0, y0, rw, rh, max(8, win))
            val p = finders(img).sortedByDescending { it.n }.take(9)
            val triples = ArrayList<Pair<Double, List<Pt>>>()
            for (a in p.indices) for (b in a + 1 until p.size) for (c in b + 1 until p.size)
                score(p[a], p[b], p[c])?.let { triples += it }
            img to triples.sortedBy { it.first }.take(6).map { it.second }
        }
        // 先只试相间线对得上的（快）；都不行再放宽，但限时，免得杂乱画面拖慢
        for ((img, ts) in sets) for (t in ts) read(img, t, true, Long.MAX_VALUE)?.let { return it }
        val end = System.nanoTime() + SLOW_NS
        for ((img, ts) in sets) for (t in ts) read(img, t, false, end)?.let { return it }
        return null
    }

    private class Bin(g: ByteArray, stride: Int, x0: Int, y0: Int, val w: Int, val h: Int, win: Int) {
        private val d = BooleanArray(w * h)

        init {
            val s = IntArray((w + 1) * (h + 1))
            for (y in 0 until h) {
                var r = 0
                for (x in 0 until w) {
                    r += g[(y + y0) * stride + x + x0].toInt() and 0xFF
                    s[(y + 1) * (w + 1) + x + 1] = s[y * (w + 1) + x + 1] + r
                }
            }
            for (y in 0 until h) for (x in 0 until w) {
                val l = max(0, x - win); val t = max(0, y - win)
                val r = min(w, x + win + 1); val b = min(h, y + win + 1)
                val sum = s[b * (w + 1) + r] - s[t * (w + 1) + r] - s[b * (w + 1) + l] + s[t * (w + 1) + l]
                val v = g[(y + y0) * stride + x + x0].toInt() and 0xFF
                d[y * w + x] = v.toLong() * (r - l) * (b - t) * 100 < sum.toLong() * 95
            }
        }

        operator fun get(x: Int, y: Int) = x in 0 until w && y in 0 until h && d[y * w + x]
    }

    // ---- 定位 ----

    private fun ratioOk(c: IntArray): Boolean {
        val m = c.sum() / 7.0
        return m >= 1 && abs(c[2] - 3 * m) < 1.5 * m && intArrayOf(0, 1, 3, 4).all { abs(c[it] - m) < max(0.7 * m, 1.0) }
    }

    /** 从黑色中心沿 (dx,dy) 两边数 1:1:3:1:1；返回（中心偏移, 总长） */
    private fun cross(b: Bin, x: Int, y: Int, dx: Int, dy: Int, limit: Int): Pair<Double, Int>? {
        if (!b[x, y]) return null
        val c = IntArray(5)
        val end = IntArray(2)
        for (side in 0..1) {
            val s = if (side == 0) -1 else 1
            var k = if (side == 0) 0 else 1
            for (part in 0..2) {
                val black = part != 1
                val idx = 2 + s * part
                while (k <= limit) {
                    val px = x + s * k * dx; val py = y + s * k * dy
                    if (px !in 0 until b.w || py !in 0 until b.h) { if (part < 2) return null else break }
                    if (b[px, py] != black) break
                    c[idx]++; k++
                }
            }
            end[side] = c[2 + s] + c[2 + 2 * s]
            if (side == 0) end[0] = k
            else return if (ratioOk(c)) Pair((k - end[0]) / 2.0, c.sum()) else null
        }
        return null
    }

    private fun finders(b: Bin): List<Pt> {
        val out = ArrayList<Pt>()
        for (y in 0 until b.h) {
            val run = IntArray(5)
            var n = 0
            var x = 0
            while (x < b.w) {
                val col = b[x, y]
                val s = x
                while (x < b.w && b[x, y] == col) x++
                for (i in 0..3) run[i] = run[i + 1]
                run[4] = x - s
                n++
                if (!col || n < 5 || !ratioOk(run)) continue
                val total = run.sum()
                val cx = x - run[4] - run[3] - run[2] / 2.0
                val v = cross(b, cx.toInt(), y, 0, 1, total) ?: continue
                val cy = y + v.first
                val hh = cross(b, cx.toInt(), cy.roundToInt(), 1, 0, total) ?: continue
                if (max(v.second, hh.second) > 2.2 * min(v.second, hh.second)) continue
                val fx = cx.toInt() + hh.first
                val m = (v.second + hh.second) / 14.0
                val near = out.indexOfFirst { hypot(it.x - fx, it.y - cy) < 2.5 * m && it.m < 1.6 * m && m < 1.6 * it.m }
                if (near < 0) out += Pt(fx, cy, m) else {
                    val o = out[near]; val k = o.n
                    out[near] = Pt((o.x * k + fx) / (k + 1), (o.y * k + cy) / (k + 1), (o.m * k + m) / (k + 1), k + 1)
                }
            }
        }
        return out
    }

    /** 三点越像等腰直角三角形分越低；返回的顺序是 左上、右上、左下 */
    private fun score(a: Pt, b: Pt, c: Pt): Pair<Double, List<Pt>>? {
        fun d(p: Pt, q: Pt) = hypot(p.x - q.x, p.y - q.y)
        val (tl, p, q) = listOf(Triple(a, b, c), Triple(b, a, c), Triple(c, a, b)).maxBy { d(it.second, it.third) }
        val l1 = d(tl, p); val l2 = d(tl, q); val hyp = d(p, q)
        val ms = listOf(a.m, b.m, c.m)
        if (ms.max() > 2 * ms.min() || min(l1, l2) < 10 * ms.min()) return null
        val s = abs(l1 - l2) / max(l1, l2) + abs(hyp * hyp / (l1 * l1 + l2 * l2) - 1) + (ms.max() / ms.min() - 1) * 0.5
        if (s > 1.6) return null
        val turn = (p.x - tl.x) * (q.y - tl.y) - (p.y - tl.y) * (q.x - tl.x)
        return s to if (turn > 0) listOf(tl, p, q) else listOf(tl, q, p)
    }

    /** 四点透视：码坐标 → 图坐标 */
    private class Warp(src: Array<DoubleArray>, dst: Array<DoubleArray>) {
        private val h = DoubleArray(9)

        init {
            val a = Array(8) { DoubleArray(9) }
            for (i in 0..3) {
                val (x, y) = src[i]; val (u, v) = dst[i]
                a[2 * i] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y, u)
                a[2 * i + 1] = doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -v * x, -v * y, v)
            }
            for (c in 0..7) {
                val p = (c..7).maxBy { abs(a[it][c]) }
                val t = a[c]; a[c] = a[p]; a[p] = t
                val pv = a[c][c].let { if (abs(it) < 1e-12) 1e-12 else it }
                for (k in c..8) a[c][k] /= pv
                for (r in 0..7) if (r != c) { val f = a[r][c]; for (k in c..8) a[r][k] -= f * a[c][k] }
            }
            for (i in 0..7) h[i] = a[i][8]
            h[8] = 1.0
        }

        fun x(x: Double, y: Double) = (h[0] * x + h[1] * y + h[2]) / (h[6] * x + h[7] * y + h[8])
        fun y(x: Double, y: Double) = (h[3] * x + h[4] * y + h[5]) / (h[6] * x + h[7] * y + h[8])
        fun at(b: Bin, cx: Double, cy: Double) = b[Math.floor(x(cx, cy)).toInt(), Math.floor(y(cx, cy)).toInt()]
    }

    private const val SLOW_NS = 200_000_000L

    private fun read(b: Bin, t: List<Pt>, strict: Boolean, end: Long): String? {
        val (tl, tr, bl) = t
        // 沿边方向的模块大小：定位点直径受倾斜影响，用两端平均
        val sideLen = (hypot(tr.x - tl.x, tr.y - tl.y) + hypot(bl.x - tl.x, bl.y - tl.y)) / 2
        val guess = ((sideLen / moduleAlong(b, t) + 7 - 17) / 4).roundToInt()
        val seen = HashSet<Int>()
        for (dv in intArrayOf(0, 1, -1, 2, -2)) {
            val v = guess + dv
            if (v !in 1..40 || !seen.add(v)) continue
            val n = 17 + 4 * v
            val br = doubleArrayOf(tr.x + bl.x - tl.x, tr.y + bl.y - tl.y)
            fun warp(px: Double, py: Double, c: Double) = Warp(
                arrayOf(doubleArrayOf(3.5, 3.5), doubleArrayOf(n - 3.5, 3.5), doubleArrayOf(3.5, n - 3.5), doubleArrayOf(c, c)),
                arrayOf(doubleArrayOf(tl.x + .5, tl.y + .5), doubleArrayOf(tr.x + .5, tr.y + .5), doubleArrayOf(bl.x + .5, bl.y + .5), doubleArrayOf(px, py))
            )
            val flat = warp(br[0] + .5, br[1] + .5, n - 3.5)
            // 定位点之间的黑白相间线不受右下角影响：对不上就说明版本或三点不对，快的一轮先跳过
            var hit = 0
            for (k in 8 until n - 8) {
                if (flat.at(b, k + .5, 6.5) == (k % 2 == 0)) hit++
                if (flat.at(b, 6.5, k + .5) == (k % 2 == 0)) hit++
            }
            if (strict != (hit >= 2 * (n - 16) * 0.75)) continue
            val tries = ArrayList<Warp>()
            if (v >= 2) {
                // 在预计位置附近找校正图形，按匹配的模块数排序
                val c = n - 6.5
                val ex = flat.x(c, c); val ey = flat.y(c, c)
                val m = sideLen / (n - 7)
                val r = (m * max(4.0, n / 7.0)).toInt()
                val step = max(1, (m / 3).toInt())
                val cand = ArrayList<Triple<Int, Double, Warp>>()
                for (dy in -r..r step step) if (System.nanoTime() < end) for (dx in -r..r step step) {
                    if (!b[(ex + dx).toInt(), (ey + dy).toInt()]) continue
                    val w = warp(ex + dx, ey + dy, c)
                    var s = 0
                    for (j in -2..2) for (i in -2..2) {
                        val black = max(abs(i), abs(j)) != 1
                        if (w.at(b, c + i, c + j) == black) s++
                    }
                    if (s >= 21) cand += Triple(s, hypot(dx.toDouble(), dy.toDouble()), w)
                }
                cand.sortWith(compareBy({ -it.first }, { it.second }))
                // 同分的取中心：先试最高分的一批的中位
                val best = cand.takeWhile { it.first == cand[0].first }
                if (best.isNotEmpty()) {
                    val mx = best.map { it.third.x(c, c) }.average(); val my = best.map { it.third.y(c, c) }.average()
                    tries += warp(mx, my, c)
                }
                tries += cand.take(6).map { it.third }
            }
            tries += flat
            if (v == 1) {
                // 版本 1 没有校正图形：右下角从近到远挪着试
                val m = sideLen / (n - 7)
                val off = (-6..6).flatMap { y -> (-6..6).map { x -> x * m / 2 to y * m / 2 } }
                off.sortedBy { hypot(it.first, it.second) }.drop(1)
                    .forEach { (dx, dy) -> tries += warp(br[0] + .5 + dx, br[1] + .5 + dy, n - 3.5) }
            }
            for (w in tries) {
                if (System.nanoTime() > end) return null
                val grid = Array(n) { y -> BooleanArray(n) { x -> w.at(b, x + .5, y + .5) } }
                decodeGrid(grid)?.let { return it }
            }
        }
        return null
    }

    /** 沿两条边量定位图形的宽度（7 个模块），得到该方向上的模块大小 */
    private fun moduleAlong(b: Bin, t: List<Pt>): Double {
        fun width(p: Pt, q: Pt): Double {
            val d = hypot(q.x - p.x, q.y - p.y)
            val ux = (q.x - p.x) / d; val uy = (q.y - p.y) / d
            var sum = 0.0
            for (s in intArrayOf(-1, 1)) {
                var k = 0.0; var changes = 0; var last = true
                while (k < 12 * p.m && changes < 3) {
                    k += 0.5
                    val c = b[(p.x + .5 + s * ux * k).toInt(), (p.y + .5 + s * uy * k).toInt()]
                    if (c != last) { changes++; last = c }
                }
                sum += k
            }
            return sum / 7
        }
        val (tl, tr, bl) = t
        return listOf(width(tl, tr), width(tr, tl), width(tl, bl), width(bl, tl)).average()
    }

    // ---- 解码 ----

    private val ECC = arrayOf(
        intArrayOf(7, 10, 15, 20, 26, 18, 20, 24, 30, 18, 20, 24, 26, 30, 22, 24, 28, 30, 28, 28, 28, 28, 30, 30, 26, 28, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30),
        intArrayOf(10, 16, 26, 18, 24, 16, 18, 22, 22, 26, 30, 22, 22, 24, 24, 28, 28, 26, 26, 26, 26, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28),
        intArrayOf(13, 22, 18, 26, 18, 24, 18, 22, 20, 24, 28, 26, 24, 20, 30, 24, 28, 28, 26, 30, 28, 30, 30, 30, 30, 28, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30),
        intArrayOf(17, 28, 22, 16, 22, 28, 26, 26, 24, 28, 24, 28, 22, 24, 24, 30, 28, 28, 26, 28, 30, 24, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30)
    )
    private val BLOCKS = arrayOf(
        intArrayOf(1, 1, 1, 1, 1, 2, 2, 2, 2, 4, 4, 4, 4, 4, 6, 6, 6, 6, 7, 8, 8, 9, 9, 10, 12, 12, 12, 13, 14, 15, 16, 17, 18, 19, 19, 20, 21, 22, 24, 25),
        intArrayOf(1, 1, 1, 2, 2, 4, 4, 4, 5, 5, 5, 8, 9, 9, 10, 10, 11, 13, 14, 16, 17, 17, 18, 20, 21, 23, 25, 26, 28, 29, 31, 33, 35, 37, 38, 40, 43, 45, 47, 49),
        intArrayOf(1, 1, 2, 2, 4, 4, 6, 6, 8, 8, 8, 10, 12, 16, 12, 17, 16, 18, 21, 20, 23, 23, 25, 27, 29, 34, 34, 35, 38, 40, 43, 45, 48, 51, 53, 56, 59, 62, 65, 68),
        intArrayOf(1, 1, 2, 4, 4, 4, 5, 6, 8, 8, 11, 11, 16, 16, 18, 16, 19, 21, 25, 25, 25, 34, 30, 32, 35, 37, 40, 42, 45, 48, 51, 54, 57, 60, 63, 66, 70, 74, 77, 81)
    )

    private fun alignPos(v: Int): IntArray {
        if (v == 1) return IntArray(0)
        val c = v / 7 + 2
        val step = if (v == 32) 26 else (v * 4 + c * 2 + 1) / (c * 2 - 2) * 2
        return IntArray(c) { if (it == 0) 6 else v * 4 + 10 - (c - 1 - it) * step }
    }

    internal fun decodeGrid(g: Array<BooleanArray>): String? {
        val n = g.size
        val v = (n - 17) / 4
        // 格式信息两份，取汉明距离最小的
        val f = IntArray(2)
        fun bit(k: Int, x: Int, y: Int) { f[k] = (f[k] shl 1) or (if (g[y][x]) 1 else 0) }
        for (i in 0..5) bit(0, i, 8)
        bit(0, 7, 8); bit(0, 8, 8); bit(0, 8, 7)
        for (i in 5 downTo 0) bit(0, 8, i)
        for (i in 0..6) bit(1, 8, n - 1 - i)
        for (i in 7 downTo 0) bit(1, n - 1 - i, 8)
        var best = 99; var fmt = 0
        for (d in 0..31) {
            var r = d
            repeat(10) { r = (r shl 1) xor ((r shr 9) * 0x537) }
            val code = ((d shl 10) or r) xor 0x5412
            for (x in f) { val e = Integer.bitCount(code xor x); if (e < best) { best = e; fmt = d } }
        }
        if (best > 3) return null
        val ec = intArrayOf(1, 0, 3, 2)[fmt shr 3]
        val mask = fmt and 7

        val fn = Array(n) { BooleanArray(n) }
        fun fill(x: Int, y: Int, w: Int, h: Int) {
            for (j in y until y + h) for (i in x until x + w) if (i in 0 until n && j in 0 until n) fn[j][i] = true
        }
        fill(0, 0, 9, 9); fill(n - 8, 0, 8, 9); fill(0, n - 8, 9, 8)
        fill(6, 0, 1, n); fill(0, 6, n, 1)
        val ap = alignPos(v)
        for (i in ap.indices) for (j in ap.indices) {
            val corner = (i == 0 && j == 0) || (i == 0 && j == ap.size - 1) || (i == ap.size - 1 && j == 0)
            if (!corner) fill(ap[i] - 2, ap[j] - 2, 5, 5)
        }
        if (v >= 7) { fill(n - 11, 0, 3, 6); fill(0, n - 11, 6, 3) }

        val raw = ArrayList<Int>()
        var acc = 0; var cnt = 0
        var right = n - 1
        var up = true
        while (right > 0) {
            if (right == 6) right--
            for (k in 0 until n) {
                val y = if (up) n - 1 - k else k
                for (x in intArrayOf(right, right - 1)) {
                    if (fn[y][x]) continue
                    val inv = when (mask) {
                        0 -> (x + y) % 2 == 0
                        1 -> y % 2 == 0
                        2 -> x % 3 == 0
                        3 -> (x + y) % 3 == 0
                        4 -> (x / 3 + y / 2) % 2 == 0
                        5 -> x * y % 2 + x * y % 3 == 0
                        6 -> (x * y % 2 + x * y % 3) % 2 == 0
                        else -> ((x + y) % 2 + x * y % 3) % 2 == 0
                    }
                    acc = (acc shl 1) or (if (g[y][x] != inv) 1 else 0)
                    if (++cnt == 8) { raw += acc and 0xFF; acc = 0; cnt = 0 }
                }
            }
            up = !up
            right -= 2
        }

        val nb = BLOCKS[ec][v - 1]; val ne = ECC[ec][v - 1]
        val short = raw.size / nb; val nShort = nb - raw.size % nb
        val bl = Array(nb) { IntArray(short + if (it >= nShort) 1 else 0) }
        var o = 0
        for (i in 0 until short - ne + 1) for (k in 0 until nb) if (i < bl[k].size - ne) bl[k][i] = raw[o++]
        for (i in 0 until ne) for (k in 0 until nb) bl[k][bl[k].size - ne + i] = raw[o++]
        val data = ArrayList<Int>()
        for (k in bl) {
            if (!correct(k, ne)) return null
            for (i in 0 until k.size - ne) data += k[i]
        }
        return text(data, v)
    }

    private val EXP = IntArray(512)
    private val LOG = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) { EXP[i] = x; LOG[x] = i; x = x shl 1; if (x > 255) x = x xor 0x11D }
        for (i in 255 until 512) EXP[i] = EXP[i - 255]
    }

    private fun mul(a: Int, b: Int) = if (a == 0 || b == 0) 0 else EXP[LOG[a] + LOG[b]]
    private fun inv(a: Int) = EXP[255 - LOG[a]]

    /** Reed–Solomon 原地纠错；纠不了返回 false */
    internal fun correct(c: IntArray, ne: Int): Boolean {
        val syn = IntArray(ne) { i -> c.fold(0) { a, x -> mul(a, EXP[i]) xor x } }
        if (syn.all { it == 0 }) return true
        var lam = IntArray(ne + 1).also { it[0] = 1 }
        var prev = lam.copyOf()
        var len = 0; var m = 1; var bb = 1
        for (i in 0 until ne) {
            var d = syn[i]
            for (j in 1..len) d = d xor mul(lam[j], syn[i - j])
            if (d == 0) { m++; continue }
            val t = lam.copyOf()
            val f = mul(d, inv(bb))
            for (j in 0..ne - m) lam[j + m] = lam[j + m] xor mul(f, prev[j])
            if (2 * len <= i) { len = i + 1 - len; prev = t; bb = d; m = 1 } else m++
        }
        if (len > ne / 2) return false
        val om = IntArray(ne) { i -> (0..min(i, len)).fold(0) { a, j -> a xor mul(lam[j], syn[i - j]) } }
        var found = 0
        for (p in c.indices) {
            val xi = EXP[(255 - (c.size - 1 - p) % 255) % 255]
            var s = 0; var pw = 1; var der = 0
            for (j in 0..len) {
                val q = mul(lam[j], pw)
                s = s xor q
                if (j % 2 == 1) der = der xor q
                pw = mul(pw, xi)
            }
            if (s != 0) continue
            if (der == 0) return false
            var o = 0; pw = 1
            for (j in 0 until ne) { o = o xor mul(om[j], pw); pw = mul(pw, xi) }
            // fcr = 0：错误值 = Ω(Xi⁻¹) / (Xi⁻¹ Λ'(Xi⁻¹))，der 已经带了 Xi⁻¹
            c[p] = c[p] xor mul(o, inv(der))
            found++
        }
        return found == len && (0 until ne).all { i -> c.fold(0) { a, x -> mul(a, EXP[i]) xor x } == 0 }
    }

    private fun text(d: List<Int>, v: Int): String? {
        var p = 0
        val total = d.size * 8
        fun bits(n: Int): Int {
            var r = 0
            repeat(n) { r = (r shl 1) or (if (p < total) (d[p shr 3] shr (7 - (p and 7))) and 1 else 0); p++ }
            return r
        }
        val g = if (v < 10) 0 else if (v < 27) 1 else 2
        val sb = StringBuilder()
        val al = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ \$%*+-./:"
        while (total - p >= 4) {
            when (bits(4)) {
                0 -> break
                1 -> {
                    var n = bits(intArrayOf(10, 12, 14)[g])
                    while (n > 0) {
                        val k = min(3, n)
                        sb.append(bits(intArrayOf(0, 4, 7, 10)[k]).toString().padStart(k, '0')); n -= k
                    }
                }
                2 -> {
                    var n = bits(intArrayOf(9, 11, 13)[g])
                    while (n > 1) {
                        val x = bits(11)
                        if (x >= 45 * 45) return null
                        sb.append(al[x / 45]).append(al[x % 45]); n -= 2
                    }
                    if (n == 1) sb.append(al.getOrNull(bits(6)) ?: return null)
                }
                4 -> {
                    val n = bits(if (g == 0) 8 else 16)
                    if (n * 8 > total - p) return null
                    val by = ByteArray(n) { bits(8).toByte() }
                    val u = String(by, Charsets.UTF_8)
                    sb.append(if ('\uFFFD' in u) String(by, charset("GB18030")) else u)
                }
                7 -> { val h = bits(8); if (h and 0x80 != 0) bits(if (h and 0x40 != 0) 16 else 8) }
                8 -> {
                    val n = bits(intArrayOf(8, 10, 12)[g])
                    if (n * 13 > total - p) return null
                    val by = ByteArray(2 * n)
                    for (i in 0 until n) {
                        val x = bits(13)
                        var s = (x / 0xC0 shl 8) or (x % 0xC0)
                        s += if (s < 0x1F00) 0x8140 else 0xC140
                        by[2 * i] = (s shr 8).toByte(); by[2 * i + 1] = s.toByte()
                    }
                    sb.append(String(by, charset("Shift_JIS")))
                }
                3 -> bits(16)
                5 -> {}
                9 -> bits(8)
                // 纠错已经通过，后面的怪数据多半是编码器没写结束符：保留已解出的部分
                else -> break
            }
        }
        return sb.toString().takeIf { it.isNotEmpty() }
    }
}
