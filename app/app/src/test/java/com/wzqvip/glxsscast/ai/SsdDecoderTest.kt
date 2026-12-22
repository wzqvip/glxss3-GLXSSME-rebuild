package com.wzqvip.glxsscast.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SsdDecoderTest {
    /** 电脑上对一张人像照片算出的网络输出；期望值来自 tools/ssd_convert.py */
    @Test
    fun person() {
        val raw = javaClass.getResourceAsStream("/ssd_person.bin")!!.readBytes()
        val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val hits = SsdDecoder.decode(FloatArray(raw.size / 2) { G26Ai.half(b.short.toInt() and 0xFFFF) })!!
        assertEquals(listOf("人"), hits.map { it.name })
        b.rewind()
        val v = FloatArray(raw.size / 2) { G26Ai.half(b.short.toInt() and 0xFFFF) }
        assertEquals(1, SsdDecoder.decode(v, types = setOf(SsdDecoder.PERSON))!!.size)
        assertEquals(0, SsdDecoder.decode(v, types = SsdDecoder.ALL - SsdDecoder.PERSON)!!.size)
        assertEquals("人 1", SsdDecoder.summary(hits))
        val h = hits[0]
        listOf(1f to h.score, .006f to h.l, .012f to h.t, .997f to h.r, .997f to h.b).forEach { (e, a) -> assertEquals(e, a, .003f) }
    }

    @Test
    fun steady() {
        fun hit(type: Int, s: Float, x: Float = 0f) = SsdDecoder.Hit(type, s, x, 0f, x + .4f, 1f)
        val seen = listOf(hit(15, .7f))
        assertEquals(0, SsdDecoder.steady(emptyList(), listOf(hit(15, .4f))).size)
        assertEquals(1, SsdDecoder.steady(seen, listOf(hit(15, .4f, .05f))).size)
        assertEquals(0, SsdDecoder.steady(seen, listOf(hit(15, .4f, .5f), hit(8, .4f)), hold = 0).size)
        // 漏检后再保留 3 帧；重新认出时不重复
        var s: List<SsdDecoder.Hit> = seen
        assertEquals(listOf(1, 1, 1, 0), List(4) { s = SsdDecoder.steady(s, emptyList()); s.size })
        s = SsdDecoder.steady(seen, emptyList())
        assertEquals(1, SsdDecoder.steady(s, listOf(hit(15, .4f, .05f))).size)
    }

    @Test
    fun wrongLength() {
        assertEquals(1917, SsdDecoder.count)
        assertNull(SsdDecoder.decode(FloatArray(100)))
    }
}
