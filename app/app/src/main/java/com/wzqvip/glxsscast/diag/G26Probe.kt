package com.wzqvip.glxsscast.diag

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.wzqvip.glxsscast.usb.UsbLink
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * G26 固件试启动（仅调试命令用，协议见 docs/npu-research.md §4.2）。
 *
 * 命令：2 = 读版本，1 = 重启回引导模式，0x0A = AI。
 * **不要发 6 / 0x16**：那是写序列号 / 工厂号，会写 EEPROM。
 */
object G26Probe {
    const val PID = 0x0041
    private const val CMD_REBOOT = 1
    private const val CMD_VERSION = 2

    /** 下一次进引导模式时改灌这个镜像；只生效一次，之后照常灌 G25 */
    @Volatile private var armed: File? = null

    fun arm(ctx: Context, name: String, reset: Boolean = true): String {
        val f = File(ctx.filesDir, name)
        if (!f.isFile) return "找不到 ${f.path}"
        armed = f
        if (!reset) return "已准备 ${f.name}"
        return "已准备 ${f.name}（${f.length()} B），" + ExpHarness.systemReset(ctx)
    }

    @Synchronized
    fun take(): File? = armed.also { armed = null }

    fun find(ctx: Context): UsbDevice? =
        (ctx.getSystemService(Context.USB_SERVICE) as UsbManager).deviceList.values
            .firstOrNull { it.vendorId == UsbLink.VID && it.productId == PID }

    fun version(ctx: Context): String = exchange(ctx, CMD_VERSION, ByteArray(260), true)

    fun reboot(ctx: Context): String = exchange(ctx, CMD_REBOOT, ByteArray(4), false)

    /**
     * 上传 [model]（files/ 下），启动，可选送 [frame]，把前 [count] 个结果原样写到 files/ai_N.bin。
     */
    fun infer(ctx: Context, model: String, frame: String?, src: Int?, pre: Int?, keep: Boolean, count: Int, video: Boolean, screen: Boolean, shaves: Int?, log: (String) -> Unit) {
        val ai = com.wzqvip.glxsscast.ai.G26Ai.open(ctx) ?: return log("打不开 G26（或等待授权）")
        val id = 1
        fun hex(d: ByteArray?) = d?.take(24)?.joinToString("") { "%02x".format(it) } ?: "超时"
        ai.use {
            if (screen) log("开屏 ok=${ai.screen(true)}")
            if (src == 2 || video) {
                val c = java.util.concurrent.atomic.AtomicInteger()
                val ok = ai.startVideo { d, o ->
                    if (c.incrementAndGet() == 30) File(ctx.filesDir, "ai_frame.yuv").writeBytes(d.copyOfRange(o, o + com.wzqvip.glxsscast.ai.G26Ai.FRAME_BYTES))
                }
                Thread.sleep(3000)
                log("视频 ok=$ok 3 秒 ${c.get()} 帧，丢 ${ai.videoDropped}")
            }
            val body = com.wzqvip.glxsscast.ai.G26Ai.loadBody(File(ctx.filesDir, model).readBytes(), src, pre, keep)
            if (shaves != null) body[2 + 3] = shaves.toByte()
            var t = System.nanoTime()
            fun ms() = ((System.nanoTime() - t) / 1000000).also { t = System.nanoTime() }
            log("上传 ${body.size} B ok=${ai.send(id, com.wzqvip.glxsscast.ai.G26Ai.LOAD, body)} ${ms()} ms")
            log("上传回包 ${hex(ai.await(id, com.wzqvip.glxsscast.ai.G26Ai.LOAD, 8000))} ${ms()} ms")
            log("启动 ok=${ai.send(id, com.wzqvip.glxsscast.ai.G26Ai.START)}")
            log("启动回包 ${hex(ai.await(id, com.wzqvip.glxsscast.ai.G26Ai.START, 4000))} ${ms()} ms")
            val fr = frame?.let { File(ctx.filesDir, it).readBytes() }
            for (k in 0 until count) {
                if (fr != null) log("送图 ${fr.size} B ok=${ai.send(id, com.wzqvip.glxsscast.ai.G26Ai.FRAME, fr)} ${ms()} ms")
                val r = ai.await(id, com.wzqvip.glxsscast.ai.G26Ai.RESULT, 6000)
                log("结果 $k ${r?.size} B ${hex(r)} ${ms()} ms")
                if (r == null) break
                if (screen) log("屏幕图 ok=${ai.screenFrame(ByteArray(com.wzqvip.glxsscast.ai.G26Ai.SCREEN_BYTES) { -128 })} ${ms()} ms")
                if (k < 3) File(ctx.filesDir, "ai_$k.bin").writeBytes(r)
            }
            log("停止 ok=${ai.send(id, com.wzqvip.glxsscast.ai.G26Ai.STOP)} ${hex(ai.await(id, com.wzqvip.glxsscast.ai.G26Ai.STOP, 3000))}")
        }
    }

    /** 屏幕测试：开屏 → 叠加测试图 [sec] 秒 → 关屏。[camera] 决定底下是否有摄像头画面 */
    fun screen(ctx: Context, overlay: Boolean, camera: Boolean, sec: Int, log: (String) -> Unit) {
        val ai = com.wzqvip.glxsscast.ai.G26Ai.open(ctx) ?: return log("打不开 G26（或等待授权）")
        fun st() = ai.screenState()?.joinToString("") { "%02x".format(it) } ?: "超时"
        ai.use {
            log("屏幕状态 ${st()}")
            log("开屏 ok=${ai.screen(true, overlay)}")
            Thread.sleep(500)
            if (!camera) log("关闭直显 ok=${ai.screenCamera(false)}")
            log("屏幕状态 ${st()}")
            val px = IntArray(640 * 400)
            val yuv = ByteArray(com.wzqvip.glxsscast.ai.G26Ai.SCREEN_BYTES)
            val end = System.currentTimeMillis() + sec * 1000L
            val t = System.nanoTime()
            var n = 0
            var bad = 0
            while (System.currentTimeMillis() < end) {
                px.fill(0)
                val c = intArrayOf(-0x10000, -0xff0100, -0xffff01, -1)
                for (y in 0 until 400) for (x in 0 until 640) {
                    if (x < 6 || x >= 634 || y < 6 || y >= 394) px[y * 640 + x] = -0xff0100
                    if (y in 180 until 220 && (x + 640 - n * 8 % 640) % 640 < 160) px[y * 640 + x] = c[(x + 640 - n * 8 % 640) % 640 / 40]
                }
                com.wzqvip.glxsscast.ai.G26Ai.screenYuv(px, yuv)
                if (!ai.screenFrame(yuv)) bad++
                n++
            }
            log("$n 帧，失败 $bad，每帧 ${(System.nanoTime() - t) / 1000000 / n.coerceAtLeast(1)} ms")
            log("屏幕状态 ${st()}")
            log("关屏 ok=${ai.screen(false)}，状态 ${st()}")
        }
    }

    internal fun packet(cmd: Int, data: ByteArray): ByteArray {
        val crc = crc16(data, maxOf(0, data.size - 1024))
        return ByteBuffer.allocate(12 + data.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(0x0D).put(0x0A).put(0x0C).put(cmd.toByte())
            .putShort(0).putShort(crc.toShort()).putInt(data.size).put(data).array()
    }

    internal fun crc16(d: ByteArray, from: Int = 0): Int {
        var c = 0
        for (i in from until d.size) {
            c = c xor ((d[i].toInt() and 0xFF) shl 8)
            repeat(8) { c = if (c and 0x8000 != 0) (c shl 1) xor 0x1021 else c shl 1 }
            c = c and 0xFFFF
        }
        return c
    }

    private fun exchange(ctx: Context, cmd: Int, data: ByteArray, reply: Boolean): String {
        val usb = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        val dev = find(ctx) ?: return "没有 2E09:0041"
        if (!usb.hasPermission(dev)) {
            UsbLink.get(ctx).requestPermission(dev)
            return "正在请求 USB 权限，同意后重试"
        }
        val sb = StringBuilder("${dev.productName} / ${dev.manufacturerName} v${dev.version}\n")
        var itf: UsbInterface? = null
        var out: UsbEndpoint? = null
        var inp: UsbEndpoint? = null
        for (i in 0 until dev.interfaceCount) {
            val f = dev.getInterface(i)
            sb.append("if${f.id} alt${f.alternateSetting} class=${f.interfaceClass}/${f.interfaceSubclass}")
            var o: UsbEndpoint? = null
            var n: UsbEndpoint? = null
            for (e in 0 until f.endpointCount) {
                val ep = f.getEndpoint(e)
                sb.append(" ep%02x/t%d/%d".format(ep.address, ep.type, ep.maxPacketSize))
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == UsbConstants.USB_DIR_OUT) o = ep else n = ep
            }
            sb.append('\n')
            if (f.id == 2 && o != null && n != null) { itf = f; out = o; inp = n }
        }
        if (itf == null) return sb.append("接口 2 没有成对的 bulk 端点，不发命令").toString()
        val c = usb.openDevice(dev) ?: return sb.append("打不开设备").toString()
        try {
            if (!c.claimInterface(itf, true)) return sb.append("claim 失败").toString()
            val p = packet(cmd, data)
            sb.append("发送命令 $cmd -> ${c.bulkTransfer(out, p, p.size, 1000)}/${p.size}\n")
            if (reply) {
                val b = ByteArray(4096)
                for (k in 0 until 4) {
                    val r = c.bulkTransfer(inp, b, b.size, 700)
                    if (r <= 0) { sb.append("收 $r\n"); break }
                    sb.append("收 $r: ").append(b.take(minOf(r, 300)).joinToString("") { "%02x".format(it) })
                        .append("\n文本: ").append(String(b, 0, r, Charsets.ISO_8859_1).replace(Regex("[^ -~]+"), "·")).append('\n')
                }
            }
            return sb.toString()
        } finally {
            c.releaseInterface(itf)
            c.close()
        }
    }
}
