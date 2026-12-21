package com.wzqvip.glxsscast.uvc

import android.os.SystemClock
import com.wzqvip.glxsscast.cast.CastService
import com.wzqvip.glxsscast.diag.Oplog
import com.wzqvip.glxsscast.lcd.LcdControl
import com.wzqvip.glxsscast.lcd.LcdProtocol
import com.wzqvip.glxsscast.usb.UsbLink
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 摄像头画面 → 眼镜 LCD。
 *
 * [CameraGl] 把每帧画到 640×400 pbuffer 并 `glReadPixels` 成 RGBA，回调 [onRgba]；
 * 这里拷进「16 B 头 + 1 MB 净荷」的 USB 帧，交给自己的发送线程 `bulkTransfer`。
 * 上一帧还没发完就丢掉新帧（不排队），GL 线程和收流线程都不会被 USB 拖住。
 *
 * 和手机投屏（[CastService]）互斥：投屏在跑时这里不发帧，投屏优先。
 */
class CameraLcdOut(private val usb: UsbLink) : CameraGl.RgbaSink {

    companion object {
        /** 眼镜刷新上限：留 USB 带宽给摄像头 bulk IN（1 MB/帧 × 25 = 25 MB/s） */
        private const val MIN_INTERVAL_MS = 40L
        /**
         * 摄像头 ≥ 720p 时眼镜降到 ~15 fps：720p YV12 一帧 1.38 MB，25 fps 就是 35 MB/s，
         * 再加 LCD 20 fps × 1 MB，USB 2.0 bulk 吃不下（实测摄像头被拖到 18.7 fps）。
         */
        private const val MIN_INTERVAL_HIRES_MS = 66L
        private const val FAIL_LIMIT = 10
    }

    private val frame = ByteArray(LcdProtocol.HEADER_SIZE + LcdProtocol.PAYLOAD_SIZE).also {
        val hdr = LcdProtocol.frame(ByteArray(LcdProtocol.PAYLOAD_SIZE))
        System.arraycopy(hdr, 0, it, 0, LcdProtocol.HEADER_SIZE)
    }
    private val sending = AtomicBoolean(false)
    private val lock = Object()
    @Volatile private var running = false
    @Volatile private var hasFrame = false
    private var sender: Thread? = null
    private var lastAt = 0L

    @Volatile var framesSent = 0L; private set
    @Volatile var framesSkipped = 0L; private set
    @Volatile var failStreak = 0; private set
    @Volatile var lastError: String? = null; private set
    val isRunning: Boolean get() = running

    /** 点亮屏幕、切投屏显示模式、起发送线程 */
    fun start(): Boolean {
        if (running) return true
        val c = usb.connection ?: run {
            lastError = "USB 未连接"
            return false
        }
        val on = LcdControl.setScreenOn(c, true)
        val mode = LcdControl.setDisplayMode(c, 2)
        Oplog.logf("UVCLCD", "start screenOn=%b displayMode2=%b", on, mode)
        failStreak = 0
        lastError = null
        running = true
        sender = Thread({ sendLoop() }, "uvc-lcd").apply {
            isDaemon = true
            start()
        }
        return true
    }

    fun stop() {
        if (!running) return
        running = false
        synchronized(lock) { lock.notifyAll() }
        try {
            sender?.join(1500)
        } catch (_: InterruptedException) {
        }
        sender = null
        // 投屏没在用屏的话，切回待机显示模式
        if (!CastService.running) {
            usb.connection?.let { LcdControl.setDisplayMode(it, 1) }
        }
        Oplog.logf("UVCLCD", "stop sent=%d skipped=%d", framesSent, framesSkipped)
    }

    /** 摄像头当前每帧像素数（[wantsFrame] 时更新），决定眼镜刷新上限 */
    @Volatile var sourcePixels = 0

    /** GL 线程：到时间且上一帧发完了才要（否则连读回都省掉） */
    override fun wantsFrame(srcW: Int, srcH: Int): Boolean {
        if (!running || CastService.running) return false
        sourcePixels = srcW * srcH
        val minGap = if (sourcePixels >= 1280 * 720) MIN_INTERVAL_HIRES_MS else MIN_INTERVAL_MS
        if (SystemClock.elapsedRealtime() - lastAt < minGap) return false
        if (sending.get()) {
            framesSkipped++
            return false
        }
        return true
    }

    /** GL 线程：拷一份帧，通知发送线程 */
    override fun onRgba(buf: ByteBuffer, width: Int, height: Int) {
        if (!running || CastService.running) return
        if (width != LcdProtocol.WIDTH || height != LcdProtocol.HEIGHT) return
        if (!sending.compareAndSet(false, true)) {
            framesSkipped++
            return
        }
        lastAt = SystemClock.elapsedRealtime()
        buf.get(frame, LcdProtocol.HEADER_SIZE, LcdProtocol.PAYLOAD_SIZE)
        synchronized(lock) {
            hasFrame = true
            lock.notifyAll()
        }
    }

    private fun sendLoop() {
        while (running) {
            synchronized(lock) {
                while (running && !hasFrame) {
                    try {
                        lock.wait(500)
                    } catch (_: InterruptedException) {
                        return
                    }
                }
                hasFrame = false
            }
            if (!running) break
            val ok = try {
                usb.isOpen && usb.sendFrame(frame)
            } catch (t: Throwable) {
                lastError = "${t.javaClass.simpleName}: ${t.message}"
                false
            }
            sending.set(false)
            if (ok) {
                framesSent++
                failStreak = 0
            } else {
                failStreak++
                if (failStreak >= FAIL_LIMIT) {
                    lastError = "连续 $failStreak 帧发送失败，已停止"
                    Oplog.logf("UVCLCD", "%s", lastError)
                    running = false
                }
            }
        }
        sending.set(false)
    }
}
