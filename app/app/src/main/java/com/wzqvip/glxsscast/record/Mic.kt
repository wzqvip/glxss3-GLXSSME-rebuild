package com.wzqvip.glxsscast.record

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.wzqvip.glxsscast.audio.AudioEnh
import java.util.concurrent.BlockingQueue

/**
 * 麦克风只打开一次，读到的 PCM 分给每一路录像。
 * 同时开两个 AudioRecord 时，G8 上第二路只能收到约三分之一的数据。
 */
internal class Mic private constructor(private val rec: AudioRecord, val rate: Int, val channels: Int, val label: String) {
    /** 读取失败的原因；非空表示已经停止 */
    @Volatile var error = ""; private set
    private val outs = ArrayList<BlockingQueue<ByteArray>>()
    @Volatile private var running = true

    private fun loop() {
        val size = AudioCapture.SAMPLES_PER_READ * 2 * channels
        val pcm = ByteArray(size)
        try {
            while (running) {
                val n = rec.read(pcm, 0, size)
                if (n < 0) { error = "麦克风读取失败 ($n)"; break }
                if (n > 0) synchronized(lock) { for (o in outs) if (!o.offer(pcm.copyOf(n))) Log.w("Mic", "queue full") }
            }
        } finally {
            runCatching { rec.stop() }
            rec.release()
            synchronized(lock) { if (live === this) live = null }
        }
    }

    /** [out] 不再要数据；没人用了就关掉麦克风 */
    fun close(out: BlockingQueue<ByteArray>) = synchronized(lock) {
        outs.removeAll { it === out }
        if (outs.isEmpty()) {
            running = false
            if (live === this) live = null
        }
    }

    companion object {
        private val lock = Any()
        private var live: Mic? = null

        /** 打开麦克风，或接到已经打开的那一个上（声道按先打开的算）。失败时抛出带原因的异常 */
        @SuppressLint("MissingPermission")
        fun open(ctx: Context, pick: MicPick, out: BlockingQueue<ByteArray>): Mic = synchronized(lock) {
            live?.takeIf { it.running && it.error.isEmpty() }?.let { it.outs += out; return it }
            val usb = AudioEnh.findUsbMic(ctx)
            // 前后麦分别在右 / 左声道，只有 USB 麦克风才分得开
            val ch = if (usb != null && pick != MicPick.MIX) 2 else 1
            val mask = if (ch == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
            var rec: AudioRecord? = null
            var rate = 0
            for (r in intArrayOf(48_000, 44_100, 16_000)) {
                val min = AudioRecord.getMinBufferSize(r, mask, AudioFormat.ENCODING_PCM_16BIT)
                if (min <= 0) continue
                val a = runCatching {
                    AudioRecord(MediaRecorder.AudioSource.MIC, r, mask, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, AudioCapture.SAMPLES_PER_READ * 2 * 4 * ch))
                }.getOrNull()
                if (a?.state == AudioRecord.STATE_INITIALIZED) { rec = a; rate = r; break }
                a?.release()
            }
            checkNotNull(rec) { "麦克风初始化失败" }
            if (usb != null) runCatching { rec.setPreferredDevice(usb.info) }
            try {
                rec.startRecording()
                check(rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "麦克风被占用" }
            } catch (t: Throwable) {
                rec.release()
                throw t
            }
            val name = runCatching { rec.routedDevice?.productName?.toString() }.getOrNull() ?: usb?.name ?: "默认麦克风"
            Mic(rec, rate, ch, name).also {
                it.outs += out
                live = it
                Thread({ it.loop() }, "mic").apply { isDaemon = true; start() }
            }
        }
    }
}
