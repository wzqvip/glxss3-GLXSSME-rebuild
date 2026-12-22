package com.wzqvip.glxsscast.diag

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import com.wzqvip.glxsscast.audio.AudioEnh
import com.wzqvip.glxsscast.lcd.LcdControl
import com.wzqvip.glxsscast.usb.UsbGate
import java.util.Locale
import kotlin.math.log10
import kotlin.math.sqrt

/** 只读探测（调试命令用），不改眼镜任何设置 */
object GlassProbe {

    /** 产品信息 + 屏幕 + 各传感器芯片属性（`0x04/05/06` 的 [1]=使能，[4..11] 或 [8..15]=芯片 ID） */
    fun identity(ctx: Context): String {
        val c = ExpHarness.ensureLink(ctx).connection ?: return "未连接眼镜"
        val sb = StringBuilder()
        val p = LcdControl.readProductInfo(c)
        sb.append(p?.detail() ?: "产品信息读取失败").append('\n')
        sb.append("屏幕: ").append(LcdControl.readStatus(c)?.describe()).append('\n')
        for ((name, op, len) in listOf(
            Triple("版本", 0x17, 24), Triple("光感", 0x04, 12), Triple("罗盘", 0x05, 12), Triple("IMU", 0x06, 16)
        )) {
            val b = ByteArray(len)
            val n = UsbGate.io("probe") { c.controlTransfer(0xA1, op, 0, 2, b, len, 1000) }
            sb.append(name).append(" rc=").append(n).append(' ')
                .append(b.joinToString("") { "%02x".format(it) }).append('\n')
        }
        return sb.toString()
    }

    /** 中断端点 0x83：[ms] 内收到多少包、间隔多大 */
    fun interruptRate(ctx: Context, ms: Long): String {
        val link = ExpHarness.ensureLink(ctx)
        link.ensureHid()
        val ep = link.hidInterruptEndpoint() ?: return "没有中断端点"
        val buf = ByteArray(64)
        val gaps = ArrayList<Long>()
        val lens = HashMap<Int, Int>()
        val t0 = SystemClock.elapsedRealtime()
        var last = t0
        var first = ""
        while (SystemClock.elapsedRealtime() - t0 < ms) {
            val n = link.readInterrupt(ep, buf, 300)
            lens.merge(n, 1, Int::plus)
            if (n > 0) {
                val now = SystemClock.elapsedRealtime()
                gaps.add(now - last); last = now
                if (first.isEmpty()) first = buf.copyOf(n).joinToString("") { "%02x".format(it) }
            }
        }
        gaps.sort()
        return "返回长度=$lens 间隔中位=${gaps.getOrNull(gaps.size / 2)}ms 最大=${gaps.lastOrNull()}ms 首包=$first"
    }

    /** 双声道录 [ms]：左右各自电平和相关系数（1.00 = 两声道一样，说明系统给的是单声道） */
    @SuppressLint("MissingPermission")
    fun stereoMic(ctx: Context, ms: Long): String {
        val rate = 44_100
        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT, rate
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) return "双声道初始化失败"
        try {
            AudioEnh.findUsbMic(ctx)?.let { rec.preferredDevice = it.info }
            rec.startRecording()
            val b = ShortArray(4096)
            var ll = 0.0; var rr = 0.0; var lr = 0.0; var n = 0L
            val t0 = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() - t0 < ms) {
                val k = rec.read(b, 0, b.size)
                if (k <= 0) break
                for (i in 0 until k - 1 step 2) {
                    val l = b[i].toDouble(); val r = b[i + 1].toDouble()
                    ll += l * l; rr += r * r; lr += l * r; n++
                }
            }
            fun db(p: Double) = 20 * log10(sqrt(p / n.coerceAtLeast(1)).coerceAtLeast(0.01) / 32768)
            return String.format(
                Locale.US, "设备=%s 左=%.1fdB 右=%.1fdB 相关=%.3f 样本=%d",
                rec.routedDevice?.productName, db(ll), db(rr), lr / sqrt(ll * rr).coerceAtLeast(1.0), n
            )
        } finally {
            runCatching { rec.stop() }
            rec.release()
        }
    }
}
