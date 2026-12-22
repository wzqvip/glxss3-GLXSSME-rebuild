package com.wzqvip.glxsscast.record

import org.junit.Assert.*
import org.junit.Test

class MicMixTest {
    @Test fun picksOneChannel() {
        val src = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val l = src.copyOf(); val r = src.copyOf()
        assertEquals(4, pickChannel(l, 8, false))
        assertEquals(4, pickChannel(r, 8, true))
        assertArrayEquals(byteArrayOf(1, 2, 5, 6), l.copyOf(4))
        assertArrayEquals(byteArrayOf(3, 4, 7, 8), r.copyOf(4))
    }
}
