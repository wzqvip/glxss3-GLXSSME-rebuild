package com.wzqvip.glxsscast.ai

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.wzqvip.glxsscast.diag.G26Probe
import com.wzqvip.glxsscast.usb.UsbLink
import com.wzqvip.glxsscast.uvc.AsyncBulkIn
import com.wzqvip.glxsscast.uvc.FrameAssembler
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * G26 固件的通用推理服务（协议见 docs/npu-research.md §4.2 / §4.3）。
 *
 * 只发 AI 命令 0x0A 和屏幕命令 0x0E / 0x0F / 0x10 / 0x21；写序列号的 0x06 / 0x16、
 * 写屏幕校准的 0x18 在这里没有入口。
 */
class G26Ai private constructor(
    private val conn: UsbDeviceConnection,
    private val itf: UsbInterface,
    private val out: UsbEndpoint,
    private val inp: UsbEndpoint,
    private val video: List<UsbInterface>,
) : AutoCloseable {

    class Packet(val cmd: Int, val data: ByteArray)

    val packets = LinkedBlockingQueue<Packet>(64)
    @Volatile private var closed = false

    private val reader = Thread({
        val buf = ByteArray(16384)
        val parser = Parser { packets.offer(it) }
        while (!closed) {
            val n = conn.bulkTransfer(inp, buf, buf.size, 200)
            if (n > 0) parser.feed(buf, n)
        }
    }, "G26AiRead").apply { isDaemon = true; start() }

    /** 发一条 AI 命令；返回发出的字节数，不等于总长即失败 */
    fun send(service: Int, sub: Int, body: ByteArray = ByteArray(0)): Boolean {
        val d = ByteArray(2 + body.size)
        d[0] = service.toByte()
        d[1] = sub.toByte()
        body.copyInto(d, 2)
        return write(CMD_AI, d)
    }

    @Synchronized
    private fun write(cmd: Int, d: ByteArray): Boolean {
        val p = G26Probe.packet(cmd, d)
        var o = 0
        while (o < p.size && !closed) {
            val n = conn.bulkTransfer(out, p, o, minOf(CHUNK, p.size - o), 2000)
            if (n <= 0) return false
            o += n
        }
        return o == p.size
    }

    /** 等子命令 [sub] 的回包，其他包丢弃 */
    fun await(service: Int, sub: Int, ms: Long): ByteArray? {
        val end = System.currentTimeMillis() + ms
        while (true) {
            val left = end - System.currentTimeMillis()
            if (left <= 0) return null
            val p = packets.poll(left, TimeUnit.MILLISECONDS) ?: return null
            if (p.cmd == CMD_AI && p.data.size >= 2 &&
                p.data[0] == service.toByte() && p.data[1] == sub.toByte()
            ) return p.data
        }
    }

    // ---- 屏幕（docs/npu-research.md §4.7） ----

    /** 屏幕状态 12 字节：0 开关，1 自动亮度，2 亮度，3 显示模式 */
    fun screenState(): ByteArray? = screenCmd(CMD_SCREEN_STATE, ByteArray(15))

    /** 0x0E 和 0x10 都会回一个状态包（命令号都是 0x10） */
    private fun screenCmd(cmd: Int, d: ByteArray, ms: Long = 1500): ByteArray? {
        if (!write(cmd, d)) return null
        val end = System.currentTimeMillis() + ms
        while (true) {
            val left = end - System.currentTimeMillis()
            if (left <= 0) return null
            val p = packets.poll(left, TimeUnit.MILLISECONDS) ?: return null
            if (p.cmd == CMD_SCREEN_STATE && p.data.size >= 4) return p.data
        }
    }

    /**
     * 开关屏幕。打开时固件会自动把摄像头画面直接送上屏幕。
     * [overlay] = 主机画面里 Y=1、U=V=128 的像素透明，露出下面的摄像头画面。
     */
    fun screen(on: Boolean, overlay: Boolean = true): Boolean {
        val d = (screenState() ?: return false).copyOf(15)
        d[0] = if (on) 1 else 0
        val r = screenCmd(CMD_SCREEN, d) ?: return false
        if (r[0] != d[0]) return false
        if (!on) return true
        // 开屏过程会把模式重设为 1，所以模式要在开屏之后单独再设
        d[3] = if (overlay) 1 else 0
        return screenCmd(CMD_SCREEN, d)?.get(3) == d[3]
    }

    /** 摄像头画面是否直接显示在屏幕上；关掉时固件会清屏 */
    fun screenCamera(on: Boolean): Boolean = write(CMD_SCREEN_CAMERA, ByteArray(9).also { it[0] = if (on) 1 else 0 })

    /** 送一帧 640×400 I420 到主机图层 */
    fun screenFrame(yuv: ByteArray): Boolean {
        require(yuv.size == SCREEN_BYTES)
        val b = ByteBuffer.allocate(12 + yuv.size).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(3).putInt(SCREEN_W).putInt(SCREEN_H).put(yuv)
        return write(CMD_SCREEN_FRAME, b.array())
    }

    private var videoThread: Thread? = null
    /** 视频口丢掉的数据量，排查用 */
    @Volatile var videoDropped = ""; private set

    /**
     * 打开 G26 的视频流（标准 UVC，类号伪装成 6）：1280×720 I420。摄像头只在有视频流时工作，
     * 所以用眼镜摄像头推理前也要先开。[onFrame] 的缓冲区只在回调里有效。
     */
    fun startVideo(onFrame: (ByteArray, Int) -> Unit): Boolean {
        val vs = video.firstOrNull { it.id == 1 } ?: return false
        val ep = vs.getEndpoint(0)
        if (!video.all { conn.claimInterface(it, true) }) return false
        val p = ByteArray(34)
        fun ctl(type: Int, req: Int, sel: Int) = conn.controlTransfer(type, req, sel shl 8, vs.id, p, 26, 1000)
        if (ctl(0xA1, 0x81, 1) < 26) p.fill(0)
        ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN).putShort(0, 1).put(2, 1).put(3, 1).putInt(4, 333333)
        if (ctl(0x21, 0x01, 1) < 0 || ctl(0xA1, 0x81, 1) < 26 || ctl(0x21, 0x01, 2) < 0) return false
        videoThread = Thread({
            val rd = AsyncBulkIn(conn, ep, 8, VIDEO_CHUNK)
            val asm = FrameAssembler(FRAME_BYTES, VIDEO_CHUNK) { d, o, h -> h in 2..12 && d[o + 1].toInt() and 0x40 == 0 }
            val buf = ByteArray(VIDEO_CHUNK)
            try {
                while (!closed && rd.ok) {
                    val n = rd.read(buf, 500)
                    if (n > 0 && asm.feed(buf, n)) onFrame(asm.buf, asm.hdrLen)
                    videoDropped = "${asm.dropped} 帧 / ${asm.droppedBytes} B，最近 ${asm.lastDropLen} B"
                }
            } finally {
                rd.close()
            }
        }, "G26Video").apply { isDaemon = true; start() }
        return true
    }

    override fun close() {
        closed = true
        videoThread?.let {
            it.join(1500)
            video.forEach { v -> conn.releaseInterface(v) }
        }
        reader.join(1000)
        conn.releaseInterface(itf)
        conn.close()
    }

    /** 包头 12 字节 + 数据；丢字节时重新找包头 */
    class Parser(private val sink: (Packet) -> Unit) {
        private var buf = ByteArray(1 shl 16)
        private var len = 0

        fun feed(src: ByteArray, n: Int) {
            if (len + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + n))
            System.arraycopy(src, 0, buf, len, n)
            len += n
            var o = 0
            while (len - o >= 12) {
                val size = ByteBuffer.wrap(buf, o + 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
                if (buf[o].toInt() != 0x0D || buf[o + 1].toInt() != 0x0A || buf[o + 2].toInt() != 0x0C ||
                    size !in 0..MAX_PACKET
                ) { o++; continue }
                if (len - o - 12 < size) break
                sink(Packet(buf[o + 3].toInt() and 0xFF, buf.copyOfRange(o + 12, o + 12 + size)))
                o += 12 + size
            }
            System.arraycopy(buf, o, buf, 0, len - o)
            len -= o
        }
    }

    /** 推理输出：4 个维度 + fp16 数据 */
    class Tensor(val dims: IntArray, val data: FloatArray)

    companion object {
        const val CMD_AI = 0x0A
        private const val CMD_SCREEN = 0x0E
        private const val CMD_SCREEN_FRAME = 0x0F
        private const val CMD_SCREEN_STATE = 0x10
        private const val CMD_SCREEN_CAMERA = 0x21
        const val SCREEN_W = 640
        const val SCREEN_H = 400
        const val SCREEN_BYTES = SCREEN_W * SCREEN_H * 3 / 2
        const val LOAD = 1
        const val START = 2
        const val STOP = 3
        const val RESULT = 4
        const val FRAME = 5
        const val SRC_HOST = 1
        const val SRC_CAMERA = 2
        private const val CHUNK = 16384
        private const val VIDEO_CHUNK = 16384
        const val WIDTH = 1280
        const val HEIGHT = 720
        const val FRAME_BYTES = WIDTH * HEIGHT * 3 / 2
        private const val MAX_PACKET = 32 shl 20
        private const val PARAM_LEN = 0xB0

        fun open(ctx: Context): G26Ai? {
            val usb = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
            val dev = G26Probe.find(ctx) ?: return null
            if (!usb.hasPermission(dev)) {
                UsbLink.get(ctx).requestPermission(dev)
                return null
            }
            val itf = (0 until dev.interfaceCount).map(dev::getInterface).firstOrNull { it.id == 2 } ?: return null
            val eps = (0 until itf.endpointCount).map(itf::getEndpoint)
                .filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
            val o = eps.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT } ?: return null
            val i = eps.firstOrNull { it.direction == UsbConstants.USB_DIR_IN } ?: return null
            val c = usb.openDevice(dev) ?: return null
            if (!c.claimInterface(itf, true)) { c.close(); return null }
            return G26Ai(c, itf, o, i, (0 until dev.interfaceCount).map(dev::getInterface).filter { it.id <= 1 })
        }

        /** Laffe 文件（u16 JSON 长度 + JSON + 模型）→ 上传数据；[src] / [preprocess] / [size]（模型输入宽高）不为空时覆盖配置 */
        fun loadBody(file: ByteArray, src: Int? = null, preprocess: Int? = null, keepFrame: Boolean = false, size: Pair<Int, Int>? = null): ByteArray {
            val n = (file[0].toInt() and 0xFF) or ((file[1].toInt() and 0xFF) shl 8)
            val j = JSONObject(String(file, 2, n, Charsets.UTF_8))
            val net = j.getJSONObject("netConfigData")
            val pre = j.getJSONObject("preprocessPara")
            val i = pre.getJSONObject("inputFormatData")
            val o = pre.getJSONObject("outputFormatData")
            val mean = pre.getJSONObject("rgbMean")
            val p = params(
                src ?: net.getInt("frame_src"), preprocess ?: net.getInt("preprocess"),
                net.getInt("shave_count"), net.getInt("cache_memory_size"), net.getInt("scratch_memory_size"),
                intArrayOf(i.getInt("width"), i.getInt("height"), i.getInt("format")),
                intArrayOf(size?.first ?: o.getInt("width"), size?.second ?: o.getInt("height"), o.getInt("format")),
                floatArrayOf(
                    mean.getDouble("alpaR").toFloat(), mean.getDouble("alpaG").toFloat(),
                    mean.getDouble("alpaB").toFloat(), pre.getDouble("stdValue").toFloat()
                ),
                keepFrame
            )
            return p + file.copyOfRange(2 + n, file.size)
        }

        internal fun params(
            src: Int, preprocess: Int, shaves: Int, cache: Int, scratch: Int,
            input: IntArray, output: IntArray, norm: FloatArray, keepFrame: Boolean = false
        ): ByteArray {
            val b = ByteBuffer.allocate(2 + PARAM_LEN).order(ByteOrder.LITTLE_ENDIAN)
            b.putShort(PARAM_LEN.toShort())
            b.put(1).put(src.toByte()).put(preprocess.toByte())
            b.put(shaves.toByte()).put(cache.toByte()).put(scratch.toByte()).put(if (keepFrame) 1 else 0)
            for (f in arrayOf(input, output)) b.putShort(f[0].toShort()).putShort(f[1].toShort()).putInt(f[2])
            norm.forEach { b.putFloat(it) }
            return b.array()
        }

        /** 640×400 ARGB → I420（全范围），只转换 [from] 到 [to] 行（偶数）。完全透明的像素变成屏幕的透明色 */
        fun screenYuv(px: IntArray, out: ByteArray, from: Int = 0, to: Int = SCREEN_H) {
            val n = SCREEN_W * SCREEN_H
            for (i in from * SCREEN_W until to * SCREEN_W) {
                val c = px[i]
                out[i] = if (c ushr 24 == 0) 1 else
                    ((77 * (c shr 16 and 255) + 150 * (c shr 8 and 255) + 29 * (c and 255)) shr 8).coerceAtLeast(3).toByte()
            }
            var o = n + from / 2 * (SCREEN_W / 2)
            for (y in from until to step 2) for (x in 0 until SCREEN_W step 2) {
                var r = 0; var g = 0; var b = 0; var k = 0
                for (j in 0..1) for (i in 0..1) {
                    val c = px[(y + j) * SCREEN_W + x + i]
                    if (c ushr 24 != 0) { r += c shr 16 and 255; g += c shr 8 and 255; b += c and 255; k++ }
                }
                if (k == 0) { out[o] = -128; out[o + n / 4] = -128 } else {
                    r /= k; g /= k; b /= k
                    out[o] = (((-43 * r - 85 * g + 128 * b) shr 8) + 128).coerceIn(0, 255).toByte()
                    out[o + n / 4] = (((128 * r - 107 * g - 21 * b) shr 8) + 128).coerceIn(0, 255).toByte()
                }
                o++
            }
        }

        /** 0–255 → (v−127.5)/127.5 的 fp16 */
        private val norm by lazy { ShortArray(256) { toHalf((it - 127.5f) / 127.5f).toShort() } }

        /** 1280×720 I420 正中 640×360 → [ow]×[oh]，BGR 交错、fp16，作为主机送图的输入 */
        fun centerInput(f: ByteArray, ow: Int, oh: Int): ByteArray {
            val out = ByteArray(ow * oh * 6)
            val w = WIDTH / 2; val h = HEIGHT / 2
            val ys = WIDTH * HEIGHT
            // 每个输出点取 2×2 个亮度平均；预先算好列号
            val xs = IntArray(ow) { w / 2 + (it * w + w / 2) / ow }
            val lut = norm
            var o = 0
            for (y in 0 until oh) {
                val row = h / 2 + minOf((y * h + h / 2) / oh, h - 2)
                val a = row * WIDTH
                val d = a + WIDTH
                val cr = ys + (row / 2) * w
                for (k in 0 until ow) {
                    val x = xs[k]
                    val l = ((f[a + x].toInt() and 255) + (f[a + x + 1].toInt() and 255) +
                        (f[d + x].toInt() and 255) + (f[d + x + 1].toInt() and 255) + 2) shr 2
                    val u = (f[cr + x / 2].toInt() and 255) - 128
                    val v = (f[cr + ys / 4 + x / 2].toInt() and 255) - 128
                    val bl = l + (u * 454 shr 8); val gr = l - (u * 88 + v * 183 shr 8); val re = l + (v * 359 shr 8)
                    val p = lut[if (bl < 0) 0 else if (bl > 255) 255 else bl].toInt()
                    val q = lut[if (gr < 0) 0 else if (gr > 255) 255 else gr].toInt()
                    val r = lut[if (re < 0) 0 else if (re > 255) 255 else re].toInt()
                    out[o] = p.toByte(); out[o + 1] = (p shr 8).toByte()
                    out[o + 2] = q.toByte(); out[o + 3] = (q shr 8).toByte()
                    out[o + 4] = r.toByte(); out[o + 5] = (r shr 8).toByte()
                    o += 6
                }
            }
            return out
        }

        fun tensors(result: ByteArray, from: Int = 2): List<Tensor> {
            val b = ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN)
            b.position(from)
            val r = ArrayList<Tensor>()
            while (b.remaining() >= 16) {
                val d = IntArray(4) { b.int }
                val n = d.fold(1L) { a, v -> a * v }
                if (d.any { it < 0 } || n * 2 > b.remaining()) break
                r += Tensor(d, FloatArray(n.toInt()) { half(b.short.toInt() and 0xFFFF) })
            }
            return r
        }

        /** float → fp16（就近取整，超范围截到最大值，过小归零） */
        fun toHalf(v: Float): Int {
            val b = java.lang.Float.floatToIntBits(v.coerceIn(-65504f, 65504f))
            val s = (b ushr 16) and 0x8000
            val m = (b and 0x7FFFFFFF) + 0x1000
            return if (m < 0x38800000) s else s or ((m - 0x38000000) ushr 13)
        }

        internal fun half(h: Int): Float {
            val e = (h shr 10) and 31
            val m = h and 1023
            val v = when (e) {
                0 -> m / 16777216f
                31 -> if (m == 0) Float.POSITIVE_INFINITY else Float.NaN
                else -> java.lang.Float.intBitsToFloat(((e + 112) shl 23) or (m shl 13))
            }
            return if (h and 0x8000 != 0) -v else v
        }
    }
}
