package com.wzqvip.glxsscast.uvc

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import com.wzqvip.glxsscast.cast.CastService
import com.wzqvip.glxsscast.diag.Oplog
import com.wzqvip.glxsscast.dlna.DlnaService
import com.wzqvip.glxsscast.lcd.LcdControl
import com.wzqvip.glxsscast.lcd.LcdProtocol
import com.wzqvip.glxsscast.usb.UsbLink
import java.nio.ByteBuffer
import java.util.Locale

/**
 * 眼镜取景：**摄像头画面由眼镜固件自己上屏**，手机只发叠加层（原厂做法）。
 *
 * 显示模式 1 时，固件把摄像头帧直接送进 LCD 控制器的视频层，我们发的 RGBA 帧是上面的图形层，
 * 其中颜色等于 [KEY]（#010101，固件写死）的像素透明。画面不经过 USB 和手机，不占带宽。
 * 证据见 docs/vendor-camera-pipeline.md §2。
 *
 * - [showInfo] = true：分辨率 / 测光 / 视场 / 计时叠在画面上；false：整层透明，纯摄像头画面。
 * - [direct] = false：显示模式 2，黑底只有信息（180° 软件翻转时用，固件那层画面翻不了）。
 *
 * 内容变了才重画，静止时每秒补发一帧。和手机投屏互斥，投屏优先。
 */
class CameraHudOut(
    private val usb: UsbLink,
    private val showInfo: Boolean,
    private val direct: Boolean,
    private val state: () -> State
) {

    /** [notice] 是临时提示（"已拍照"），空串 = 不显示 */
    data class State(
        val size: String,
        val fov: String?,
        val ae: String,
        val recording: Boolean,
        val elapsedSec: Long,
        val notice: String
    )

    companion object {
        private const val POLL_MS = 100L
        private const val KEEPALIVE_MS = 1000L
        private const val FAIL_LIMIT = 10

        /** 固件抠图色：显示模式 1 下这个颜色 = 透明，露出摄像头层 */
        val KEY = Color.rgb(1, 1, 1)

        fun clock(sec: Long): String =
            String.format(Locale.US, "%02d:%02d:%02d", sec / 3600, sec / 60 % 60, sec % 60)
    }

    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile var framesSent = 0L; private set
    @Volatile var lastError: String? = null; private set

    fun start(): Boolean {
        if (running) return true
        val c = usb.connection ?: run {
            lastError = "USB 未连接"
            return false
        }
        val on = LcdControl.setScreenOn(c, true)
        val want = if (direct) 1 else 2
        val mode = LcdControl.setDisplayMode(c, want)
        Oplog.logf("UVCHUD", "start info=%b screenOn=%b displayMode%d=%b", showInfo, on, want, mode)
        lastError = null
        running = true
        thread = Thread({ loop() }, "uvc-hud").apply {
            isDaemon = true
            start()
        }
        return true
    }

    fun stop() {
        if (thread == null) return
        running = false
        thread?.interrupt()
        try {
            thread?.join(1500)
        } catch (_: InterruptedException) {
        }
        thread = null
        Oplog.logf("UVCHUD", "stop sent=%d", framesSent)
    }

    private fun loop() {
        val w = LcdProtocol.WIDTH
        val h = LcdProtocol.HEIGHT
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val payload = ByteArray(LcdProtocol.PAYLOAD_SIZE)
        var frame = LcdProtocol.frame(payload)
        var drawn: Any? = null
        var sentAt = 0L
        var fails = 0
        try {
            while (running) {
                if (!CastService.running && !DlnaService.showing) {
                    val s = state()
                    val key: Any = if (showInfo) s to LcdProtocol.flip180 else "blank"
                    val now = SystemClock.elapsedRealtime()
                    if (key != drawn || now - sentAt >= KEEPALIVE_MS) {
                        if (key != drawn) {
                            draw(canvas, s)
                            bmp.copyPixelsToBuffer(ByteBuffer.wrap(payload))  // ARGB_8888 内存序 = R,G,B,A
                            if (LcdProtocol.flip180) LcdProtocol.flip180InPlace(payload)
                            frame = LcdProtocol.frame(payload)
                            drawn = key
                        }
                        sentAt = now
                        if (usb.isOpen && usb.sendFrame(frame)) {
                            framesSent++
                            fails = 0
                        } else if (++fails >= FAIL_LIMIT) {
                            lastError = "连续 $fails 帧发送失败，已停止"
                            Oplog.logf("UVCHUD", "%s", lastError)
                            running = false
                        }
                    }
                } else {
                    drawn = null
                }
                Thread.sleep(POLL_MS)
            }
        } catch (_: InterruptedException) {
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            Oplog.logf("UVCHUD", "异常 %s", lastError)
            running = false
        } finally {
            bmp.recycle()
        }
    }

    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.RED }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }

    private val ringEdge = Paint(line).apply {
        color = Color.BLACK
        strokeWidth = 6f
    }

    /** 白字加黑描边：叠在明亮的摄像头画面上也看得清（纯黑 ≠ 抠图色，会正常显示） */
    private fun label(c: Canvas, s: String, x: Float, y: Float) {
        val fill = text.color
        text.style = Paint.Style.STROKE
        text.strokeWidth = 5f
        text.color = Color.BLACK
        c.drawText(s, x, y, text)
        text.style = Paint.Style.FILL
        text.color = fill
        c.drawText(s, x, y, text)
    }

    private fun draw(c: Canvas, s: State) {
        val w = LcdProtocol.WIDTH.toFloat()
        val h = LcdProtocol.HEIGHT.toFloat()
        c.drawColor(if (direct) KEY else Color.BLACK)
        if (!showInfo) return
        text.textSize = 28f
        text.textAlign = Paint.Align.LEFT
        label(c, s.size, 30f, 48f)
        text.textAlign = Paint.Align.RIGHT
        label(c, s.ae, w - 30f, 48f)
        if (s.fov != null) {
            text.textAlign = Paint.Align.CENTER
            text.textSize = 24f
            val ring = RectF(28f, h / 2 - 34f, 96f, h / 2 + 34f)
            c.drawOval(ring, ringEdge)
            c.drawOval(ring, line)
            label(c, s.fov, 62f, h / 2 + 9f)
        }
        text.textAlign = Paint.Align.CENTER
        if (s.notice.isNotEmpty()) {
            text.textSize = 30f
            label(c, s.notice, w / 2, h / 2 + 10f)
        }
        // 原厂：没在录像时计时器变暗（图形层只有透明 / 不透明，所以用灰色而不是半透明）
        text.textSize = 45f
        text.color = if (s.recording) Color.WHITE else Color.rgb(150, 150, 150)
        label(c, clock(s.elapsedSec), w / 2, h - 34f)
        text.color = Color.WHITE
        if (s.recording) c.drawCircle(w / 2 - 118f, h - 49f, 9f, dot)
    }
}
