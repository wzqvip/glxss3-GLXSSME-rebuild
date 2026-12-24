package com.wzqvip.glxsscast.media

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.wzqvip.glxsscast.diag.Oplog
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 把眼镜摄像头的照片/录像存进**系统相册**（照片和录像都在 `DCIM/GLXSS3`，同一个相册）。
 *
 * - Android 10+（API 29）走 MediaStore：不需要任何存储权限，相册/文件管理器立刻能看到；
 *   先以 `IS_PENDING=1` 插入、写完再置 0，写一半被杀也不会在相册里留下坏文件。
 * - Android 8/9 没有分区存储，写公共目录要 `WRITE_EXTERNAL_STORAGE`；这里不申请，
 *   退回 App 专属目录（`Android/data/<pkg>/files/...`），结果里照实写路径。
 *
 * 文件名带毫秒（`GLXSS3_yyyyMMdd_HHmmss_SSS`），同一秒内连拍不会互相覆盖。
 */
object GallerySaver {

    private const val TAG = "GallerySaver"
    const val ALBUM = "GLXSS3"

    /** 保存结果：[label] 给用户看（"相册 DCIM/GLXSS3/xxx.jpg" 或私有路径） */
    data class Saved(val uri: Uri?, val file: File?, val label: String, val bytes: Long)

    fun newName(ext: String): String =
        "GLXSS3_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date()) + "." + ext

    /**
     * 照片：JPEG（q=95）。[flip180] 与预览的「翻转 180°」一致，存下来的就是屏幕上看到的方向。
     * 不 recycle [bitmap]（调用方负责）。
     */
    fun savePhoto(ctx: Context, bitmap: Bitmap, flip180: Boolean, location: android.location.Location? = null): Saved? {
        val out = if (flip180) rotate180(bitmap) else bitmap
        try {
            val name = newName("jpg")
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(
                        MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_DCIM + "/" + ALBUM
                    )
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = insertAndWrite(
                    ctx, MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                    values, MediaStore.Images.Media.IS_PENDING, { c, u -> writeExif(c, u, location) }
                ) { os -> out.compress(Bitmap.CompressFormat.JPEG, 95, os) } ?: return null
                val size = sizeOf(ctx, uri)
                Oplog.logf("MEDIA", "photo → DCIM/%s/%s (%d B)", ALBUM, name, size)
                Saved(uri, null, "相册 DCIM/$ALBUM/$name", size)
            } else {
                val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_PICTURES), ALBUM)
                if (!dir.exists() && !dir.mkdirs()) return null
                val f = File(dir, name)
                FileOutputStream(f).use { out.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                Oplog.logf("MEDIA", "photo → %s (%d B)", f.absolutePath, f.length())
                Saved(null, f, f.absolutePath, f.length())
            }
        } catch (t: Throwable) {
            Log.e(TAG, "savePhoto failed", t)
            Oplog.logf("MEDIA", "photo 保存失败 %s: %s", t.javaClass.simpleName, t.message)
            return null
        } finally {
            if (out !== bitmap) out.recycle()
        }
    }

    /**
     * 录像：把录像器写好的私有 MP4 拷进 `DCIM/GLXSS3`，成功后删掉私有副本。
     * MediaMuxer 需要一个可 seek 的文件路径，所以录制时先落在私有目录、结束后再发布。
     * 失败时保留私有文件并返回它（不丢录像）。
     */
    fun publishVideo(ctx: Context, src: File): Saved? {
        if (!src.exists() || src.length() <= 0) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return Saved(null, src, src.absolutePath, src.length())
        }
        val name = newName("mp4")
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(
                    MediaStore.Video.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_DCIM + "/" + ALBUM
                )
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = insertAndWrite(
                ctx, MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                values, MediaStore.Video.Media.IS_PENDING
            ) { os -> src.inputStream().use { it.copyTo(os, 256 * 1024) } }
            if (uri == null) {
                Saved(null, src, src.absolutePath, src.length())
            } else {
                val size = src.length()
                src.delete()
                Oplog.logf("MEDIA", "video → DCIM/%s/%s (%d B)", ALBUM, name, size)
                Saved(uri, null, "相册 DCIM/$ALBUM/$name", size)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "publishVideo failed", t)
            Oplog.logf("MEDIA", "video 发布失败 %s: %s（保留 %s）", t.javaClass.simpleName, t.message, src)
            Saved(null, src, src.absolutePath, src.length())
        }
    }

    private fun insertAndWrite(
        ctx: Context,
        collection: Uri,
        values: ContentValues,
        pendingKey: String,
        after: (Context, Uri) -> Unit = { _, _ -> },
        write: (java.io.OutputStream) -> Unit
    ): Uri? {
        val cr = ctx.contentResolver
        val uri = cr.insert(collection, values) ?: return null
        try {
            val os = cr.openOutputStream(uri) ?: throw IllegalStateException("openOutputStream null")
            os.use(write)
            after(ctx, uri)
            cr.update(uri, ContentValues().apply { put(pendingKey, 0) }, null, null)
            return uri
        } catch (t: Throwable) {
            // 写失败：删掉 pending 条目，相册里不留坏文件
            runCatching { cr.delete(uri, null, null) }
            throw t
        }
    }

    /** 写拍摄时间（没有的话相册按时间排序会放错位置）和 GPS 坐标 */
    private fun writeExif(ctx: Context, uri: Uri, location: android.location.Location?) {
        try {
            ctx.contentResolver.openFileDescriptor(uri, "rw")?.use {
                val exif = android.media.ExifInterface(it.fileDescriptor)
                val now = Date()
                val time = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(now)
                exif.setAttribute(android.media.ExifInterface.TAG_DATETIME, time)
                exif.setAttribute(android.media.ExifInterface.TAG_DATETIME_ORIGINAL, time)
                exif.setAttribute("OffsetTimeOriginal", SimpleDateFormat("XXX", Locale.US).format(now))
                exif.setAttribute(android.media.ExifInterface.TAG_MODEL, "GLXSS3")
                location?.let { l -> writeGps(exif, l) }
                exif.saveAttributes()
            }
        } catch (t: Throwable) {
            Oplog.logf("MEDIA", "写照片信息失败 %s: %s", t.javaClass.simpleName, t.message)
        }
    }

    private fun writeGps(exif: android.media.ExifInterface, l: android.location.Location) {
        exif.setAttribute("GPSLatitude", PhotoLocation.dms(l.latitude))
        exif.setAttribute("GPSLatitudeRef", if (l.latitude >= 0) "N" else "S")
        exif.setAttribute("GPSLongitude", PhotoLocation.dms(l.longitude))
        exif.setAttribute("GPSLongitudeRef", if (l.longitude >= 0) "E" else "W")
        if (l.hasAltitude()) {
            exif.setAttribute("GPSAltitude", "${Math.round(Math.abs(l.altitude) * 100)}/100")
            exif.setAttribute("GPSAltitudeRef", if (l.altitude >= 0) "0" else "1")
        }
    }

    /** 本 App 最近存的一张照片或一段录像，及其类型；没有就返回 null */
    fun latest(ctx: Context): Pair<Uri, String>? = listOf(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "image/jpeg",
        MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "video/mp4"
    ).mapNotNull { (base, mime) ->
        try {
            ctx.contentResolver.query(
                base, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_ADDED),
                MediaStore.MediaColumns.DISPLAY_NAME + " LIKE 'GLXSS3\\_%' ESCAPE '\\'", null,
                MediaStore.MediaColumns.DATE_ADDED + " DESC"
            )?.use { c ->
                if (c.moveToFirst()) Triple(android.content.ContentUris.withAppendedId(base, c.getLong(0)), mime, c.getLong(1)) else null
            }
        } catch (t: Throwable) {
            Oplog.logf("MEDIA", "查最近照片失败 %s: %s", t.javaClass.simpleName, t.message)
            null
        }
    }.maxByOrNull { it.third }?.let { it.first to it.second }

    private fun sizeOf(ctx: Context, uri: Uri): Long = try {
        ctx.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0L
    } catch (_: Throwable) {
        0L
    }

    private fun rotate180(b: Bitmap): Bitmap {
        val m = Matrix().apply { postRotate(180f) }
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, false)
    }
}
