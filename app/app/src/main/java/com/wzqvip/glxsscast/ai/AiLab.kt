package com.wzqvip.glxsscast.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.wzqvip.glxsscast.diag.ExpHarness
import com.wzqvip.glxsscast.diag.G26Probe
import com.wzqvip.glxsscast.diag.Oplog
import com.wzqvip.glxsscast.usb.UsbLink
import com.wzqvip.glxsscast.uvc.UvcCamera
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 高级页的「扫码和 AI 实验」：
 * - 扫码：普通固件，手机解码；
 * - AI 固件：临时换成 G26，识别在眼镜里做。退出时眼镜重启，App 照常灌回普通固件。
 */
object AiLab {
    const val FW = "g26.img"
    const val QR_MODEL = "qr.bin"
    private const val DIGIT_MODEL = "digits.mcvm.bin"
    /** chuanqi305/MobileNet-SSD，由 tools/ssd_convert.py 转换 */
    private const val OBJECT_MODEL = "mobilenet_ssd.mcvm.bin"
    private const val SERVICE = 1
    /** 数字识别取画面中央这么大一块 */
    private const val CROP = 200
    private const val DIGIT_SIZE = 48
    const val MODE_QR = 0
    const val MODE_DIGIT = 1
    const val MODE_OBJECT = 2
    /** 摄像头画面（固件直显）+ 框 / 只有框 / 关屏 */
    const val SCREEN_CAMERA = 0
    const val SCREEN_BOXES = 1
    const val SCREEN_OFF = 2

    var status by mutableStateOf("")
        private set
    /** 正在扫码（普通固件） */
    var scanning by mutableStateOf(false)
        private set
    /** AI 固件会话在运行（含启动过程） */
    var aiOn by mutableStateOf(false)
        private set
    var mode by mutableStateOf(MODE_QR)
    /** AI 固件下眼镜屏幕显示什么 */
    var screen by mutableStateOf(SCREEN_CAMERA)
    var info by mutableStateOf("")
        private set
    var preview by mutableStateOf<Bitmap?>(null, androidx.compose.runtime.neverEqualPolicy())
        private set
    val results = mutableStateListOf<String>()

    private val ui = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var stop = false
    private var worker: Thread? = null

    private fun post(block: () -> Unit) = ui.post(block)
    private fun say(s: String) {
        Oplog.log("AI", s)
        post { status = s }
    }

    private fun found(text: String) {
        post {
            if (results.firstOrNull() != text) {
                Oplog.logf("AI", "扫到二维码 %d 字", text.length)
                results.remove(text)
                results.add(0, text)
                if (results.size > 10) results.removeAt(results.size - 1)
            }
        }
    }

    /** 可以直接点开的只有网页链接 */
    fun link(text: String): String? = text.trim().takeIf { Regex("https?://\\S+", RegexOption.IGNORE_CASE).matches(it) }

    private fun launch(name: String, block: () -> Unit) {
        stop = false
        worker = Thread({
            try {
                block()
            } catch (t: Throwable) {
                Oplog.logf("AI", "%s 异常 %s: %s", name, t.javaClass.simpleName, t.message)
                say("出错：${t.message ?: t.javaClass.simpleName}")
            } finally {
                post { scanning = false; aiOn = false; preview = null; info = "" }
            }
        }, name).apply { isDaemon = true; start() }
    }

    // ---- 普通固件扫码 ----

    /** [camera] 每次取当前摄像头：打开需要时间，期间返回 null */
    fun startScan(camera: () -> UvcCamera?) {
        if (scanning || aiOn || worker?.isAlive == true) return
        scanning = true
        launch("AiScan") {
            say("正在打开摄像头…")
            val began = System.currentTimeMillis()
            var seen = false
            while (!stop) {
                val f = camera()?.lumaCopy()
                if (f == null) {
                    if (!seen && System.currentTimeMillis() - began > 20_000) { say("摄像头没有画面"); break }
                    Thread.sleep(200)
                    continue
                }
                if (!seen) { seen = true; say("对准二维码") }
                val t = System.nanoTime()
                val text = QrDecoder.decode(f.data, f.width, 0, 0, f.width, f.height)
                val ms = (System.nanoTime() - t) / 1_000_000
                post { info = "${f.width}×${f.height}，解码 $ms ms" }
                if (text != null) { found(text); say("已扫到，可以继续扫") }
                Thread.sleep(150)
            }
            if (stop) say("扫码已停止")
        }
    }

    fun stopAll() {
        stop = true
    }

    // ---- AI 固件 ----

    fun missing(ctx: Context): List<String> = listOf(FW, QR_MODEL).filter { !File(ctx.filesDir, it).isFile }

    /** 眼镜正跑着 AI 固件，但不归当前会话管（例如 App 被杀过） */
    fun leftover(ctx: Context) = !aiOn && G26Probe.find(ctx) != null

    fun restoreNormal(ctx: Context) {
        val app = ctx.applicationContext
        stop = false
        Thread({
            if (waitG26(app, null) == null) say("没有得到 USB 权限；也可以重新插拔眼镜来恢复")
            else {
                G26Probe.reboot(app)
                say("眼镜正在重启，会自动载入普通固件")
            }
        }, "AiRestore").start()
    }

    fun startAi(ctx: Context) {
        if (scanning || aiOn || worker?.isAlive == true) return
        val app = ctx.applicationContext
        aiOn = true
        launch("AiG26") { session(app) }
    }

    private fun session(app: Context) {
        say("正在启动 AI 固件…")
        // 每次都重新启动：同一次开机里反复换模型，出现过一次内存被写坏
        val old = G26Probe.find(app)
        if (old != null) {
            G26Probe.arm(app, FW, reset = false)
            G26Probe.reboot(app)
        } else {
            Oplog.log("AI", G26Probe.arm(app, FW))
        }
        val dev = waitG26(app, old?.deviceName)
        G26Probe.take()
        if (dev == null) {
            if (!stop) say(if (G26Probe.find(app) == null) "AI 固件没有启动，请重新插拔眼镜" else "没有得到 USB 权限")
            return
        }
        try {
            G26Ai.open(app)?.use { run(app, it) } ?: say("打不开 AI 固件")
        } finally {
            Oplog.log("AI", "退出 AI 固件")
            G26Probe.reboot(app)
            if (stop) say("眼镜正在重启，会自动载入普通固件")
        }
    }

    /** 等 G26 出现（跳过 [skip] 这个旧设备）并拿到 USB 权限；60 秒内没等到或被停止时返回 null */
    private fun waitG26(app: Context, skip: String?): android.hardware.usb.UsbDevice? {
        val usb = app.getSystemService(Context.USB_SERVICE) as android.hardware.usb.UsbManager
        val end = System.currentTimeMillis() + 60_000
        var askedAt = 0L
        var asks = 0
        while (!stop && System.currentTimeMillis() < end) {
            val dev = G26Probe.find(app)?.takeIf { it.deviceName != skip }
            if (dev != null && usb.hasPermission(dev)) return dev
            // 系统的「选择应用」弹窗可能盖住或顶掉授权框，隔几秒再请求
            if (dev != null && asks < 3 && System.currentTimeMillis() - askedAt > 10_000) {
                asks++
                askedAt = System.currentTimeMillis()
                say("请在弹窗里点「确定」，允许访问 G26")
                UsbLink.get(app).requestPermission(dev)
            }
            Thread.sleep(200)
        }
        return null
    }

    private fun run(app: Context, ai: G26Ai) {
        val lock = Object()
        val latest = ByteArray(G26Ai.FRAME_BYTES)
        var seq = 0
        if (!ai.startVideo { d, o -> synchronized(lock) { System.arraycopy(d, o, latest, 0, latest.size); seq++; lock.notifyAll() } }) {
            say("摄像头打不开"); return
        }
        synchronized(lock) { if (seq == 0) lock.wait(5000) }
        if (seq == 0) { say("摄像头没有画面"); return }
        val frame = ByteArray(G26Ai.FRAME_BYTES)
        val glass = Glass(ai)
        try { loop(app, ai, lock, latest, frame, glass) } finally { glass.off() }
    }

    /** 眼镜屏幕：只在设置或内容变化时才发命令 */
    private class Glass(private val ai: G26Ai) {
        private var shown = SCREEN_OFF
        private var last: List<Pair<RectF, String>>? = null
        private val bmp = Bitmap.createBitmap(G26Ai.SCREEN_W, G26Ai.SCREEN_H, Bitmap.Config.ARGB_8888)
        private val px = IntArray(G26Ai.SCREEN_W * G26Ai.SCREEN_H)
        private val yuv = ByteArray(G26Ai.SCREEN_BYTES)

        fun update(want: Int, boxes: List<Pair<RectF, String>>) {
            if (want != shown) {
                val ok = if (want == SCREEN_OFF) ai.screen(false) else {
                    (shown != SCREEN_OFF || ai.screen(true)) && ai.screenCamera(want == SCREEN_CAMERA)
                }
                Oplog.logf("AI", "眼镜屏幕 %d -> %d %s", shown, want, if (ok) "成功" else "失败")
                shown = want
                last = null
            }
            if (want == SCREEN_OFF || boxes == last) return
            last = boxes
            bmp.eraseColor(0)
            // 固件把 16:9 画面缩到 640×360 居中，上下各留 20 行
            drawBoxes(Canvas(bmp), boxes, G26Ai.SCREEN_W, 360, 20)
            bmp.getPixels(px, 0, G26Ai.SCREEN_W, 0, 0, G26Ai.SCREEN_W, G26Ai.SCREEN_H)
            G26Ai.screenYuv(px, yuv)
            ai.screenFrame(yuv)
        }

        fun off() {
            if (shown != SCREEN_OFF) ai.screen(false)
            shown = SCREEN_OFF
        }
    }

    private fun loop(app: Context, ai: G26Ai, lock: Object, latest: ByteArray, frame: ByteArray, glass: Glass) {
        while (!stop) {
            if (mode == MODE_QR && !File(app.filesDir, QR_MODEL).isFile) {
                post { mode = MODE_OBJECT }
                Thread.sleep(200)
                continue
            }
            val m = mode
            val body = if (m == MODE_OBJECT) {
                G26Ai.loadBody(app.assets.open(OBJECT_MODEL).use { it.readBytes() }, G26Ai.SRC_CAMERA, 1)
            } else if (m == MODE_QR) {
                G26Ai.loadBody(File(app.filesDir, QR_MODEL).readBytes(), G26Ai.SRC_CAMERA, 1, keepFrame = true)
            } else {
                G26Ai.loadBody(app.assets.open(DIGIT_MODEL).use { it.readBytes() }, G26Ai.SRC_HOST, 2)
            }
            for ((sub, b) in listOf(G26Ai.LOAD to body, G26Ai.START to ByteArray(0))) {
                val r = if (ai.send(SERVICE, sub, b)) ai.await(SERVICE, sub, 5000) else null
                if (r == null || r.last().toInt() != 0) {
                    say("眼镜没有接受模型（步骤 $sub，代码 ${r?.last() ?: "超时"}）")
                    return
                }
            }
            say(when (m) {
                MODE_QR -> "眼镜正在找二维码"
                MODE_OBJECT -> "眼镜正在识别物体：人、猫狗、车、瓶子、椅子等 20 类"
                else -> "把一个数字放进画面中央的方框"
            })
            var names = ""
            var shown = emptyList<SsdDecoder.Hit>()
            var fails = 0
            var last = -1
            var same = 0
            var t = System.nanoTime()
            while (!stop && mode == m) {
                val boxes = ArrayList<Pair<RectF, String>>()
                if (m == MODE_DIGIT) {
                    synchronized(lock) { lock.wait(500); System.arraycopy(latest, 0, frame, 0, frame.size) }
                    t = System.nanoTime()
                    if (!ai.send(SERVICE, G26Ai.FRAME, digitInput(frame))) { say("USB 已断开"); return }
                }
                val r = ai.await(SERVICE, G26Ai.RESULT, 3000)
                if (r == null) {
                    if (++fails >= 3) { say("眼镜没有返回结果"); return }
                    continue
                }
                fails = 0
                val ms = (System.nanoTime() - t) / 1_000_000
                t = System.nanoTime()
                val line: String
                if (m == MODE_QR) {
                    if (r.size < 2 + frame.size) continue
                    System.arraycopy(r, 2, frame, 0, frame.size)
                    val det = detections(G26Ai.tensors(r, 2 + frame.size))
                    for ((score, b) in det) {
                        boxes += b to "%.2f".format(score)
                        val px = b.width() * G26Ai.WIDTH * 0.15f; val py = b.height() * G26Ai.HEIGHT * 0.15f
                        val x0 = (b.left * G26Ai.WIDTH - px).toInt().coerceIn(0, G26Ai.WIDTH - 1)
                        val y0 = (b.top * G26Ai.HEIGHT - py).toInt().coerceIn(0, G26Ai.HEIGHT - 1)
                        val x1 = (b.right * G26Ai.WIDTH + px).toInt().coerceIn(x0, G26Ai.WIDTH)
                        val y1 = (b.bottom * G26Ai.HEIGHT + py).toInt().coerceIn(y0, G26Ai.HEIGHT)
                        QrDecoder.decode(frame, G26Ai.WIDTH, x0, y0, x1 - x0, y1 - y0)?.let { found(it) }
                    }
                    line = "每帧 $ms ms，找到 ${det.size} 个"
                } else if (m == MODE_OBJECT) {
                    val v = G26Ai.tensors(r).firstOrNull()?.data ?: continue
                    val all = SsdDecoder.decode(v, 0.35f) ?: run { say("模型输出的长度不对"); return }
                    val hits = SsdDecoder.steady(shown, all)
                    shown = hits
                    synchronized(lock) { System.arraycopy(latest, 0, frame, 0, frame.size) }
                    for (h in hits) boxes += RectF(h.l, h.t, h.r, h.b) to "${h.name} ${(h.score * 100).toInt()}%"
                    val now = hits.map { it.name }.sorted().joinToString("、")
                    if (now != names) { names = now; Oplog.log("AI", "物体：" + now.ifEmpty { "无" }) }
                    line = "每帧 $ms ms，" + if (hits.isEmpty()) "没有认出物体" else hits.joinToString("、") { "${it.name} ${(it.score * 100).toInt()}%" }
                } else {
                    val s = G26Ai.tensors(r).firstOrNull()?.data ?: continue
                    val (d, ok) = digit(s)
                    val now = if (ok) d else -1
                    same = if (now == last) same + 1 else 0
                    last = now
                    if (same == 5) Oplog.logf("AI", if (ok) "数字 %d 得分 %.2f" else "没有数字（%d %.2f）", d, s[d])
                    val hx = CROP / 2f / G26Ai.WIDTH; val hy = CROP / 2f / G26Ai.HEIGHT
                    boxes += RectF(.5f - hx, .5f - hy, .5f + hx, .5f + hy) to if (ok) "$d" else "?"
                    line = (if (ok) "数字 $d" else "不确定") + "，得分 %.2f，来回 $ms ms".format(s[d])
                }
                glass.update(screen, boxes)
                val bmp = draw(frame, boxes)
                post { preview = bmp; info = line }
            }
            ai.send(SERVICE, G26Ai.STOP)
            ai.await(SERVICE, G26Ai.STOP, 3000)
        }
    }

    /** 检测结果每行 7 个数：图号、类别、置信度、左、上、右、下（0–1） */
    internal fun detections(t: List<G26Ai.Tensor>, min: Float = 0.5f): List<Pair<Float, RectF>> {
        val a = t.firstOrNull()?.data ?: return emptyList()
        return (0 until a.size / 7).map { it * 7 }.filter { a[it + 2] >= min && a[it + 5] > a[it + 3] && a[it + 6] > a[it + 4] }
            .map { a[it + 2] to RectF(a[it + 3], a[it + 4], a[it + 5], a[it + 6]) }
    }

    /** 最高分要领先第二名 3 分（约 95%）才算数；@return 数字、是否可信 */
    internal fun digit(s: FloatArray): Pair<Int, Boolean> {
        val o = s.indices.sortedByDescending { s[it] }
        return o[0] to (s[o[0]] - s[o[1]] > 3f)
    }

    /** 中央方块缩到 48×48 灰度，三通道相同，(v−127.5)/127.5，fp16 */
    private fun digitInput(f: ByteArray): ByteArray {
        val b = ByteBuffer.allocate(DIGIT_SIZE * DIGIT_SIZE * 6).order(ByteOrder.LITTLE_ENDIAN)
        val x0 = (G26Ai.WIDTH - CROP) / 2; val y0 = (G26Ai.HEIGHT - CROP) / 2
        for (y in 0 until DIGIT_SIZE) for (x in 0 until DIGIT_SIZE) {
            val l = x0 + x * CROP / DIGIT_SIZE; val r = x0 + (x + 1) * CROP / DIGIT_SIZE
            val t = y0 + y * CROP / DIGIT_SIZE; val e = y0 + (y + 1) * CROP / DIGIT_SIZE
            var s = 0
            for (j in t until e) for (i in l until r) s += f[j * G26Ai.WIDTH + i].toInt() and 0xFF
            val h = G26Ai.toHalf((s.toFloat() / ((r - l) * (e - t)) - 127.5f) / 127.5f).toShort()
            repeat(3) { b.putShort(h) }
        }
        return b.array()
    }

    private val paint = Paint().apply { color = Color.GREEN; strokeWidth = 3f; textSize = 26f; isAntiAlias = true }

    /** I420 隔点取样成 640×360 预览，叠上框 */
    private fun draw(f: ByteArray, boxes: List<Pair<RectF, String>>): Bitmap {
        val w = G26Ai.WIDTH / 2; val h = G26Ai.HEIGHT / 2
        val ys = G26Ai.WIDTH * G26Ai.HEIGHT
        val px = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val l = f[y * 2 * G26Ai.WIDTH + x * 2].toInt() and 0xFF
            val u = (f[ys + y * w + x].toInt() and 0xFF) - 128
            val v = (f[ys + ys / 4 + y * w + x].toInt() and 0xFF) - 128
            val r = (l + 1.402f * v).toInt().coerceIn(0, 255)
            val g = (l - 0.344f * u - 0.714f * v).toInt().coerceIn(0, 255)
            val b = (l + 1.772f * u).toInt().coerceIn(0, 255)
            px[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        drawBoxes(Canvas(bmp), boxes, w, h, 0)
        return bmp
    }

    private fun drawBoxes(c: Canvas, boxes: List<Pair<RectF, String>>, w: Int, h: Int, top: Int) {
        for ((r, s) in boxes) {
            paint.style = Paint.Style.STROKE
            c.drawRect(r.left * w, top + r.top * h, r.right * w, top + r.bottom * h, paint)
            paint.style = Paint.Style.FILL
            c.drawText(s, r.left * w, (top + r.top * h - 6).coerceAtLeast(24f), paint)
        }
    }
}
