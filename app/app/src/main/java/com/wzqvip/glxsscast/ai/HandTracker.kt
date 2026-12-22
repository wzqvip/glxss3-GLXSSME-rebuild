package com.wzqvip.glxsscast.ai

import android.content.Context
import android.graphics.Bitmap
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer
import com.wzqvip.glxsscast.diag.Oplog

/** 手势和手指关节：MediaPipe，在手机上算。只支持 64 位 ARM（安装包只带了这一种库） */
class HandTracker(ctx: Context, private val count: Int = 2, useGpu: Boolean = true) : AutoCloseable {
    /** 21 个关节，坐标 0–1；[gesture] 为空表示不是已知手势 */
    class Hand(val x: FloatArray, val y: FloatArray, val gesture: String, val score: Float)

    /** 正在用 GPU */
    val gpu: Boolean
    private val rec: GestureRecognizer

    init {
        var g = useGpu
        rec = try {
            create(ctx, g)
        } catch (e: RuntimeException) {
            if (!g) throw e
            Oplog.logf("AI", "手势不能用 GPU，改用 CPU：%s", e.message)
            g = false
            create(ctx, false)
        }
        gpu = g
    }

    private fun create(ctx: Context, gpu: Boolean) = GestureRecognizer.createFromOptions(
        ctx,
        GestureRecognizer.GestureRecognizerOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).setDelegate(if (gpu) Delegate.GPU else Delegate.CPU).build())
            .setRunningMode(RunningMode.VIDEO)
            .setNumHands(count)
            .build()
    )
    private var last = 0L

    fun track(bmp: Bitmap): List<Hand> {
        // 时间戳必须递增
        last = maxOf(last + 1, android.os.SystemClock.uptimeMillis())
        val r = rec.recognizeForVideo(BitmapImageBuilder(bmp).build(), last)
        return r.landmarks().mapIndexed { i, p ->
            val g = r.gestures().getOrNull(i)?.firstOrNull()
            Hand(
                FloatArray(p.size) { p[it].x() }, FloatArray(p.size) { p[it].y() },
                NAMES[g?.categoryName()] ?: "", g?.score() ?: 0f
            )
        }
    }

    override fun close() = rec.close()

    companion object {
        private const val MODEL = "gesture_recognizer.task"
        val supported get() = "arm64-v8a" in android.os.Build.SUPPORTED_ABIS
        private val NAMES = mapOf(
            "Closed_Fist" to "握拳", "Open_Palm" to "张开手掌", "Pointing_Up" to "食指向上", "Thumb_Down" to "倒拇指",
            "Thumb_Up" to "竖拇指", "Victory" to "比 V", "ILoveYou" to "我爱你"
        )
        val BONES = listOf(
            0 to 1, 1 to 2, 2 to 3, 3 to 4, 0 to 5, 5 to 6, 6 to 7, 7 to 8, 5 to 9, 9 to 10, 10 to 11, 11 to 12,
            9 to 13, 13 to 14, 14 to 15, 15 to 16, 13 to 17, 0 to 17, 17 to 18, 18 to 19, 19 to 20
        )
    }
}
