package com.wzqvip.glxsscast.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.wzqvip.glxsscast.diag.Oplog
import com.wzqvip.glxsscast.media.GallerySaver
import com.wzqvip.glxsscast.record.RecordSource
import com.wzqvip.glxsscast.record.VideoRecorder
import com.wzqvip.glxsscast.record.Yuv420
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * AI 固件下的录像，两路互不影响，可以同时录：
 * - [RecordSource.AI_SCREEN]：摄像头画面 + 识别标记；
 * - [RecordSource.AI_CAMERA]：纯摄像头画面。
 * 开始、停止、存相册都在一个后台线程里依次做，不挡视频和界面。
 */
object AiTape {
    private class Tape(val ctx: Context, val rec: VideoRecorder)

    /** 正在录的，和已录秒数 */
    val seconds = mutableStateMapOf<RecordSource, Long>()
    /** 正在开始或停止 */
    val busy = mutableStateMapOf<RecordSource, Boolean>()
    var note by mutableStateOf("")
        private set

    private val ui = android.os.Handler(android.os.Looper.getMainLooper())
    private val work = Executors.newSingleThreadScheduledExecutor { Thread(it, "AiTape").apply { isDaemon = true } }
    @Volatile private var tapes = emptyMap<RecordSource, Tape>()
    private var guard: Future<*>? = null

    private fun say(s: String) {
        Oplog.log("AI", s)
        ui.post { note = s }
    }

    /** 开始或停止其中一路 */
    fun toggle(ctx: Context, src: RecordSource) {
        if (busy[src] == true) return
        val app = ctx.applicationContext
        busy[src] = true
        work.execute {
            try { if (src in tapes) stop(src) else start(app, src) }
            catch (t: Throwable) { say("${src.label}出错：${t.message ?: t.javaClass.simpleName}") }
            finally { ui.post { busy.remove(src) } }
        }
    }

    /** AI 会话结束：还在录的都收尾并保存 */
    fun finish() = work.execute { for (s in tapes.keys) stop(s) }

    private fun start(ctx: Context, src: RecordSource) {
        VideoRecorder.stopReason(ctx)?.let { say("不能录像：$it"); return }
        val rec = VideoRecorder(ctx)
        rec.start(src, G26Ai.WIDTH, G26Ai.HEIGHT, withAudio = true)?.let { say("${src.label}启动失败：$it"); return }
        tapes = tapes + (src to Tape(ctx, rec))
        say("正在${src.label}，声音：${rec.audioNote}")
        ui.post { seconds[src] = 0 }
        if (guard == null) guard = work.scheduleWithFixedDelay(::check, 1, 1, TimeUnit.SECONDS)
    }

    private fun stop(src: RecordSource, why: String = "") {
        val t = tapes[src] ?: return
        tapes = tapes - src
        if (tapes.isEmpty()) { guard?.cancel(false); guard = null }
        t.rec.stop()
        ui.post { seconds.remove(src) }
        Oplog.log("AI", "${src.label} " + t.rec.summary())
        val f = t.rec.outputFile
        if (f == null || !f.exists() || f.length() == 0L) { say("${src.label}没有录到画面：${t.rec.lastError}"); return }
        val s = GallerySaver.publishVideo(t.ctx, f)
        val sound = if (t.rec.hasAudio) "有声音" else t.rec.audioNote.ifEmpty { "无声音" }
        say((if (why.isEmpty()) "" else "$why，已自动停止。") + "${src.label}已保存：${s?.label ?: f.absolutePath}（${t.rec.videoDurationUs / 1_000_000} 秒，$sound）")
    }

    /** 每秒一次：更新时长、到时间分段、空间或电量不够就停 */
    private fun check() = try {
        for ((src, t) in tapes) {
            val why = VideoRecorder.stopReason(t.ctx) ?: if (t.rec.isRecording) null else t.rec.lastError.ifEmpty { "录像中断" }
            if (why != null) stop(src, why)
            else if (t.rec.elapsedMs >= VideoRecorder.SEGMENT_MS) { stop(src); start(t.ctx, src) }
            else { val s = t.rec.elapsedMs / 1000; ui.post { if (src in tapes) seconds[src] = s } }
        }
    } catch (e: Throwable) {
        Oplog.logf("AI", "录像看护异常 %s: %s", e.javaClass.simpleName, e.message)
    }

    // ---- 视频线程 ----

    /** 给正在录的每一路拷一帧；标记算好后用 [commit] 交出去 */
    fun grab(i420: ByteArray): List<VideoRecorder.YuvFrame> = tapes.values.mapNotNull { it.rec.claimYuv(i420) }

    fun commit(frames: List<VideoRecorder.YuvFrame>, marks: List<Mark>) {
        for (f in frames) {
            // 画标记要几毫秒，放到录像线程里做
            if (f.owner.source == RecordSource.AI_SCREEN && marks.isNotEmpty()) {
                val p = painters.getOrPut(f.owner) { Painter() }
                f.paint = { p.paint(it, marks) }
            }
            f.owner.offerYuv(f)
        }
        if (painters.isNotEmpty() && tapes[RecordSource.AI_SCREEN] == null) painters.clear()
    }

    private val painters = HashMap<VideoRecorder, Painter>()

    private class Painter {
        private val bmp = Bitmap.createBitmap(G26Ai.WIDTH, G26Ai.HEIGHT, Bitmap.Config.ARGB_8888)
        private val px = IntArray(G26Ai.WIDTH * G26Ai.HEIGHT)
        private val pen = AiLab.pen()

        fun paint(yuv: ByteArray, marks: List<Mark>) {
            bmp.eraseColor(0)
            // 线宽和字号是按 640×360 定的，整体放大一倍
            val (a, b) = AiLab.drawMarks(Canvas(bmp).apply { scale(2f, 2f) }, marks, G26Ai.WIDTH / 2, G26Ai.HEIGHT / 2, 0, pen)
            val from = (a * 2).coerceIn(0, G26Ai.HEIGHT)
            val to = (b * 2 + 2).coerceIn(0, G26Ai.HEIGHT)
            if (to <= from) return
            bmp.getPixels(px, from * G26Ai.WIDTH, G26Ai.WIDTH, 0, from, G26Ai.WIDTH, to - from)
            Yuv420.overlay(px, yuv, G26Ai.WIDTH, G26Ai.HEIGHT, from, to)
        }
    }
}
