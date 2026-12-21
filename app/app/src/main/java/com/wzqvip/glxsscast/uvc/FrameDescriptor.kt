package com.wzqvip.glxsscast.uvc

/**
 * VS_FRAME_UNCOMPRESSED / VS_FRAME_MJPEG 描述符解析（纯函数，可跑 JVM 单测）。
 *
 * 标准布局：`[17] dwMaxVideoFrameBufferSize  [21] dwDefaultFrameInterval  [25] bFrameIntervalType  [26…] intervals`。
 *
 * GLXSS G25 的 1280×960 / 4128×3104 / 3264×2448 三档**少了 dwMaxVideoFrameBufferSize 这 4 字节**
 * （bLength = 22 + 4n，标准是 26 + 4n），后面的字段整体前移。按标准布局读会得到
 * 「interval = 256000001 → 0.04 fps」这种假值；实际是 30 / 10 / 10 fps，
 * 其中 3264×2448 就是原厂拍 800 万像素照片用的档位。
 */
object FrameDescriptor {
    fun parse(raw: ByteArray, i: Int, len: Int): UvcCamera.FrameDesc? {
        if (len < 22 || i + len > raw.size) return null
        fun u8(o: Int) = raw[i + o].toInt() and 0xff
        fun u16(o: Int) = u8(o) or (u8(o + 1) shl 8)
        fun u32(o: Int) = u8(o) or (u8(o + 1) shl 8) or (u8(o + 2) shl 16) or (u8(o + 3) shl 24)

        fun tail(n: Int) = 4 * (if (n == 0) 3 else n)  // 0 = 连续区间：min / max / step
        val standard = len >= 26 && len >= 26 + tail(u8(25))
        val short = !standard && len == 22 + tail(u8(21))
        val base = if (short) 17 else 21               // dwDefaultFrameInterval 的偏移
        if (base + 5 > len) return null
        val type = u8(base + 4)
        val intervals = ArrayList<Int>()
        // 连续区间只取 min / max，不取 step
        for (k in 0 until (if (type == 0) 2 else type)) {
            val o = base + 5 + 4 * k
            if (o + 4 <= len) intervals.add(u32(o))
        }
        return UvcCamera.FrameDesc(
            index = u8(3),
            width = u16(5),
            height = u16(7),
            maxFrameSize = if (short) 0 else u32(17),  // 0 = 固件没给，用分辨率估算
            defaultInterval = u32(base),
            intervals = intervals
        )
    }
}
