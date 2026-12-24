package com.wzqvip.glxsscast

import com.wzqvip.glxsscast.media.PhotoLocation
import org.junit.Assert.assertEquals
import org.junit.Test

class PhotoLocationTest {
    @Test
    fun dmsForExif() {
        assertEquals("39/1,54/1,0/10000", PhotoLocation.dms(39.9))
        assertEquals("116/1,23/1,294960/10000", PhotoLocation.dms(116.39152667))
        assertEquals("33/1,30/1,0/10000", PhotoLocation.dms(-33.5))
        // 秒进位不会出现 60
        assertEquals("10/1,0/1,0/10000", PhotoLocation.dms(9.99999999999))
    }
}
