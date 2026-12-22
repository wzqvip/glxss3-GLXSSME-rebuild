package com.wzqvip.glxsscast.cast

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Process
import com.wzqvip.glxsscast.diag.Oplog

/**
 * 投屏授权弹窗。
 *
 * - 普通投屏：Android 14 起可以直接指定整个屏幕，弹窗里不再有「单个应用 / 整个屏幕」，只剩点「开始」。
 * - 完全不弹：系统权限 PROJECT_MEDIA 设为 allow 后，系统跳过弹窗并直接给整个屏幕。只有 root / adb 能设。
 * - AA 投屏必须选「单个应用」（否则息屏遮罩会被抓进去），而免弹窗会跳过选择，所以那一次要先临时收回。
 */
object CastConsent {
    fun intent(pm: MediaProjectionManager, singleApp: Boolean): Intent =
        if (Build.VERSION.SDK_INT >= 34 && !singleApp) {
            pm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            pm.createScreenCaptureIntent()
        }

    @Suppress("DEPRECATION")
    fun isSkipped(c: Context): Boolean = try {
        c.getSystemService(AppOpsManager::class.java)
            .checkOpNoThrow("android:project_media", Process.myUid(), c.packageName) == AppOpsManager.MODE_ALLOWED
    } catch (_: Throwable) {
        false
    }

    /** 开 / 关免弹窗（要 root，会阻塞，别在主线程调）。返回是否已是想要的状态。 */
    fun setSkipped(c: Context, on: Boolean): Boolean {
        if (isSkipped(c) == on) return true
        val r = BacklightIo.exec("cmd appops set ${c.packageName} PROJECT_MEDIA ${if (on) "allow" else "default"}")
        val ok = isSkipped(c) == on
        Oplog.logf("CAST", "免确认投屏 → %b ok=%b %s", on, ok, r?.second ?: "无 root")
        return ok
    }
}
