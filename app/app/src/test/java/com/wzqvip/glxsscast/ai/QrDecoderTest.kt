package com.wzqvip.glxsscast.ai

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 图由 OpenCV 编码器生成并加了透视、模糊、噪声；文件名 = 序号，期望内容在 qr/list.txt */
class QrDecoderTest {
    private fun load(f: File): Triple<ByteArray, Int, Int> {
        val b = f.readBytes() // PGM：P5\n宽 高\n255\n数据
        val (w, h) = String(b, 0, 20, Charsets.ISO_8859_1).split('\n')[1].split(' ').map { it.toInt() }
        return Triple(b.copyOfRange(b.size - w * h, b.size), w, h)
    }

    private fun run(dir: File): Pair<Int, List<String>> {
        val list = File(dir, "list.txt").readLines(Charsets.UTF_8).filter { it.isNotBlank() }
        return list.size to list.mapNotNull { l ->
            val (n, want) = l.split('\t', limit = 2)
            val (g, w, h) = load(File(dir, "$n.pgm"))
            val got = QrDecoder.decode(g, w, 0, 0, w, h)
            if (got == want) null else "$n: ${want.take(30)} -> $got"
        }
    }

    @Test fun decodesDistortedImages() {
        val (n, bad) = run(File(javaClass.getResource("/qr/list.txt")!!.toURI()).parentFile)
        assertTrue("$n 张里失败 ${bad.size}: $bad", n > 0 && bad.isEmpty())
    }

    /** 开发时用：QR_DIR 指向更大的一批图 */
    @Test fun optionalBigSet() {
        val d = System.getenv("QR_DIR") ?: return
        val t = System.nanoTime()
        val (n, bad) = run(File(d))
        File(d, "result.txt").writeText("$n 张 ${(System.nanoTime() - t) / 1000000 / n} ms/张，失败 ${bad.size}\n" + bad.joinToString("\n"))
    }

    @Test fun blankAndNoiseGiveNull() {
        assertNull(QrDecoder.decode(ByteArray(200 * 200) { 90 }, 200, 0, 0, 200, 200))
        val r = java.util.Random(1)
        assertNull(QrDecoder.decode(ByteArray(300 * 300) { r.nextInt().toByte() }, 300, 0, 0, 300, 300))
    }

    @Test fun reedSolomonFixesHalf() {
        val c = IntArray(30) // 全零是合法码字
        val e = c.copyOf().also { it[0] = 7; it[13] = 255; it[29] = 1; it[20] = 90; it[5] = 3 }
        assertTrue(QrDecoder.correct(e, 10))
        assertArrayEquals(c, e)
        assertEquals(false, QrDecoder.correct(c.copyOf().also { for (i in 0..8) it[i * 3] = i + 9 }, 10))
    }
}
