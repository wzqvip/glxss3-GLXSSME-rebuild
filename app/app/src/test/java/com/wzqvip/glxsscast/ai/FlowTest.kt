package com.wzqvip.glxsscast.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import kotlin.math.sin

class FlowTest {
    /** 有花纹的画面，整体移动 (dx, dy) 像素 */
    private fun scene(dx: Float, dy: Float) = Gray.of(FloatArray(Gray.W * Gray.H) {
        val x = it % Gray.W - dx; val y = it / Gray.W - dy
        120 + 40 * sin(x * .21f + y * .05f) + 40 * sin(y * .27f - x * .08f) + 25 * sin((x + y) * .09f)
    })

    @Test
    fun followsMovement() {
        val x = FloatArray(8) { .2f + it * .08f }; val y = FloatArray(8) { .3f + it * .05f }
        val x0 = x.copyOf(); val y0 = y.copyOf()
        val d = Flow.move(scene(0f, 0f), scene(7.5f, -4.3f), x, y)
        assertEquals(7.5f, d[0] * Gray.W, .3f)
        assertEquals(-4.3f, d[1] * Gray.H, .3f)
        for (i in x.indices) {
            assertEquals(7.5f, (x[i] - x0[i]) * Gray.W, .4f)
            assertEquals(-4.3f, (y[i] - y0[i]) * Gray.H, .4f)
        }
    }

    @Test
    fun flatImageIsNotTracked() {
        val g = Gray.of(FloatArray(Gray.W * Gray.H) { 90f })
        assertFalse(Flow.point(g, g, 100f, 90f, FloatArray(2)))
        val x = floatArrayOf(.5f, .6f)
        Flow.move(g, g, x, floatArrayOf(.5f, .5f))
        assertEquals(.5f, x[0], 0f)
    }

    /** 200 ms 前的识别结果，要推到最新一帧的位置，之后继续跟着走 */
    @Test
    fun lateResultCatchesUp() {
        val f = Follower()
        for (k in 0..6) f.video(scene(k * 3f, 0f), 1000L + k * 33)
        val links = listOf(0 to 1)
        f.put(listOf(Mark(x = floatArrayOf(.4f, .5f), y = floatArrayOf(.5f, .5f), links = links)), 1000)
        assertEquals(.4f + 18f / Gray.W, f.now(0f)[0].x[0], .003f)
        f.video(scene(21f, 0f), 1231)
        assertEquals(.4f + 21f / Gray.W, f.now(0f)[0].x[0], .003f)
        // 提前量：3 像素 / 33 ms
        assertEquals(.4f + 24f / Gray.W, f.now(.033f)[0].x[0], .004f)
    }
}
