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
import com.wzqvip.glxsscast.lcd.LcdControl
import com.wzqvip.glxsscast.lcd.LcdProtocol
import com.wzqvip.glxsscast.usb.UsbLink
import java.nio.ByteBuffer
import java.util.Locale

/**
 * 眼镜取景 HUD（原厂 `activity_extend_screen` 的做法）：黑底（透视镜片上 = 透明）+
 * 分辨率 / 测光 / 视场 / 录像计时，**不投摄像头画面**。
 *
 * 内容变了才重画，静止时每秒补发一帧，USB 只占约 1 MB/s，720p 录像能保持满帧
 * （投摄像头画面会占掉 12–19 MB/s）。和手机投屏互斥，投屏优先。
 */
class CameraHudOut(private val usb: UsbLink, private val state: () -> State) {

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
        val mode = LcdControl.setDisplayMode(c, 2)
        Oplog.logf("UVCHUD", "start screenOn=%b displayMode2=%b", on, mode)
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
        if (!CastService.running) usb.connection?.let { LcdControl.setDisplayMode(it, 1) }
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
                if (!CastService.running) {
                    val s = state()
                    val key = s to LcdProtocol.flip180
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

    private fun draw(c: Canvas, s: State) {
        val w = LcdProtocol.WIDTH.toFloat()
        val h = LcdProtocol.HEIGHT.toFloat()
        c.drawColor(Color.BLACK)
        text.alpha = 255
        text.textSize = 28f
        text.textAlign = Paint.Align.LEFT
        c.drawText(s.size, 30f, 48f, text)
        text.textAlign = Paint.Align.RIGHT
        c.drawText(s.ae, w - 30f, 48f, text)
        if (s.fov != null) {
            text.textAlign = Paint.Align.CENTER
            text.textSize = 24f
            c.drawOval(RectF(28f, h / 2 - 34f, 96f, h / 2 + 34f), line)
            c.drawText(s.fov, 62f, h / 2 + 9f, text)
        }
        text.textAlign = Paint.Align.CENTER
        if (s.notice.isNotEmpty()) {
            text.textSize = 30f
            c.drawText(s.notice, w / 2, h / 2 + 10f, text)
        }
        // 原厂：没在录像时计时器 40% 透明度
        text.textSize = 45f
        text.alpha = if (s.recording) 255 else 102
        c.drawText(clock(s.elapsedSec), w / 2, h - 34f, text)
        if (s.recording) c.drawCircle(w / 2 - 118f, h - 49f, 9f, dot)
    }
}
