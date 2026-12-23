package com.wzqvip.glxsscast.record

import org.junit.Assert.assertEquals
import org.junit.Test

class Yuv420Test {
    private fun ByteArray.u(i: Int) = this[i].toInt() and 255

    @Test
    fun overlayOnlyTouchesOpaquePixelsInRange() {
        val yuv = ByteArray(4 * 4 * 3 / 2) { 100 }
        val px = IntArray(16)
        px[0] = 0xFF00FF00.toInt()   // 第 0 行，不在范围内
        px[8] = 0xFF00FF00.toInt()   // 第 2 行第 0 列
        px[9] = 0x8000FF00.toInt()   // 半透明
        Yuv420.overlay(px, yuv, 4, 4, 2, 4)
        assertEquals(100, yuv.u(0))
        assertEquals(149, yuv.u(8))
        assertEquals(124, yuv.u(9))
        assertEquals(100, yuv.u(10))
        assertEquals(100, yuv.u(16))
        assertEquals(43, yuv.u(18))
        assertEquals(21, yuv.u(22))
    }

    @Test
    fun limitMapsFullRange() {
        val yuv = byteArrayOf(0, -1, 0, -1, -128, 0)
        Yuv420.limit(yuv, 2, 2)
        assertEquals(listOf(16, 235, 16, 235, 128, 16), yuv.indices.map { yuv.u(it) })
    }
}
