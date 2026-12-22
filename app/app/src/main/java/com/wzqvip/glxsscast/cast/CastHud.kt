package com.wzqvip.glxsscast.cast

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import com.wzqvip.glxsscast.dlna.VideoHud
import com.wzqvip.glxsscast.lcd.LcdProtocol

/**
 * 把 HUD 小字混合进投屏帧。内容、位置、字号、亮度与视频投屏共用（[VideoHud] + Prefs.hud*）。
 *
 * 每半秒看一次内容有没有变，变了才用 Canvas 重画；每帧只混合文字所在的一小块，不做整屏合成。
 * 只在 cast 线程用。
 */
object CastHud {
    private const val REFRESH_MS = 500L

    private var drawn: VideoHud? = null
    private var checkedAt = 0L
    private val bmp by lazy { Bitmap.createBitmap(LcdProtocol.WIDTH, LcdProtocol.HEIGHT, Bitmap.Config.ARGB_8888) }
    private var px = IntArray(0)
    private var x0 = 0
    private var y0 = 0
    private var w = 0
    private var h = 0

    /** 下一帧重新取内容（刚开始投屏、刚切开关时） */
    fun reset() {
        checkedAt = 0L
    }

    fun compose(c: Context, dst: ByteArray) {
        if (dst.size != LcdProtocol.PAYLOAD_SIZE) return
        val now = SystemClock.elapsedRealtime()
        if (checkedAt == 0L || now - checkedAt >= REFRESH_MS) {
            checkedAt = now
            val hud = VideoHud.current(c, null)
            if (hud != drawn) {
                drawn = hud
                if (hud != null) redraw(hud)
            }
        }
        if (drawn == null) return
        for (y in 0 until h) {
            var o = ((y0 + y) * LcdProtocol.WIDTH + x0) * 4
            for (x in 0 until w) {
                val argb = px[y * w + x]
                val a = argb ushr 24
                if (a != 0) {
                    val b = 255 - a
                    dst[o] = (((argb ushr 16 and 0xFF) * a + (dst[o].toInt() and 0xFF) * b) / 255).toByte()
                    dst[o + 1] = (((argb ushr 8 and 0xFF) * a + (dst[o + 1].toInt() and 0xFF) * b) / 255).toByte()
                    dst[o + 2] = (((argb and 0xFF) * a + (dst[o + 2].toInt() and 0xFF) * b) / 255).toByte()
                }
                o += 4
            }
        }
    }

    private fun redraw(hud: VideoHud) {
        bmp.eraseColor(Color.TRANSPARENT)
        val r = hud.draw(Canvas(bmp), LcdProtocol.HEIGHT.toFloat())
        x0 = r.left
        y0 = r.top
        w = r.width()
        h = r.height()
        if (px.size < w * h) px = IntArray(w * h)
        bmp.getPixels(px, 0, w, x0, y0, w, h)
    }
}
