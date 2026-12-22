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

/**
 * 高级页的「扫码和 AI 实验」：
 * - 扫码：普通固件，手机解码；
 * - AI 固件：临时换成 G26，识别在眼镜里做。退出时眼镜重启，App 照常灌回普通固件。
 */
object AiLab {
    const val FW = "g26.img"
    const val QR_MODEL = "qr.bin"
    /** chuanqi305/MobileNet-SSD，由 tools/ssd_convert.py 转换 */
    private const val OBJECT_MODEL = "mobilenet_ssd.mcvm.bin"
    /** Google PoseNet，由 tools/posenet_convert.py 转换 */
    private const val POSE_MODEL = "posenet.mcvm.bin"
    private const val SERVICE = 1
    const val MODE_QR = 0
    const val MODE_OBJECT = 1
    const val MODE_POSE = 2
    /** 手势在手机上算，眼镜只出画面和显示 */
    const val MODE_HAND = 3
    /** 摄像头画面（固件直显）+ 标记 / 只有标记 / 关屏 */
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
    /** 物体识别只显示这些种类（[SsdDecoder.NAMES] 的序号） */
    var types by mutableStateOf(SsdDecoder.ALL)
    /** 物体、骨骼和手势只看画面正中的一半（宽高各一半），小的、远的更容易认出 */
    var zoom by mutableStateOf(false)
    var info by mutableStateOf("")
        private set
    var preview by mutableStateOf<Bitmap?>(null, androidx.compose.runtime.neverEqualPolicy())
        private set
    /** 叠在画面上的标记，坐标 0–1；线的两端会画圆点 */
    private data class Line(val x0: Float, val y0: Float, val x1: Float, val y1: Float)
    private data class Marks(val boxes: List<Pair<RectF, String>> = emptyList(), val lines: List<Line> = emptyList())

    val results = mutableStateListOf<String>()

    private val ui = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var stop = false
    private var worker: Thread? = null
    /** 有新的摄像头画面（由画面锁保护） */
    private var fresh = false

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
        if (!ai.startVideo { d, o -> synchronized(lock) { System.arraycopy(d, o, latest, 0, latest.size); seq++; fresh = true; lock.notifyAll() } }) {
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
        private var last: Marks? = null
        private val bmp = Bitmap.createBitmap(G26Ai.SCREEN_W, G26Ai.SCREEN_H, Bitmap.Config.ARGB_8888)
        private val px = IntArray(G26Ai.SCREEN_W * G26Ai.SCREEN_H)
        private val yuv = ByteArray(G26Ai.SCREEN_BYTES)

        fun update(want: Int, marks: Marks) {
            if (want != shown) {
                val ok = if (want == SCREEN_OFF) ai.screen(false) else {
                    (shown != SCREEN_OFF || ai.screen(true)) && ai.screenCamera(want == SCREEN_CAMERA)
                }
                Oplog.logf("AI", "眼镜屏幕 %d -> %d %s", shown, want, if (ok) "成功" else "失败")
                shown = want
                last = null
            }
            if (want == SCREEN_OFF || marks == last) return
            last = marks
            bmp.eraseColor(0)
            // 固件把 16:9 画面缩到 640×360 居中，上下各留 20 行
            drawMarks(Canvas(bmp), marks, G26Ai.SCREEN_W, 360, 20)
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
        var fails = 0
        var sent = 0
        while (!stop) {
            if (mode == MODE_HAND) {
                if (!hands(app, lock, latest, frame, glass)) return
                continue
            }
            if (mode == MODE_QR && !File(app.filesDir, QR_MODEL).isFile) {
                post { mode = MODE_OBJECT }
                Thread.sleep(200)
                continue
            }
            val m = mode
            val z = zoom && m != MODE_QR
            val body = if (m != MODE_QR) {
                G26Ai.loadBody(app.assets.open(if (m == MODE_OBJECT) OBJECT_MODEL else POSE_MODEL).use { it.readBytes() }, if (z) G26Ai.SRC_HOST else G26Ai.SRC_CAMERA, if (z) 2 else 1)
            } else {
                G26Ai.loadBody(File(app.filesDir, QR_MODEL).readBytes(), G26Ai.SRC_CAMERA, 1, keepFrame = true)
            }
            for ((sub, b) in listOf(G26Ai.LOAD to body, G26Ai.START to ByteArray(0))) {
                val r = if (ai.send(SERVICE, sub, b)) ai.await(SERVICE, sub, 5000) else null
                if (r == null || r.last().toInt() != 0) {
                    say("眼镜没有接受模型（步骤 $sub，代码 ${r?.last() ?: "超时"}）")
                    return
                }
            }
            say(when (m) { MODE_QR -> "眼镜正在找二维码"; MODE_POSE -> "眼镜正在找人体骨骼"; else -> "眼镜正在识别物体" })
            var names = ""
            var shown = emptyList<SsdDecoder.Hit>()
            var body0 = emptyList<PoseDecoder.Pose>()
            var missed = 0
            var t = System.nanoTime()
            while (!stop && mode == m && (m == MODE_QR || zoom == z)) {
                val boxes = ArrayList<Pair<RectF, String>>()
                val lines = ArrayList<Line>()
                if (z) {
                    synchronized(lock) { lock.wait(500); System.arraycopy(latest, 0, frame, 0, frame.size) }
                    val t0 = System.nanoTime()
                    val input = if (m == MODE_POSE) G26Ai.centerInput(frame, PoseDecoder.W, PoseDecoder.H)
                    else G26Ai.centerInput(frame, SsdDecoder.SIZE, SsdDecoder.SIZE)
                    val t1 = System.nanoTime()
                    if (!ai.send(SERVICE, G26Ai.FRAME, input)) { say("USB 已断开"); return }
                    if (sent++ % 50 == 0) Oplog.logf("AI", "送图：转换 %d ms，发送 %d ms", (t1 - t0) / 1_000_000, (System.nanoTime() - t1) / 1_000_000)
                }
                val r = ai.await(SERVICE, G26Ai.RESULT, 1500)
                if (r == null) {
                    // 切换模型时偶尔会卡住，重新上传一次通常就好
                    Oplog.logf("AI", "等不到结果，重新上传模型（第 %d 次）", ++fails)
                    if (fails >= 4) { say("眼镜没有返回结果"); return }
                    break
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
                } else if (m == MODE_POSE) {
                    val v = G26Ai.tensors(r).firstOrNull()?.data ?: continue
                    val now = (PoseDecoder.decode(v) ?: run { say("模型输出的长度不对"); return }).filter { it.score >= .15f }
                    // 偶尔漏掉一两帧时先留着，免得闪
                    if (now.isNotEmpty() || ++missed > 2) { body0 = now; missed = 0 }
                    if (!z) synchronized(lock) { System.arraycopy(latest, 0, frame, 0, frame.size) }
                    if (z) boxes += CENTER to ""
                    for (p in body0) lines += bones(PoseDecoder.BONES, p.x, p.y, p.s, z)
                    val s = if (body0.isEmpty()) "没有找到人" else "人 ${body0.size}"
                    if (s != names) { names = s; Oplog.log("AI", "骨骼：$s，关节 " + body0.joinToString("、") { p -> "${p.s.count { it >= PART }}" }) }
                    line = "每帧 $ms ms，$s"
                } else {
                    val v = G26Ai.tensors(r).firstOrNull()?.data ?: continue
                    val all = SsdDecoder.decode(v, 0.35f, types) ?: run { say("模型输出的长度不对"); return }
                    val hits = SsdDecoder.steady(shown.filter { it.type in types }, all)
                    shown = hits
                    if (!z) synchronized(lock) { System.arraycopy(latest, 0, frame, 0, frame.size) }
                    if (z) boxes += CENTER to ""
                    for (h in hits) boxes += RectF(at(h.l, z), at(h.t, z), at(h.r, z), at(h.b, z)) to "${h.name} ${(h.score * 100).toInt()}%"
                    val now = SsdDecoder.summary(hits)
                    if (now != names) { names = now; Oplog.log("AI", "物体：" + now.ifEmpty { "无" }) }
                    line = "每帧 $ms ms，" + now.ifEmpty { "没有找到选中的种类" }
                }
                val marks = Marks(boxes, lines)
                glass.update(screen, marks)
                val bmp = picture(frame)
                drawMarks(Canvas(bmp), marks, bmp.width, bmp.height, 0)
                post { preview = bmp; info = line }
            }
            ai.send(SERVICE, G26Ai.STOP)
            ai.await(SERVICE, G26Ai.STOP, 3000)
        }
    }

    private val CENTER = RectF(.25f, .25f, .75f, .75f)
    /** 关节置信度低于这个就不画 */
    private const val PART = .3f

    /** 只看中间时，把结果换算回整个画面 */
    private fun at(v: Float, zoomed: Boolean) = if (zoomed) .25f + v / 2 else v

    private fun bones(links: List<Pair<Int, Int>>, x: FloatArray, y: FloatArray, s: FloatArray?, zoomed: Boolean) =
        links.filter { (a, b) -> s == null || (s[a] >= PART && s[b] >= PART) }
            .map { (a, b) -> Line(at(x[a], zoomed), at(y[a], zoomed), at(x[b], zoomed), at(y[b], zoomed)) }

    /** 手势：不给眼镜上传模型，只取画面，在手机上算。返回 false 表示要结束会话 */
    private fun hands(app: Context, lock: Object, latest: ByteArray, frame: ByteArray, glass: Glass): Boolean {
        say("正在载入手势模型…")
        HandTracker(app).use { tracker ->
            say("手机正在识别手势")
            var names = ""
            var bad = 0
            var t = System.nanoTime()
            while (!stop && mode == MODE_HAND) {
                val got = synchronized(lock) {
                    fresh = false
                    lock.wait(500)
                    if (fresh) System.arraycopy(latest, 0, frame, 0, frame.size)
                    fresh
                }
                if (!got) { if (++bad >= 10) { say("摄像头没有画面"); return false }; continue }
                bad = 0
                val z = zoom
                val t0 = System.nanoTime()
                val hands = tracker.track(picture(frame, z))
                val calc = (System.nanoTime() - t0) / 1_000_000
                val marks = Marks(
                    (if (z) listOf(CENTER to "") else emptyList()) + hands.map { h ->
                        RectF(at(h.x.min(), z), at(h.y.min(), z), at(h.x.max(), z), at(h.y.max(), z)) to
                            if (h.gesture.isEmpty()) "手" else "${h.gesture} ${(h.score * 100).toInt()}%"
                    },
                    hands.flatMap { bones(HandTracker.BONES, it.x, it.y, null, z) }
                )
                glass.update(screen, marks)
                val bmp = picture(frame)
                drawMarks(Canvas(bmp), marks, bmp.width, bmp.height, 0)
                val now = hands.joinToString("、") { it.gesture.ifEmpty { "手" } }
                if (now != names) { names = now; Oplog.logf("AI", "手势：%s（计算 %d ms）", now.ifEmpty { "无" }, calc) }
                val ms = (System.nanoTime() - t) / 1_000_000
                t = System.nanoTime()
                post { preview = bmp; info = "每帧 $ms ms，" + now.ifEmpty { "没有找到手" } }
            }
        }
        return true
    }

    /** 检测结果每行 7 个数：图号、类别、置信度、左、上、右、下（0–1） */
    internal fun detections(t: List<G26Ai.Tensor>, min: Float = 0.5f): List<Pair<Float, RectF>> {
        val a = t.firstOrNull()?.data ?: return emptyList()
        return (0 until a.size / 7).map { it * 7 }.filter { a[it + 2] >= min && a[it + 5] > a[it + 3] && a[it + 6] > a[it + 4] }
            .map { a[it + 2] to RectF(a[it + 3], a[it + 4], a[it + 5], a[it + 6]) }
    }

    private val paint = Paint().apply { color = Color.GREEN; strokeWidth = 3f; textSize = 26f; isAntiAlias = true }

    /** I420 隔点取样成 640×360；[center] 时改取正中 640×360，不缩小 */
    private fun picture(f: ByteArray, center: Boolean = false): Bitmap {
        val w = G26Ai.WIDTH / 2; val h = G26Ai.HEIGHT / 2
        val ys = G26Ai.WIDTH * G26Ai.HEIGHT
        val px = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val sx = if (center) w / 2 + x else x * 2
            val sy = if (center) h / 2 + y else y * 2
            val c = ys + sy / 2 * w + sx / 2
            val l = f[sy * G26Ai.WIDTH + sx].toInt() and 0xFF
            val u = (f[c].toInt() and 0xFF) - 128
            val v = (f[c + ys / 4].toInt() and 0xFF) - 128
            val r = (l + 1.402f * v).toInt().coerceIn(0, 255)
            val g = (l - 0.344f * u - 0.714f * v).toInt().coerceIn(0, 255)
            val b = (l + 1.772f * u).toInt().coerceIn(0, 255)
            px[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        return bmp
    }

    private fun drawMarks(c: Canvas, m: Marks, w: Int, h: Int, top: Int) {
        paint.style = Paint.Style.FILL
        paint.strokeWidth = 2f
        for (l in m.lines) {
            c.drawLine(l.x0 * w, top + l.y0 * h, l.x1 * w, top + l.y1 * h, paint)
            // 手很小时圆点也要小，不然糊成一团
            val r = (kotlin.math.hypot((l.x1 - l.x0) * w, (l.y1 - l.y0) * h) * .15f).coerceIn(1.5f, 5f)
            c.drawCircle(l.x0 * w, top + l.y0 * h, r, paint)
            c.drawCircle(l.x1 * w, top + l.y1 * h, r, paint)
        }
        paint.strokeWidth = 3f
        for ((r, s) in m.boxes) {
            paint.style = Paint.Style.STROKE
            c.drawRect(r.left * w, top + r.top * h, r.right * w, top + r.bottom * h, paint)
            paint.style = Paint.Style.FILL
            c.drawText(s, r.left * w, (top + r.top * h - 6).coerceAtLeast(24f), paint)
        }
    }
}
