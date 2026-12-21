package com.wzqvip.glxsscast.record

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.nio.ByteBuffer

/**
 * 音视频两路共用的 [MediaMuxer]（线程安全）。
 *
 * MediaMuxer 必须在 `start()` 前把**所有**轨道 addTrack 完，而视频、音频两个编码器的
 * 输出格式到达时间不确定。所以：
 * - 两路各自 [addVideo] / [addAudio]，齐了才真正 `start()`；
 * - 未 start 时到的样本先拷一份暂存（[PENDING_MAX_BYTES] 内），start 后按到达顺序补写，
 *   不会把视频第一个关键帧丢掉（否则开头 1 s 花屏）；
 * - 音频起不来（没权限/没麦克风/编码器卡住）就 [dropAudio]，只录视频，不拖累录像。
 */
class Mux(path: String, orientationDegrees: Int, expectAudio: Boolean) {

    companion object {
        private const val TAG = "Mux"
        /** start 前暂存上限：640×480 视频 ~1 s 的量 + 音频，够等音频编码器出格式 */
        private const val PENDING_MAX_BYTES = 6 * 1024 * 1024
    }

    private class Pending(val video: Boolean, val data: ByteArray, val info: MediaCodec.BufferInfo)

    private val muxer = MediaMuxer(path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private var videoTrack = -1
    private var audioTrack = -1
    private var expectAudio = expectAudio
    private val pending = ArrayList<Pending>()
    private var pendingBytes = 0
    private var released = false

    @Volatile var started = false; private set
    @Volatile var hasAudio = false; private set
    /** 视频轨道加入的时刻（等音频超时用） */
    @Volatile var videoAddedAtMs = 0L; private set

    init {
        if (orientationDegrees != 0) muxer.setOrientationHint(orientationDegrees)
    }

    @Synchronized
    fun addVideo(format: MediaFormat) {
        if (started || videoTrack >= 0) return
        videoTrack = muxer.addTrack(format)
        videoAddedAtMs = System.currentTimeMillis()
        maybeStart()
    }

    @Synchronized
    fun addAudio(format: MediaFormat) {
        if (started || audioTrack >= 0 || !expectAudio) return
        audioTrack = muxer.addTrack(format)
        hasAudio = true
        maybeStart()
    }

    /** 不等音频了（音频失败或超时）；已 start 后调用无影响 */
    @Synchronized
    fun dropAudio() {
        if (started || audioTrack >= 0) return
        expectAudio = false
        maybeStart()
    }

    /** 是否还在等音频轨道（视频已就绪） */
    @Synchronized
    fun waitingForAudio(): Boolean = !started && videoTrack >= 0 && expectAudio && audioTrack < 0

    /** 写一个样本；未 start 时暂存。返回是否被接受（写入或暂存） */
    @Synchronized
    fun write(video: Boolean, buf: ByteBuffer, info: MediaCodec.BufferInfo): Boolean {
        if (released) return false
        val track = if (video) videoTrack else audioTrack
        if (started) {
            if (track < 0) return false
            muxer.writeSampleData(track, buf, info)
            return true
        }
        if (pendingBytes + info.size > PENDING_MAX_BYTES) return false
        val copy = ByteArray(info.size)
        val dup = buf.duplicate()
        dup.position(info.offset)
        dup.limit(info.offset + info.size)
        dup.get(copy)
        val ci = MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, info.flags) }
        pending.add(Pending(video, copy, ci))
        pendingBytes += info.size
        return true
    }

    private fun maybeStart() {
        if (started || videoTrack < 0) return
        if (expectAudio && audioTrack < 0) return
        muxer.start()
        started = true
        Log.i(TAG, "muxer started video=$videoTrack audio=$audioTrack pending=${pending.size}")
        for (p in pending) {
            val track = if (p.video) videoTrack else audioTrack
            if (track < 0) continue
            try {
                muxer.writeSampleData(track, ByteBuffer.wrap(p.data), p.info)
            } catch (t: Throwable) {
                Log.w(TAG, "flush pending failed", t)
            }
        }
        pending.clear()
        pendingBytes = 0
    }

    /**
     * 收尾。还没 start（例如音频格式一直没来）但视频已就绪时，放弃音频强制 start，
     * 把暂存的视频写进去 —— 宁可没声音也不丢录像。
     * @return 文件是否有效（muxer 曾经 start）
     */
    @Synchronized
    fun finish(): Boolean {
        if (released) return started
        if (!started && videoTrack >= 0 && audioTrack < 0) {
            expectAudio = false
            runCatching { maybeStart() }.onFailure { Log.w(TAG, "late start failed", it) }
        }
        val ok = started
        if (started) {
            runCatching { muxer.stop() }.onFailure { Log.w(TAG, "muxer.stop failed", it) }
        }
        runCatching { muxer.release() }
        released = true
        pending.clear()
        return ok
    }
}
