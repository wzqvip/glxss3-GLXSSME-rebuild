package com.wzqvip.glxsscast.uvc

/**
 * 按 USB 短包切帧（纯逻辑，可跑 JVM 单测）。
 *
 * 固件每帧 = 12 B UVC header + 定长净荷，**以短包结束**：原厂 libuvc 提交的 transfer 比一帧大
 * 22 B，每个 transfer 正好收到一帧。所以「读到的字节数 < 请求的字节数」就是帧边界。
 *
 * 换分辨率后固件还会继续吐约 1 s 旧档位的帧；它们的长度和新档位对不上，这里整帧丢掉。
 * 以前在字节流里找 header 再按新长度切，会把好几帧旧画面拼成一张「大图」。
 */
class FrameAssembler(
    val frameSize: Int,
    private val chunk: Int,
    private val headerOk: (ByteArray, Int, Int) -> Boolean
) {
    companion object {
        const val MAX_HDR = 12
    }

    val buf = ByteArray(frameSize + MAX_HDR + chunk)
    var hdrLen = 0; private set
    var dropped = 0L; private set
    var droppedBytes = 0L; private set
    /** 最近丢掉的那帧的总长度（诊断：能看出是哪个旧档位） */
    var lastDropLen = 0; private set

    private var len = 0
    /** 本帧已经超长，只数字节、等短包 */
    private var overflow = 0
    private var delivered = false

    /**
     * 喂一次 USB 读到的 [n] 字节（[src] 开头）。返回 true = [buf] 里有一整帧，
     * 净荷从 [hdrLen] 开始、长 [frameSize]，必须在下一次 feed 之前用完。
     */
    fun feed(src: ByteArray, n: Int): Boolean {
        if (delivered) {
            len = 0
            delivered = false
        }
        if (overflow > 0 || len + n > buf.size) {
            overflow += n + if (overflow == 0) len else 0
            len = 0
        } else {
            System.arraycopy(src, 0, buf, len, n)
            len += n
        }
        val end = n < chunk
        if (overflow == 0 && len > 0) {
            val h = buf[0].toInt() and 0xff
            // 帧长刚好是 chunk 整数倍时没有短包，靠长度相等交帧；正常情况也在这里命中
            if (len == h + frameSize && headerOk(buf, 0, h)) {
                hdrLen = h
                delivered = true
                return true
            }
        }
        if (end) {
            val total = if (overflow > 0) overflow else len
            if (total > 0) {
                dropped++
                droppedBytes += total
                lastDropLen = total
            }
            len = 0
            overflow = 0
        }
        return false
    }
}
