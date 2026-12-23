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
    /** 骨骼用大一点的输入：能认出更远的人，但慢约一半 */
    var poseFar by mutableStateOf(false)
    /** 手势最多跟几只手。只跟一只时，跟上以后不用每帧重新找手，快约 40% */
    var handCount by mutableStateOf(1)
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
        val cam = Camera()
        if (!ai.startVideo { d, o -> cam.put(d, o) }) { say("摄像头打不开"); return }
        if (cam.take(5000) == 0L) { say("摄像头没有画面"); return }
        val glass = Glass(ai)
        val follower = Follower()
        val alive = java.util.concurrent.atomic.AtomicBoolean(true)
        // 眼镜上的标记每帧视频更新一次；手机预览单独画，不拖慢它
        val threads = listOf(
            Thread({ follow(cam, glass, follower, alive) }, "AiFollow"),
            Thread({ showPreview(cam, follower, alive) }, "AiPreview")
        )
        threads.forEach { it.isDaemon = true; it.start() }
        try { loop(app, ai, cam, glass, follower) } finally {
            AiTape.finish()
            alive.set(false)
            threads.forEach { it.join(1500) }
            glass.off()
        }
    }

    /** 最新一帧视频 */
    private class Camera {
        val data = ByteArray(G26Ai.FRAME_BYTES)
        private var time = 0L

        @Synchronized
        fun put(d: ByteArray, o: Int) {
            System.arraycopy(d, o, data, 0, data.size)
            time = maxOf(time + 1, android.os.SystemClock.uptimeMillis())
            (this as Object).notifyAll()
        }

        /** 等比 [after] 更新的一帧，在锁里交给 [use]。返回它到达手机的时间，等不到返回 0 */
        @Synchronized
        fun take(ms: Long, after: Long = 0, use: (ByteArray) -> Unit = {}): Long {
            val end = android.os.SystemClock.uptimeMillis() + ms
            while (time <= after) {
                val left = end - android.os.SystemClock.uptimeMillis()
                if (left <= 0) return 0
                (this as Object).wait(left)
            }
            use(data)
            return time
        }
    }

    private fun follow(cam: Camera, glass: Glass, follower: Follower, alive: java.util.concurrent.atomic.AtomicBoolean) = guarded("跟踪") {
        var seen = 0L
        var n = 0; var flow = 0L; var late = 0L
        var since = android.os.SystemClock.uptimeMillis()
        while (alive.get()) {
            var gray: Gray? = null
            var tape = emptyList<com.wzqvip.glxsscast.record.VideoRecorder.YuvFrame>()
            val t = cam.take(500, seen) { gray = Gray.of(it); tape = AiTape.grab(it) }
            if (t == 0L) continue
            seen = t
            val t0 = System.nanoTime()
            follower.video(gray!!, t)
            flow += System.nanoTime() - t0
            glass.draw(follower.now(if (screen == SCREEN_CAMERA) LEAD else LEAD * 2))
            if (tape.isNotEmpty()) AiTape.commit(tape, follower.now(0f))
            val now = android.os.SystemClock.uptimeMillis()
            late += now - t
            n++
            if (now - since >= 5000) {
                Oplog.logf("AI", "标记 %.1f 帧/秒，跟踪 %d ms，画面到手机后 %d ms 送出 %s", n * 1000f / (now - since), flow / n / 1_000_000, late / n, follower.report())
                n = 0; flow = 0; late = 0; since = now
            }
        }
    }

    private fun showPreview(cam: Camera, follower: Follower, alive: java.util.concurrent.atomic.AtomicBoolean) = guarded("预览") {
        val f = ByteArray(G26Ai.FRAME_BYTES)
        val pen = pen()
        var seen = 0L
        while (alive.get()) {
            val t = cam.take(500, seen) { System.arraycopy(it, 0, f, 0, f.size) }
            if (t == 0L) continue
            seen = t
            val bmp = picture(f)
            drawMarks(Canvas(bmp), follower.now(0f), bmp.width, bmp.height, 0, pen)
            post { if (alive.get()) preview = bmp }
            Thread.sleep(30)
        }
    }

    private fun guarded(name: String, block: () -> Unit) {
        try { block() } catch (t: Throwable) { Oplog.logf("AI", "%s线程异常 %s: %s", name, t.javaClass.simpleName, t.message) }
    }

    /** 眼镜屏幕。[set] 要等回包，只能在识别线程里调；[draw] 只发不收，在跟踪线程里调 */
    private class Glass(private val ai: G26Ai) {
        @Volatile private var shown = SCREEN_OFF
        private val bmp = Bitmap.createBitmap(G26Ai.SCREEN_W, G26Ai.SCREEN_H, Bitmap.Config.ARGB_8888)
        private val px = IntArray(G26Ai.SCREEN_W * G26Ai.SCREEN_H)
        private val yuv = ByteArray(G26Ai.SCREEN_BYTES)
        private val pen = pen()
        /** 上一张图里有内容的行 */
        private var top = 0
        private var bottom = G26Ai.SCREEN_H
        private var blank = false
        @Volatile private var redraw = true

        fun set(want: Int) {
            if (want == shown) return
            val ok = if (want == SCREEN_OFF) ai.screen(false) else {
                (shown != SCREEN_OFF || ai.screen(true)) && ai.screenCamera(want == SCREEN_CAMERA)
            }
            Oplog.logf("AI", "眼镜屏幕 %d -> %d %s", shown, want, if (ok) "成功" else "失败")
            shown = want
            redraw = true
        }

        fun draw(marks: List<Mark>) {
            if (shown == SCREEN_OFF) return
            if (redraw) { redraw = false; blank = false }
            // 没有标记时只需要清一次
            if (marks.isEmpty() && blank) return
            blank = marks.isEmpty()
            bmp.eraseColor(0)
            // 固件把 16:9 画面缩到 640×360 居中，上下各留 20 行
            val (a, b) = drawMarks(Canvas(bmp), marks, G26Ai.SCREEN_W, 360, 20, pen)
            // 只转换新旧内容占到的行
            val from = minOf(a, top) and 1.inv()
            val to = (maxOf(b, bottom) + 1) and 1.inv()
            if (to > from) {
                bmp.getPixels(px, from * G26Ai.SCREEN_W, G26Ai.SCREEN_W, 0, from, G26Ai.SCREEN_W, to - from)
                G26Ai.screenYuv(px, yuv, from, to)
            }
            top = a; bottom = b
            ai.screenFrame(yuv)
        }

        fun off() {
            if (shown != SCREEN_OFF) ai.screen(false)
            shown = SCREEN_OFF
        }
    }

    private fun loop(app: Context, ai: G26Ai, cam: Camera, glass: Glass, follower: Follower) {
        var fails = 0
        var sent = 0
        val frame = ByteArray(G26Ai.FRAME_BYTES)
        while (!stop) {
            follower.clear()
            if (mode == MODE_HAND) {
                if (!hands(app, cam, frame, glass, follower)) return
                continue
            }
            if (mode == MODE_QR && !File(app.filesDir, QR_MODEL).isFile) {
                post { mode = MODE_OBJECT }
                Thread.sleep(200)
                continue
            }
            val m = mode
            val z = zoom && m != MODE_QR
            val far = poseFar
            // 放大后人已经够大，用快的就行
            val pose = if (far && !z) PoseDecoder.FAR else PoseDecoder.FAST
            val body = if (m != MODE_QR) {
                G26Ai.loadBody(app.assets.open(if (m == MODE_OBJECT) OBJECT_MODEL else POSE_MODEL).use { it.readBytes() }, if (z) G26Ai.SRC_HOST else G26Ai.SRC_CAMERA, if (z) 2 else 1,
                    size = if (m == MODE_POSE) pose.w to pose.h else null)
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
            var crowd = emptyList<PoseDecoder.Pose>()
            var missed = 0
            var last = android.os.SystemClock.uptimeMillis()
            while (!stop && mode == m && (m == MODE_QR || zoom == z) && (m != MODE_POSE || poseFar == far)) {
                glass.set(screen)
                val marks = ArrayList<Mark>()
                // 眼镜自己取画面时，它看的是上一次结果出来后不久的那一帧
                var stamp = last + CAMERA_LAG
                if (z) {
                    stamp = cam.take(500) { System.arraycopy(it, 0, frame, 0, frame.size) }
                    val t0 = System.nanoTime()
                    val input = if (m == MODE_POSE) G26Ai.centerInput(frame, pose.w, pose.h)
                    else G26Ai.centerInput(frame, SsdDecoder.SIZE, SsdDecoder.SIZE)
                    val t1 = System.nanoTime()
                    if (!ai.send(SERVICE, G26Ai.FRAME, input)) { say("USB 已断开"); return }
                    if (sent++ % 50 == 0) Oplog.logf("AI", "送图：转换 %d ms，发送 %d ms", (t1 - t0) / 1_000_000, (System.nanoTime() - t1) / 1_000_000)
                    marks += Mark(box = RectF(CENTER), fixed = true)
                }
                val r = ai.await(SERVICE, G26Ai.RESULT, 1500)
                if (r == null) {
                    // 切换模型时偶尔会卡住，重新上传一次通常就好
                    Oplog.logf("AI", "等不到结果，重新上传模型（第 %d 次）", ++fails)
                    if (fails >= 4) { say("眼镜没有返回结果"); return }
                    break
                }
                fails = 0
                val now = android.os.SystemClock.uptimeMillis()
                val ms = now - last
                last = now
                var keep = false
                val line: String
                if (m == MODE_QR) {
                    if (r.size < 2 + frame.size) continue
                    System.arraycopy(r, 2, frame, 0, frame.size)
                    val det = detections(G26Ai.tensors(r, 2 + frame.size))
                    for ((score, b) in det) {
                        val px = b.width() * G26Ai.WIDTH * 0.15f; val py = b.height() * G26Ai.HEIGHT * 0.15f
                        val x0 = (b.left * G26Ai.WIDTH - px).toInt().coerceIn(0, G26Ai.WIDTH - 1)
                        val y0 = (b.top * G26Ai.HEIGHT - py).toInt().coerceIn(0, G26Ai.HEIGHT - 1)
                        val x1 = (b.right * G26Ai.WIDTH + px).toInt().coerceIn(x0, G26Ai.WIDTH)
                        val y1 = (b.bottom * G26Ai.HEIGHT + py).toInt().coerceIn(y0, G26Ai.HEIGHT)
                        QrDecoder.decode(frame, G26Ai.WIDTH, x0, y0, x1 - x0, y1 - y0)?.let { found(it) }
                        marks += Mark("%.2f".format(score), RectF(b))
                    }
                    line = "每帧 $ms ms，找到 ${det.size} 个"
                } else if (m == MODE_POSE) {
                    val v = G26Ai.tensors(r).firstOrNull()?.data ?: continue
                    val people = PoseDecoder.people(PoseDecoder.decode(v, pose) ?: run { say("模型输出的长度不对"); return }, crowd)
                    for (p in people) marks += Mark(
                        x = FloatArray(17) { at(p.x[it], z) }, y = FloatArray(17) { at(p.y[it], z) },
                        links = PoseDecoder.BONES, show = BooleanArray(17) { p.s[it] >= PART }
                    )
                    // 偶尔漏掉一两帧时先留着旧的（它们照样跟着画面走），免得闪
                    keep = people.isEmpty() && ++missed <= 2
                    if (people.isNotEmpty()) missed = 0
                    if (!keep) crowd = people
                    val s = if (people.isEmpty()) "没有找到人" else "人 ${people.size}"
                    if (!keep && s != names) { names = s; Oplog.log("AI", "骨骼：$s " + people.joinToString("、") { p -> "%.2f/%d".format(p.score, p.s.count { it >= PART }) }) }
                    line = "每帧 $ms ms，$names"
                } else {
                    val v = G26Ai.tensors(r).firstOrNull()?.data ?: continue
                    val all = SsdDecoder.decode(v, 0.35f, types) ?: run { say("模型输出的长度不对"); return }
                    val hits = SsdDecoder.steady(shown.filter { it.type in types }, all)
                    shown = hits
                    for (h in hits) marks += Mark(
                        "${h.name} ${(h.score * 100).toInt()}%", RectF(at(h.l, z), at(h.t, z), at(h.r, z), at(h.b, z)), stale = h.missed > 0
                    )
                    val s = SsdDecoder.summary(hits)
                    if (s != names) { names = s; Oplog.log("AI", "物体：" + s.ifEmpty { "无" }) }
                    line = "每帧 $ms ms，" + s.ifEmpty { "没有找到选中的种类" }
                }
                if (!keep) follower.put(marks, stamp)
                post { info = line }
            }
            ai.send(SERVICE, G26Ai.STOP)
            ai.await(SERVICE, G26Ai.STOP, 3000)
        }
    }

    private val CENTER = RectF(.25f, .25f, .75f, .75f)
    /** 关节置信度低于这个就不画 */
    private const val PART = .3f
    /** 眼镜取到的画面，要再过这么久才作为视频到达手机（毫秒，估计值） */
    private const val CAMERA_LAG = 20
    /** 标记按移动速度提前这么多秒，抵消视频传到手机、再把标记送回眼镜的时间。
     * 只显示标记时眼睛直接看实景，没有画面延迟可抵，所以加倍。估计值 */
    private const val LEAD = .04f

    /** 只看中间时，把结果换算回整个画面 */
    private fun at(v: Float, zoomed: Boolean) = if (zoomed) .25f + v / 2 else v

    /** 手势：不给眼镜上传模型，只取画面，在手机上算。返回 false 表示要结束会话 */
    private fun hands(app: Context, cam: Camera, frame: ByteArray, glass: Glass, follower: Follower): Boolean {
        say("正在载入手势模型…")
        val count = handCount
        HandTracker(app, count).use { tracker ->
            say("手机正在识别手势" + if (tracker.gpu) "" else "（GPU 不可用，会慢一些）")
            var names = ""
            var bad = 0
            var seen = 0L
            var n = 0; var calc = 0L
            var last = android.os.SystemClock.uptimeMillis()
            while (!stop && mode == MODE_HAND && handCount == count) {
                glass.set(screen)
                val stamp = cam.take(500, seen) { System.arraycopy(it, 0, frame, 0, frame.size) }
                if (stamp == 0L) { if (++bad >= 10) { say("摄像头没有画面"); return false }; continue }
                bad = 0
                seen = stamp
                val z = zoom
                val t0 = System.nanoTime()
                val hands = tracker.track(picture(frame, z))
                calc += System.nanoTime() - t0
                if (++n == 100) { Oplog.logf("AI", "手势计算平均 %d ms", calc / n / 1_000_000); n = 0; calc = 0 }
                val marks = ArrayList<Mark>()
                if (z) marks += Mark(box = RectF(CENTER), fixed = true)
                for (h in hands) marks += Mark(
                    if (h.gesture.isEmpty()) "手" else "${h.gesture} ${(h.score * 100).toInt()}%",
                    RectF(at(h.x.min(), z), at(h.y.min(), z), at(h.x.max(), z), at(h.y.max(), z)),
                    FloatArray(h.x.size) { at(h.x[it], z) }, FloatArray(h.y.size) { at(h.y[it], z) }, HandTracker.BONES
                )
                follower.put(marks, stamp)
                val s = hands.joinToString("、") { it.gesture.ifEmpty { "手" } }
                if (s != names) { names = s; Oplog.log("AI", "手势：" + s.ifEmpty { "无" }) }
                val now = android.os.SystemClock.uptimeMillis()
                val ms = now - last
                last = now
                post { info = "每帧 $ms ms，" + s.ifEmpty { "没有找到手" } }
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

    /** 每个线程各用一支笔 */
    internal fun pen() = Paint().apply { color = Color.GREEN; strokeWidth = 3f; textSize = 26f; isAntiAlias = true }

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
            val r = (l + (359 * v shr 8)).coerceIn(0, 255)
            val g = (l - (88 * u + 183 * v shr 8)).coerceIn(0, 255)
            val b = (l + (454 * u shr 8)).coerceIn(0, 255)
            px[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        return bmp
    }

    /** 返回画到的行范围（上、下） */
    internal fun drawMarks(c: Canvas, marks: List<Mark>, w: Int, h: Int, top: Int, pen: Paint): Pair<Int, Int> {
        var lo = Float.MAX_VALUE
        var hi = 0f
        fun used(a: Float, b: Float) { lo = minOf(lo, a - 8); hi = maxOf(hi, b + 8) }
        for (m in marks) {
            pen.style = Paint.Style.FILL
            pen.strokeWidth = 2f
            for ((i, j) in m.links) if (m.visible(i) && m.visible(j)) {
                val x0 = m.x[i] * w; val y0 = top + m.y[i] * h; val x1 = m.x[j] * w; val y1 = top + m.y[j] * h
                c.drawLine(x0, y0, x1, y1, pen)
                // 手很小时圆点也要小，不然糊成一团
                val r = (kotlin.math.hypot(x1 - x0, y1 - y0) * .15f).coerceIn(1.5f, 5f)
                c.drawCircle(x0, y0, r, pen)
                c.drawCircle(x1, y1, r, pen)
                used(minOf(y0, y1), maxOf(y0, y1))
            }
            val b = m.box ?: continue
            pen.strokeWidth = 3f
            pen.style = Paint.Style.STROKE
            c.drawRect(b.left * w, top + b.top * h, b.right * w, top + b.bottom * h, pen)
            pen.style = Paint.Style.FILL
            val y = (top + b.top * h - 6).coerceAtLeast(24f)
            c.drawText(m.label, b.left * w, y, pen)
            used(minOf(y - 26, top + b.top * h), maxOf(y + 8, top + b.bottom * h))
        }
        return lo.coerceIn(0f, c.height.toFloat()).toInt() to hi.coerceIn(0f, c.height.toFloat()).toInt()
    }
}
