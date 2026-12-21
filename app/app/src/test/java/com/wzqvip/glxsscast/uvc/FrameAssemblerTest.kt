package com.wzqvip.glxsscast.uvc

import org.junit.Assert.assertEquals
import org.junit.Test

class FrameAssemblerTest {
    private val chunk = 64

    private fun frame(size: Int, v: Int) = ByteArray(12 + size) { if (it == 0) 12 else v.toByte() }

    /** 按 chunk 拆成 USB 读，返回交出的帧的首字节 */
    private fun run(a: FrameAssembler, vararg frames: ByteArray): List<Int> {
        val out = ArrayList<Int>()
        for (f in frames) {
            var o = 0
            while (o < f.size) {
                val n = minOf(chunk, f.size - o)
                if (a.feed(f.copyOfRange(o, o + n), n)) out += a.buf[a.hdrLen].toInt()
                o += n
            }
        }
        return out
    }

    private fun asm(size: Int) = FrameAssembler(size, chunk) { _, _, h -> h == 12 }

    @Test
    fun wholeFrames() = assertEquals(listOf(1, 2, 3), run(asm(300), frame(300, 1), frame(300, 2), frame(300, 3)))

    /** 换到更大的档位：旧的小帧一帧都不能拼进来 */
    @Test
    fun staleSmallFramesDropped() {
        val a = asm(1000)
        assertEquals(listOf(9), run(a, frame(300, 1), frame(300, 2), frame(300, 3), frame(300, 4), frame(1000, 9)))
        assertEquals(4L, a.dropped)
        assertEquals(312, a.lastDropLen)
    }

    /** 换到更小的档位：旧的大帧整帧丢掉 */
    @Test
    fun staleLargeFramesDropped() {
        val a = asm(300)
        assertEquals(listOf(5, 6), run(a, frame(1000, 1), frame(1000, 2), frame(300, 5), frame(300, 6)))
        assertEquals(1012, a.lastDropLen)
    }

    /** 从半帧开始读 */
    @Test
    fun startsMidFrame() {
        val half = frame(300, 1).copyOfRange(130, 312)
        assertEquals(listOf(2), run(asm(300), half, frame(300, 2)))
    }

    /** 帧长是 chunk 整数倍，没有短包 */
    @Test
    fun exactMultipleOfChunk() {
        val size = chunk * 4 - 12
        assertEquals(listOf(1, 2), run(asm(size), frame(size, 1), frame(size, 2)))
    }
}
