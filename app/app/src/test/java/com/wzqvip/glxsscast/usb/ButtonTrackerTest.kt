package com.wzqvip.glxsscast.usb

import com.wzqvip.glxsscast.usb.ButtonTracker.Result.*
import org.junit.Assert.assertEquals
import org.junit.Test

class ButtonTrackerTest {
    /** 每 [step] ms 一包：松 → 按住 [hold] ms → 松 */
    private fun press(hold: Long, step: Long): List<ButtonTracker.Result> {
        val b = ButtonTracker()
        val out = ArrayList<ButtonTracker.Result>()
        var t = 0L
        while (t <= hold + 4 * step) {
            out += b.update(if (t >= step && t < step + hold) 1 else 0, t)
            t += step
        }
        return out.filter { it != NONE }
    }

    @Test fun shortPressIsOneClick() {
        assertEquals(listOf(CLICK), press(80, 16))
        assertEquals(listOf(CLICK), press(400, 16))   // 旧逻辑在 16 ms 间隔下会误判长按
        assertEquals(listOf(CLICK), press(300, 300))
    }

    @Test fun longPressFiresOnceAndNoClick() {
        assertEquals(listOf(LONG), press(1500, 16))
        assertEquals(listOf(LONG), press(1500, 300))
    }

    @Test fun heldAtStartIsIgnored() {
        val b = ButtonTracker()
        assertEquals(NONE, b.update(1, 0))
        assertEquals(NONE, b.update(1, 2000))
        assertEquals(NONE, b.update(0, 2100))
        b.update(1, 3000)
        assertEquals(CLICK, b.update(0, 3100))
    }
}
