package com.wzqvip.glxsscast.diag

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class G26ProbeTest {
    @Test fun crcXmodem() = assertEquals(0x31C3, G26Probe.crc16("123456789".toByteArray()))

    @Test fun rebootPacket() = assertArrayEquals(
        byteArrayOf(0x0D, 0x0A, 0x0C, 1, 0, 0, 0, 0, 4, 0, 0, 0, 0, 0, 0, 0),
        G26Probe.packet(1, ByteArray(4))
    )
}
