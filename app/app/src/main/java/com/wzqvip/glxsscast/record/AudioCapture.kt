package com.wzqvip.glxsscast.record

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Log
import com.wzqvip.glxsscast.audio.AudioEnh

/**
 * 录像的音轨：眼镜麦克风（UAC）→ PCM 16 bit → AAC-LC → [Mux]。
 *
 * - 优先 [AudioRecord.setPreferredDevice] 到 USB 麦克风（眼镜），没有就用系统默认麦克风；
 * - 时间戳和视频同一个时钟（[nowUs]），首块 PCM 的读取时刻 + 已采样本数 / 采样率；
 * - 任何一步失败都只影响音轨：调用方 [Mux.dropAudio] 后照常录视频。
 */
class AudioCapture(
    private val ctx: Context,
    private val mux: Mux,
    private val pick: MicPick = MicPick.MIX,
    private val nowUs: () -> Long
) {
    companion object {
        private const val TAG = "AudioCapture"
        private const val MIME = MediaFormat.MIMETYPE_AUDIO_AAC
        private const val BITRATE = 96_000
        /** AAC 一帧 1024 个采样 */
        private const val SAMPLES_PER_READ = 1024
    }

    @Volatile var info = ""; private set
    @Volatile var error = ""; private set

    private var record: AudioRecord? = null
    private var codec: MediaCodec? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    private var sampleRate = 0
    /** 实际采集 / 编码的声道数 */
    private var inCh = 1
    private var outCh = 1

    /** 打开麦克风与 AAC 编码器并启动采集线程；失败返回 false（[error] 有原因） */
    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            error = "没有录音权限"
            return false
        }
        val usbMic = AudioEnh.findUsbMic(ctx)
        // 前后麦分别在右 / 左声道，只有 USB 麦克风才分得开
        inCh = if (usbMic != null && pick != MicPick.MIX) 2 else 1
        outCh = if (inCh == 2 && pick == MicPick.STEREO) 2 else 1
        val mask = if (inCh == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        var rec: AudioRecord? = null
        for (rate in intArrayOf(48_000, 44_100, 16_000)) {
            val min = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) continue
            val r = try {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC, rate, mask,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(min, SAMPLES_PER_READ * 2 * 4 * inCh)
                )
            } catch (t: Throwable) {
                Log.w(TAG, "AudioRecord($rate) failed", t)
                null
            }
            if (r != null && r.state == AudioRecord.STATE_INITIALIZED) {
                rec = r
                sampleRate = rate
                break
            }
            r?.release()
        }
        if (rec == null) {
            error = "麦克风初始化失败"
            return false
        }
        if (usbMic != null) runCatching { rec.setPreferredDevice(usbMic.info) }

        val fmt = MediaFormat.createAudioFormat(MIME, sampleRate, outCh).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, if (outCh == 2) BITRATE * 3 / 2 else BITRATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, SAMPLES_PER_READ * 2 * 2 * outCh)
        }
        val c = try {
            MediaCodec.createEncoderByType(MIME).also {
                it.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                it.start()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "AAC encoder failed", t)
            rec.release()
            error = "AAC 编码器启动失败: ${t.message}"
            return false
        }
        try {
            rec.startRecording()
        } catch (t: Throwable) {
            runCatching { c.stop() }
            c.release()
            rec.release()
            error = "麦克风启动失败: ${t.message}"
            return false
        }
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            runCatching { c.stop() }
            c.release()
            rec.release()
            error = "麦克风被占用"
            return false
        }
        record = rec
        codec = c
        val routed = runCatching { rec.routedDevice?.productName?.toString() }.getOrNull()
        info = "${routed ?: usbMic?.name ?: "默认麦克风"} · $sampleRate Hz" +
            if (inCh == 2) " · ${pick.label}" else ""
        running = true
        thread = Thread({ loop(rec, c) }, "rec-audio").apply { isDaemon = true; start() }
        return true
    }

    /** 停止并等编码器把尾巴写完（≤ ~1.5 s） */
    fun stop() {
        running = false
        thread?.let { runCatching { it.join(2000) } }
        thread = null
    }

    private fun loop(rec: AudioRecord, c: MediaCodec) {
        val pcm = ByteArray(SAMPLES_PER_READ * 2 * inCh)
        val bufInfo = MediaCodec.BufferInfo()
        var basePts = -1L
        var samples = 0L
        try {
            while (running) {
                var n = rec.read(pcm, 0, pcm.size)
                if (n < 0) {
                    error = "麦克风读取失败 ($n)"
                    break
                }
                if (n == 0) continue
                if (basePts < 0) basePts = (nowUs() - samples * 1_000_000L / sampleRate).coerceAtLeast(0)
                val pts = basePts + samples * 1_000_000L / sampleRate
                if (inCh == 2 && outCh == 1) n = pickChannel(pcm, n, pick == MicPick.FRONT)
                samples += n / (2 * outCh)
                val idx = c.dequeueInputBuffer(10_000)
                if (idx >= 0) {
                    val ib = c.getInputBuffer(idx)
                    if (ib != null) {
                        ib.clear()
                        val len = minOf(n, ib.remaining())
                        ib.put(pcm, 0, len)
                        c.queueInputBuffer(idx, 0, len, pts, 0)
                    } else {
                        c.queueInputBuffer(idx, 0, 0, pts, 0)
                    }
                }
                drain(c, bufInfo, 0)
            }
            // 收尾：EOS + 把剩下的输出写完
            val idx = c.dequeueInputBuffer(100_000)
            if (idx >= 0) {
                val pts = if (basePts < 0) 0 else basePts + samples * 1_000_000L / sampleRate
                c.queueInputBuffer(idx, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            val deadline = System.currentTimeMillis() + 1000
            while (System.currentTimeMillis() < deadline) {
                if (drain(c, bufInfo, 10_000)) break
            }
        } catch (t: Throwable) {
            Log.w(TAG, "audio loop failed", t)
            error = "音频异常: ${t.message}"
        } finally {
            runCatching { rec.stop() }
            rec.release()
            runCatching { c.stop() }
            c.release()
            record = null
            codec = null
        }
    }

    /** @return 是否收到 EOS */
    private fun drain(c: MediaCodec, bi: MediaCodec.BufferInfo, timeoutUs: Long): Boolean {
        while (true) {
            val idx = c.dequeueOutputBuffer(bi, timeoutUs)
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> mux.addAudio(c.outputFormat)
                idx >= 0 -> {
                    val buf = c.getOutputBuffer(idx)
                    if (bi.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) bi.size = 0
                    if (buf != null && bi.size > 0) {
                        runCatching { mux.write(false, buf, bi) }
                    }
                    c.releaseOutputBuffer(idx, false)
                    if (bi.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                }
                else -> return false
            }
        }
    }
}
