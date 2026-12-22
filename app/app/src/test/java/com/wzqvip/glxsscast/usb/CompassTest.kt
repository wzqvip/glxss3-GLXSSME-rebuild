package com.wzqvip.glxsscast.usb

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class CompassTest {
    private val level = intArrayOf(0, 8192, 0)

    /** 平视时 +X 在右：朝向 h 度时，北向磁场在机身坐标里的分量 */
    private fun field(h: Double) = Math.toRadians(h).let {
        intArrayOf((-300 * sin(it)).toInt(), 200, (300 * cos(it)).toInt())
    }

    @Test fun cardinalDirections() {
        val c = Compass()
        for (h in listOf(0.0, 90.0, 180.0, 270.0)) {
            val got = c.heading(field(h), level)!!.toDouble()
            val err = ((got - h + 540) % 360) - 180
            assertEquals("h=$h got=$got", 0.0, err, 1.0)
        }
    }

    @Test fun noDataGivesNull() {
        assertNull(Compass().heading(IntArray(3), level))
        assertNull(Compass().heading(field(0.0), IntArray(3)))
        assertNull(Compass().heading(field(0.0), intArrayOf(0, 0, 8192)))
    }

    @Test fun calibrationRemovesOffset() {
        val c = Compass()
        c.start()
        for (i in 0 until 360 step 5) {
            val a = Math.toRadians(i.toDouble())
            c.add(intArrayOf(500 + (300 * cos(a)).toInt(), -200 + (300 * sin(a)).toInt(), 100 + (300 * cos(a * 2)).toInt()))
        }
        assertTrue(c.finish())
        assertEquals(500f, c.offset[0], 2f)
        assertEquals(-200f, c.offset[1], 2f)
        val d = Compass().apply { load(c.save()) }
        assertTrue(d.valid)
        assertArrayEquals(c.offset, d.offset, 0f)
    }

    @Test fun tooLittleMotionIsRejected() {
        val c = Compass()
        c.start()
        repeat(100) { c.add(intArrayOf(10 + it, 5, 5)) }
        assertFalse(c.finish())
        assertFalse(c.valid)
        c.load("1,2,3"); c.load("0,0,0,0,1,1"); c.load(null)
        assertFalse(c.valid)
    }
}
