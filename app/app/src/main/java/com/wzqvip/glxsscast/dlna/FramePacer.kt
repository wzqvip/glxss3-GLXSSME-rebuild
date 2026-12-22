package com.wzqvip.glxsscast.dlna

import kotlin.math.abs

/**
 * 决定每个视频帧要不要上屏、什么时候上屏。纯计算，只在 GL 线程用。
 *
 * 播放器会提前最多约 50 ms 交出画面，并把时刻对齐到**手机**屏幕的刷新，对眼镜来说是抖动。
 * 这里按片源自己的时间戳（pts）排：两帧隔多久就隔多久显示，只跟踪一个缓慢变化的偏移来保持音画同步。
 */
class FramePacer {
    companion object {
        /** USB 一帧约 27 ms，间隔小于这个就送不完 */
        private const val MIN_STEP_US = 31_000L
        /** 偏差超过这个 = 拖了进度或卡顿过，重新对齐 */
        private const val RESYNC_NS = 60_000_000L
    }

    private var lastPtsUs = Long.MIN_VALUE
    private var offsetNs = Long.MIN_VALUE

    fun reset() {
        lastPtsUs = Long.MIN_VALUE
        offsetNs = Long.MIN_VALUE
    }

    /** [releaseNs] = 播放器希望的显示时刻。返回应显示的时刻（nanoTime），null = 跳过这一帧 */
    fun due(ptsUs: Long, releaseNs: Long): Long? {
        val step = ptsUs - lastPtsUs
        val continuous = lastPtsUs != Long.MIN_VALUE && step in 1..1_000_000
        // 高帧率片源：固定隔帧取，60 → 30，50 → 25。留 0.5 ms 容差给取整误差
        if (continuous && step < MIN_STEP_US - 500) return null
        lastPtsUs = ptsUs
        val raw = releaseNs - ptsUs * 1000
        offsetNs = if (!continuous || offsetNs == Long.MIN_VALUE || abs(raw - offsetNs) > RESYNC_NS) raw
        else offsetNs + (raw - offsetNs) / 32
        return ptsUs * 1000 + offsetNs
    }
}
