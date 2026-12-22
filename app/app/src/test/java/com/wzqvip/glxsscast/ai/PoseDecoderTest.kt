package com.wzqvip.glxsscast.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PoseDecoderTest {
    /** 眼镜对一张上半身照片算出的输出；期望值来自 tools/posenet_convert.py */
    @Test
    fun person() {
        val raw = javaClass.getResourceAsStream("/pose_person.bin")!!.readBytes()
        val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val p = PoseDecoder.decode(FloatArray(raw.size / 2) { G26Ai.half(b.short.toInt() and 0xFFFF) }, PoseDecoder.FAR)!!
        assertEquals(1, p.size)
        assertEquals(.4344f, p[0].score, .001f)
        val x = listOf(.509f, .543f, .469f, .590f, .423f, .682f, .335f)
        val y = listOf(.386f, .312f, .316f, .388f, .387f, .719f, .717f)
        for (i in x.indices) {
            assertEquals(x[i], p[0].x[i], .002f)
            assertEquals(y[i], p[0].y[i], .002f)
        }
        // 膝盖和脚踝不在画面里
        for (i in 13..16) assertEquals(0f, p[0].s[i], .1f)
    }

    @Test
    fun dropsGhosts() {
        fun p(s: Float, x: Float = .5f) = PoseDecoder.Pose(FloatArray(17) { x }, FloatArray(17) { .5f }, FloatArray(17), s)
        assertEquals(listOf(.8f, .43f), PoseDecoder.people(listOf(p(.8f), p(.43f), p(.35f)), emptyList()).map { it.score })
        // 已经在跟的人允许低一些，别处的不行
        assertEquals(listOf(.3f), PoseDecoder.people(listOf(p(.3f, .55f), p(.35f, .9f)), listOf(p(.5f))).map { it.score })
    }

    @Test
    fun nobodyAndWrongLength() {
        assertEquals(0, PoseDecoder.decode(FloatArray(PoseDecoder.size(PoseDecoder.FAST)) { -10f }, PoseDecoder.FAST)!!.size)
        assertNull(PoseDecoder.decode(FloatArray(100), PoseDecoder.FAST))
    }
}
