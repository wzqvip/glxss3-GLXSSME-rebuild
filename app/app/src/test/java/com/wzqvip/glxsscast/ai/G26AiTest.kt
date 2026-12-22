package com.wzqvip.glxsscast.ai

import com.wzqvip.glxsscast.diag.G26Probe
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class G26AiTest {
    @Test fun parserHandlesSplitsAndGarbage() {
        val a = G26Probe.packet(0x0A, byteArrayOf(1, 4, 9))
        val b = G26Probe.packet(2, ByteArray(700) { it.toByte() })
        val all = byteArrayOf(0x0D, 0x0A, 5) + a + b
        val got = ArrayList<G26Ai.Packet>()
        val p = G26Ai.Parser { got += it }
        all.toList().chunked(7).forEach { p.feed(it.toByteArray(), it.size) }
        assertEquals(listOf(0x0A, 2), got.map { it.cmd })
        assertArrayEquals(byteArrayOf(1, 4, 9), got[0].data)
        assertEquals(700, got[1].data.size)
    }

    @Test fun paramOffsets() {
        val p = G26Ai.params(1, 2, 2, 5, 60, intArrayOf(1280, 720, 1), intArrayOf(320, 321, 4), floatArrayOf(1f, 2f, 3f, 4f))
        assertEquals(178, p.size)
        val b = ByteBuffer.wrap(p, 2, 176).slice().order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(listOf(1, 1, 2, 2, 5, 60, 0), (0..6).map { b.get(it).toInt() })
        assertEquals(1280, b.getShort(7).toInt())
        assertEquals(1, b.getInt(0x0B))
        assertEquals(321, b.getShort(0x11).toInt())
        assertEquals(4, b.getInt(0x13))
        assertEquals(1f, b.getFloat(0x17), 0f)
        assertEquals(4f, b.getFloat(0x23), 0f)
    }

    @Test fun halfFloats() {
        assertEquals(1f, G26Ai.half(0x3C00), 0f)
        assertEquals(-2f, G26Ai.half(0xC000), 0f)
        assertEquals(65504f, G26Ai.half(0x7BFF), 0f)
        assertEquals(5.9604645e-8f, G26Ai.half(1), 0f)
    }

    @Test fun halfRoundTrip() {
        for (h in 0x0400..0x7BFF) assertEquals(h, G26Ai.toHalf(G26Ai.half(h)))
        assertEquals(0xBC00, G26Ai.toHalf(-1f))
        assertEquals(0, G26Ai.toHalf(0f))
    }

    @Test fun onlyWebLinksOpen() {
        assertEquals("https://a.b/c", AiLab.link(" https://a.b/c "))
        for (s in listOf("javascript:alert(1)", "intent://x", "tel:123", "看 https://a.b")) assertEquals(null, AiLab.link(s))
    }

    @Test
    fun centerInputCropsMiddleAsBgr() {
        val f = ByteArray(G26Ai.FRAME_BYTES)
        val n = 1280 * 720
        f.fill(-128, n, f.size)
        // 正中 640×360 涂红，外面全黑
        for (y in 180 until 540) for (x in 320 until 960) {
            f[y * 1280 + x] = 76
            f[n + y / 2 * 640 + x / 2] = 85
            f[n * 5 / 4 + y / 2 * 640 + x / 2] = -1
        }
        val b = ByteBuffer.wrap(G26Ai.centerInput(f, 300, 300)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(300 * 300 * 6, b.capacity())
        for (p in listOf(0, 299, 45000, 89999)) {
            val c = List(3) { G26Ai.half(b.getShort((p * 3 + it) * 2).toInt() and 0xFFFF) }
            listOf(-1f, -1f, 1f).forEachIndexed { i, e -> assertEquals(e, c[i], .03f) }
        }
    }

    @Test
    fun screenYuvTransparentAndColors() {
        val n = G26Ai.SCREEN_W * G26Ai.SCREEN_H
        val px = IntArray(n)
        val green = 0xFF00FF00.toInt()
        for (y in 0..1) for (x in 0..1) { px[y * 640 + x] = green; px[y * 640 + x + 2] = 0xFF000000.toInt() }
        val o = ByteArray(G26Ai.SCREEN_BYTES)
        G26Ai.screenYuv(px, o)
        fun u(i: Int) = o[i].toInt() and 0xFF
        assertEquals(listOf(149, 3, 1), listOf(u(0), u(2), u(4)))
        assertEquals(listOf(43, 128, 128), listOf(u(n), u(n + 1), u(n + 2)))
        assertEquals(listOf(21, 128, 128), listOf(u(n * 5 / 4), u(n * 5 / 4 + 1), u(n * 5 / 4 + 2)))
    }
}
