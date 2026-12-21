package com.wzqvip.glxsscast.uvc

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.util.Log
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.wzqvip.glxsscast.diag.Oplog

/**
 * Compose 侧的 UVC 预览零件（GPU 管线）：
 *
 * ```kotlin
 * val camera = rememberUvcCamera()      // 自带 CameraGl：camera.gl
 * UvcPreview(camera, Modifier.fillMaxWidth())
 * // 拍照：camera.snapshotBitmap() → GallerySaver.savePhoto(...)
 * // 录像：VideoRecorder.start(..., surfaceSink = { s, pts -> camera.gl?.setEncoder(s, pts) })
 * // 眼镜：camera.gl?.setLcdSink(CameraLcdOut(usb))
 * ```
 */

private const val TAG = "UvcPreview"

/** 创建一个跟随 Composable 生命周期自动释放的 [UvcCamera]，并挂上 [CameraGl] */
@Composable
fun rememberUvcCamera(): UvcCamera {
    val ctx = LocalContext.current
    // GL 必须在第一次组合时就挂上：UvcPreview 按 camera.gl 是否为 null 选 SurfaceView / TextureView，
    // 放到 DisposableEffect 里会晚一帧，结果永远选成 TextureView（每帧触发整页重绘）。
    val camera = remember {
        UvcCamera(ctx.applicationContext).also { cam ->
            val gl = try {
                CameraGl()
            } catch (t: Throwable) {
                // GL 起不来就退回 CPU 转换（旧路径仍然完整）
                Oplog.logf("UVCGL", "init 失败，退回 CPU：%s", t.message)
                null
            }
            if (gl != null && !gl.ready) {
                Oplog.logf("UVCGL", "init 未就绪，退回 CPU：%s", gl.lastError)
                gl.release()
            }
            cam.gl = gl?.takeIf { it.ready }
        }
    }
    DisposableEffect(camera) {
        val gl = camera.gl
        onDispose {
            camera.close()
            camera.gl = null
            gl?.release()
        }
    }
    return camera
}

/**
 * 实时预览：TextureView 的 Surface 交给 [CameraGl]，GPU 直接画，不走 Bitmap。
 * 没有 GL（初始化失败）时退回旧的 Bitmap 方式，画在同一个 TextureView 上。
 *
 * @param onError 收流侧上报的错误（例如设备在发无效 UVC 数据 → 固件状态异常）
 */
@Composable
fun UvcPreview(
    camera: UvcCamera,
    modifier: Modifier = Modifier.fillMaxWidth(),
    /** 仅该预览的 180° 翻转（独立于投屏/测试图，默认关）。 */
    flip180: Boolean = false,
    onError: (String) -> Unit = {}
) {
    val errorSink = rememberUpdatedState(onError)
    val flip = rememberUpdatedState(flip180)
    val holder = remember { arrayOfNulls<TextureView>(1) }

    DisposableEffect(camera) {
        val l = object : UvcCamera.Listener {
            // 只在 CPU 回退模式下才会收到 Bitmap
            override fun onFrame(bitmap: Bitmap, frameBytes: Int, fps: Float) {
                if (camera.gl != null) return
                val tv = holder[0] ?: return
                drawBitmap(tv, bitmap, flip.value)
            }

            override fun onError(message: String) {
                Log.w(TAG, message)
                errorSink.value(message)
            }
        }
        camera.listener = l
        onDispose {
            if (camera.listener === l) camera.listener = null
        }
    }

    camera.gl?.previewFlip180 = flip180

    // GL 模式用 SurfaceView：帧直接交给 SurfaceFlinger 合成，不会每帧触发 View 树重绘
    // （TextureView 实测让主线程 + RenderThread 多吃 ~30% CPU）；CPU 回退模式仍用 TextureView。
    if (camera.gl != null) {
        AndroidView(
            factory = { c ->
                android.view.SurfaceView(c).apply {
                    this.holder.addCallback(object : android.view.SurfaceHolder.Callback {
                        override fun surfaceCreated(h: android.view.SurfaceHolder) {
                            camera.gl?.setPreview(h.surface)
                        }

                        override fun surfaceChanged(h: android.view.SurfaceHolder, f: Int, w: Int, hh: Int) {
                            camera.gl?.setPreview(h.surface)
                        }

                        override fun surfaceDestroyed(h: android.view.SurfaceHolder) {
                            // 同步解绑：返回后 GL 不再引用这个 Surface
                            camera.gl?.setPreview(null)
                        }
                    })
                }
            },
            modifier = modifier
        )
        return
    }

    AndroidView(
        factory = { c ->
            TextureView(c).apply {
                holder[0] = this
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    private var surface: Surface? = null

                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                        val s = Surface(st)
                        surface = s
                        camera.gl?.setPreview(s)
                    }

                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit

                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        // 同步解绑：返回后 GL 不再引用这个 Surface
                        camera.gl?.setPreview(null)
                        surface?.release()
                        surface = null
                        return true
                    }

                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                }
            }
        },
        modifier = modifier,
        update = { holder[0] = it }
    )
}

/** CPU 回退：在 TextureView 上按比例画一张 Bitmap（读线程上调用） */
private fun drawBitmap(tv: TextureView, bmp: Bitmap, flip180: Boolean) {
    val canvas = try {
        tv.lockCanvas()
    } catch (t: Throwable) {
        null
    } ?: return
    try {
        canvas.drawColor(android.graphics.Color.BLACK)
        val sw = bmp.width.toFloat()
        val sh = bmp.height.toFloat()
        val scale = minOf(canvas.width / sw, canvas.height / sh)
        val dw = sw * scale
        val dh = sh * scale
        val left = (canvas.width - dw) / 2
        val top = (canvas.height - dh) / 2
        if (flip180) canvas.rotate(180f, canvas.width / 2f, canvas.height / 2f)
        synchronized(bmp) {
            canvas.drawBitmap(bmp, null, android.graphics.RectF(left, top, left + dw, top + dh), null)
        }
    } finally {
        tv.unlockCanvasAndPost(canvas)
    }
}
