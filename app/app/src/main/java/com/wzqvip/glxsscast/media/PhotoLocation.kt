package com.wzqvip.glxsscast.media

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import com.wzqvip.glxsscast.diag.Oplog
import kotlin.math.abs
import kotlin.math.roundToLong

/** 照片定位：摄像头开着时在前台更新手机位置，拍照时写进 EXIF（WGS-84）。位置只写进照片，不上传。 */
object PhotoLocation {
    val PERMISSIONS = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    private const val MAX_AGE_MS = 5 * 60_000L
    /** 新位置比旧的差很多时，旧的在这段时间内仍优先 */
    private const val KEEP_BETTER_MS = 20_000L

    @Volatile private var best: Location? = null
    private var listener: LocationListener? = null

    fun granted(ctx: Context) = PERMISSIONS.any { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    @SuppressLint("MissingPermission")
    fun start(ctx: Context) {
        if (listener != null || !granted(ctx)) return
        val lm = ctx.getSystemService(LocationManager::class.java) ?: return
        // Android 10 及以下会回调另外三个方法，不实现会崩
        val l = object : LocationListener {
            override fun onLocationChanged(l: Location) = offer(l)
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(p: String?, s: Int, e: Bundle?) = Unit
            override fun onProviderEnabled(p: String) = Unit
            override fun onProviderDisabled(p: String) = Unit
        }
        listener = l
        for (p in lm.allProviders) {
            if (p == LocationManager.PASSIVE_PROVIDER) continue
            // 只给了大概位置权限时 GPS 会抛 SecurityException，跳过即可
            try {
                lm.getLastKnownLocation(p)?.let(::offer)
                lm.requestLocationUpdates(p, 3000L, 0f, l, Looper.getMainLooper())
            } catch (t: Throwable) {
                Oplog.logf("GPS", "%s 不可用：%s", p, t.javaClass.simpleName)
            }
        }
    }

    fun stop(ctx: Context) {
        val l = listener ?: return
        listener = null
        runCatching { ctx.getSystemService(LocationManager::class.java)?.removeUpdates(l) }
    }

    private fun offer(l: Location) {
        val old = best
        if (old == null || l.accuracy <= old.accuracy * 1.5f ||
            l.elapsedRealtimeNanos - old.elapsedRealtimeNanos > KEEP_BETTER_MS * 1_000_000
        ) best = l
    }

    /** 5 分钟内的位置，没有就返回 null（宁可不写，也不写旧地点） */
    fun current(): Location? = best?.takeIf {
        SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos < MAX_AGE_MS * 1_000_000
    }

    /** EXIF 的度分秒有理数，例如 39.9 → "39/1,54/1,0/10000" */
    fun dms(value: Double): String {
        val total = (abs(value) * 3600 * 10000).roundToLong()
        return "${total / 36_000_000}/1,${total / 600_000 % 60}/1,${total % 600_000}/10000"
    }
}
