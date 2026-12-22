package com.wzqvip.glxsscast.dlna

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import com.wzqvip.glxsscast.lcd.LcdProtocol
import java.util.Locale

/** 视频画面上常驻的一小行字（时间、剩余时长、电量、电压）。内容不变就不重画。 */
data class VideoHud(val text: String, val corner: Int, val size: Int, val alphaPct: Int) {
    companion object {
        /** 显示哪些内容：位掩码 */
        const val CLOCK = 1
        const val REMAIN = 2
        const val BATTERY = 4
        const val VOLTAGE = 8
        val ITEMS = listOf(CLOCK to "时间", REMAIN to "剩余", BATTERY to "电量", VOLTAGE to "电压")
        val CORNERS = listOf("右上", "左上", "右下", "左下")
        val SIZES = listOf("小", "中", "大")
        val ALPHAS = listOf(40, 70, 100)
        private val PX = floatArrayOf(17f, 24f, 34f)

        fun text(items: Int, clock: String, remainMs: Long?, battery: Int, milliVolt: Int): String = buildList {
            if (items and VOLTAGE != 0 && milliVolt > 0) add(String.format(Locale.US, "%.2fV", milliVolt / 1000f))
            if (items and BATTERY != 0 && battery >= 0) add("$battery%")
            if (items and REMAIN != 0 && remainMs != null) {
                val s = remainMs.coerceAtLeast(0) / 1000
                add(if (s >= 3600) String.format(Locale.US, "-%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                else String.format(Locale.US, "-%d:%02d", s / 60, s % 60))
            }
            if (items and CLOCK != 0) add(clock)
        }.joinToString("  ")
    }

    /** [bottom] = 底部可用区域的下沿（进度条显示时要让开它） */
    fun draw(c: Canvas, bottom: Float) {
        val px = PX[size.coerceIn(PX.indices)]
        val left = corner == 1 || corner == 3
        val x = if (left) 12f else LcdProtocol.WIDTH - 12f
        // 「小」正好落在 16:9 视频上下 20 像素的黑边里，不挡画面
        val pad = if (size == 0) 0f else 8f
        val y = if (corner < 2) pad + px * 0.95f else bottom - pad - px * 0.22f
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = px
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            textAlign = if (left) Paint.Align.LEFT else Paint.Align.RIGHT
        }
        // 描边：亮画面上也读得清
        p.style = Paint.Style.STROKE
        p.strokeWidth = 3f
        p.color = Color.argb(180 * alphaPct / 100, 0, 0, 0)
        c.drawText(text, x, y, p)
        p.style = Paint.Style.FILL
        p.color = Color.argb(255 * alphaPct / 100, 245, 249, 255)
        c.drawText(text, x, y, p)
    }
}
