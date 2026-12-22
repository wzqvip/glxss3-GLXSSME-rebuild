package com.wzqvip.glxsscast.dlna

import kotlin.math.abs
import kotlin.math.roundToInt

/** 纹理坐标换算（纯计算，可单元测试） */
object LcdMath {
    /** [margin] = 采样要离画面边缘多远（纹理坐标），0 = 整个缓冲都是画面 */
    class Axis(val scale: Float, val offset: Float, val margin: Float)

    /**
     * SurfaceTexture 有裁剪时 scale = (size − 2·k) / 缓冲尺寸，k 是它多裁的像素（YUV 为 1，RGB 为 0.5）。
     * 能认出这个形式就还原成 size / 缓冲尺寸；认不出就原样返回。
     */
    fun uncrop(scale: Float, offset: Float, size: Int): Axis {
        val s = abs(scale)
        if (size < 16 || s < 0.05f || s > 0.9999f) return Axis(scale, offset, 0f)
        for (k in floatArrayOf(1f, 0.5f)) {
            val buffer = (size - 2 * k) / s
            // 解码缓冲按 8 / 16 / 32 对齐
            if (abs(buffer - buffer.roundToInt()) < 0.05f && buffer.roundToInt() % 8 == 0 && buffer >= size) {
                val full = scale * size / (size - 2 * k)
                return Axis(full, offset + (scale - full) / 2, 1f / buffer)
            }
        }
        return Axis(scale, offset, 0f)
    }
}
