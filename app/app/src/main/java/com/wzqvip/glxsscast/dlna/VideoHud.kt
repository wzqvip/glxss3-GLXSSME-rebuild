package com.wzqvip.glxsscast.dlna

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.os.BatteryManager
import android.os.SystemClock
import com.wzqvip.glxsscast.lcd.LcdProtocol
import com.wzqvip.glxsscast.settings.Prefs
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/** 眼镜画面上常驻的一小行字，手机投屏和视频投屏共用。内容不变就不重画。 */
data class VideoHud(val text: String, val corner: Int, val size: Int, val alphaPct: Int) {
    companion object {
        /** 显示哪些内容：位掩码 */
        const val CLOCK = 1
        const val REMAIN = 2
        const val BATTERY = 4
        const val VOLTAGE = 8
        const val LUX = 16
        const val LEVEL = 32
        /** 需要眼镜传感器（HID）的内容 */
        const val SENSOR_ITEMS = LUX or LEVEL
        val ITEMS = listOf(CLOCK to "时间", REMAIN to "剩余", BATTERY to "电量", VOLTAGE to "电压", LUX to "光照", LEVEL to "水平")
        val CORNERS = listOf("右上", "左上", "右下", "左下")
        val SIZES = listOf("小", "中", "大")
        val ALPHAS = listOf(40, 70, 100)
        private val PX = floatArrayOf(17f, 24f, 34f)

        /** 眼镜传感器超过这么久没更新就不显示，免得拿旧数据充数 */
        private const val STALE_MS = 4000L

        private class Pose(val pitch: Float, val roll: Float, val lux: Int, val at: Long)

        @Volatile private var pose: Pose? = null

        /** 眼镜 HID 每来一份姿态 / 光照就调用（线程不定） */
        fun pushPose(pitch: Float, roll: Float, lux: Int) {
            pose = Pose(pitch, roll, lux, SystemClock.elapsedRealtime())
        }

        /** 按用户设置取当前内容；null = 不显示。[remainMs] 只有视频投屏才有 */
        fun current(c: Context, remainMs: Long?): VideoHud? {
            val p = Prefs.get(c)
            val items = p.hudItems
            if (items == 0) return null
            val bat = if (items and (BATTERY or VOLTAGE) == 0) null
            else c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val s = pose?.takeIf { SystemClock.elapsedRealtime() - it.at < STALE_MS }
            val text = text(
                items, SimpleDateFormat("HH:mm", Locale.US).format(Date()), remainMs,
                bat?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1, bat?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0,
                s?.lux ?: -1, s?.pitch, s?.roll
            )
            return if (text.isEmpty()) null else VideoHud(text, p.hudCorner, p.hudSize, p.hudAlpha)
        }

        fun text(
            items: Int, clock: String, remainMs: Long?, battery: Int, milliVolt: Int,
            lux: Int = -1, pitch: Float? = null, roll: Float? = null
        ): String = buildList {
            if (items and LEVEL != 0 && pitch != null && roll != null) {
                add(String.format(Locale.US, "↕%+d° ↔%+d°", pitch.roundToInt(), roll.roundToInt()))
            }
            if (items and LUX != 0 && lux >= 0) add("${lux}lx")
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

    /** [bottom] = 底部可用区域的下沿（进度条显示时要让开它）。返回画到的范围 */
    fun draw(c: Canvas, bottom: Float): Rect {
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        var px = PX[size.coerceIn(PX.indices)]
        p.textSize = px
        // 选的内容太多时缩小字号，保证一行放得下
        val room = LcdProtocol.WIDTH - 24f
        val full = p.measureText(text)
        if (full > room) {
            px *= room / full
            p.textSize = px
        }
        val left = corner == 1 || corner == 3
        val x = if (left) 12f else LcdProtocol.WIDTH - 12f
        // 「小」正好落在 16:9 视频上下 20 像素的黑边里，不挡画面
        val pad = if (size == 0) 0f else 8f
        val y = if (corner < 2) pad + px * 0.95f else bottom - pad - px * 0.22f
        val width = p.measureText(text)
        p.textAlign = if (left) Paint.Align.LEFT else Paint.Align.RIGHT
        // 描边：亮画面上也读得清
        p.style = Paint.Style.STROKE
        p.strokeWidth = 3f
        p.color = Color.argb(180 * alphaPct / 100, 0, 0, 0)
        c.drawText(text, x, y, p)
        p.style = Paint.Style.FILL
        p.color = Color.argb(255 * alphaPct / 100, 245, 249, 255)
        c.drawText(text, x, y, p)
        val x0 = if (left) x else x - width
        return Rect((x0 - 4).toInt(), (y - px * 1.1f).toInt(), (x0 + width + 5).toInt(), (y + px * 0.35f + 2).toInt()).apply {
            if (!intersect(0, 0, LcdProtocol.WIDTH, LcdProtocol.HEIGHT)) setEmpty()
        }
    }
}
