package com.wzqvip.glxsscast.uvc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 用真机（GLXSS G25）描述符原始字节测 [FrameDescriptor] */
class FrameDescriptorTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun parse(s: String) = hex(s).let { FrameDescriptor.parse(it, 0, it.size) }

    @Test
    fun standardLayout720p() {
        val f = parse("4e240503020005d0020080c61300008d2700181500151605000d0a8b02007da102008bb902003ac60200151605001673050067de0500801a06009a5b06005ea2060091ef06001e44070020a10700")!!
        assertEquals(1280, f.width)
        assertEquals(720, f.height)
        assertEquals(1382400, f.maxFrameSize)
        assertEquals(30f, f.fps, 0.01f)
        assertEquals(13, f.intervals.size)
    }

    /** 固件少了 dwMaxVideoFrameBufferSize：以前被解析成 0.04 fps 然后过滤掉 */
    @Test
    fun shortLayout8mp() {
        val f = parse("1a24050602c00c900900a0263900e2b60040420f000140420f00")!!
        assertEquals(3264, f.width)
        assertEquals(2448, f.height)
        assertEquals(0, f.maxFrameSize)
        assertEquals(10f, f.fps, 0.01f)
        assertEquals(listOf(1_000_000), f.intervals)
    }

    @Test
    fun shortLayout960p() {
        val f = parse("1a240502020005c00300005e1a00201c00151605000115160500")!!
        assertEquals(1280, f.width)
        assertEquals(960, f.height)
        assertEquals(30f, f.fps, 0.01f)
    }

    @Test
    fun truncatedIsRejected() {
        assertNull(FrameDescriptor.parse(ByteArray(10), 0, 10))
        assertNull(FrameDescriptor.parse(ByteArray(30), 10, 30))
    }
}
