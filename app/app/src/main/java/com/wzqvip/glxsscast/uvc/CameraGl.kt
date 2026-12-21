package com.wzqvip.glxsscast.uvc

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.wzqvip.glxsscast.diag.Oplog
import com.wzqvip.glxsscast.lcd.LcdProtocol
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 摄像头 GPU 管线（参考原厂 libUVCCamera + RendererHolder 的做法，见 docs/vendor-camera-pipeline.md §3）。
 *
 * ```
 * UVC 读线程 ── YV12/I420 原始帧 ──► submit()  （拷进 direct buffer，GL 忙就丢帧，不阻塞收流）
 *                                      │
 *                     uvc-gl 线程：Y/U/V 三张 LUMINANCE 纹理 → 着色器 BT.601 full range → RGB
 *                                      ├─► 手机预览 Surface（TextureView）
 *                                      ├─► 录像编码器输入 Surface（MediaCodec，带 PTS）
 *                                      └─► 640×400 pbuffer → glReadPixels → 眼镜 LCD（RGBA）
 * ```
 *
 * 所有 GL/EGL 调用都在 uvc-gl 线程上；对外方法线程安全。换 Surface 的方法是**同步**的：
 * 返回时 GL 已经不再引用旧 Surface，调用方可以立即释放它（编码器 / SurfaceTexture）。
 */
class CameraGl {

    /** 眼镜输出：每帧一份 640×400 RGBA（从上到下、R,G,B,A），在 GL 线程上回调，需尽快返回 */
    fun interface RgbaSink {
        fun onRgba(buf: ByteBuffer, width: Int, height: Int)

        /**
         * 这一帧要不要（[srcW]×[srcH] 是摄像头原始尺寸）。返回 false 就连 glReadPixels 都省掉：
         * 1 MB 读回是 GL 线程上最贵的一步。
         */
        fun wantsFrame(srcW: Int, srcH: Int): Boolean = true
    }

    companion object {
        private const val TAG = "CameraGl"
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private const val VS = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            uniform vec2 uScale;
            varying vec2 vTex;
            void main() {
                gl_Position = vec4(aPos * uScale, 0.0, 1.0);
                vTex = aTex;
            }
        """

        // BT.601 full range（与 Yuv.kt 的整数系数一致：359/256, 88/256, 183/256, 454/256）
        private const val FS = """
            precision mediump float;
            varying vec2 vTex;
            uniform sampler2D uY;
            uniform sampler2D uU;
            uniform sampler2D uV;
            void main() {
                float y = texture2D(uY, vTex).r;
                float u = texture2D(uU, vTex).r - 0.5;
                float v = texture2D(uV, vTex).r - 0.5;
                gl_FragColor = vec4(
                    y + 1.402 * v,
                    y - 0.344 * u - 0.714 * v,
                    y + 1.772 * u,
                    1.0);
            }
        """
    }

    private class Target(var surface: Surface?, var egl: EGLSurface = EGL14.EGL_NO_SURFACE)

    private val thread = HandlerThread("uvc-gl").apply { start() }
    private val handler = Handler(thread.looper)

    // ---- EGL（只在 GL 线程上访问）----
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var dummy: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private val tex = IntArray(3)
    private var texW = 0
    private var texH = 0
    private var aPos = 0
    private var aTex = 0
    private var uScale = 0
    private lateinit var quadPos: FloatBuffer
    private lateinit var quadTex: FloatBuffer

    private val preview = Target(null)
    private val encoder = Target(null)
    @Volatile private var encoderPtsNs: (() -> Long)? = null
    @Volatile private var encW = 0
    @Volatile private var encH = 0

    private var lcdSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var lcdBuf: ByteBuffer? = null
    @Volatile private var lcdSink: RgbaSink? = null
    @Volatile private var lcdW = 640
    @Volatile private var lcdH = 400
    /** 调试：暂停往预览 Surface 画（录像/眼镜不受影响） */
    @Volatile var previewPaused = false
    /** 预览 180° 翻转（同时作用于预览，不作用于录像/眼镜） */
    @Volatile var previewFlip180 = false

    // ---- 帧交接：读线程 → GL 线程 ----
    private val frameLock = Any()
    private var pending: ByteBuffer? = null
    private var pendingW = 0
    private var pendingH = 0
    private var pendingUFirst = false
    private val busy = AtomicBoolean(false)

    @Volatile var ready = false; private set
    @Volatile var lastError: String? = null; private set
    @Volatile var framesDrawn = 0L; private set
    @Volatile var framesDropped = 0L; private set
    /** 最近一次 GL 处理一帧的耗时（上传 + 所有输出） */
    @Volatile var lastDrawMs = 0L; private set
    private var statTick = 0L

    init {
        runSync { initGl() }
    }

    // ==================================================================
    // 对外
    // ==================================================================

    /**
     * 读线程调用：交一帧 YUV420 planar（YV12 = Y|V|U，I420 = Y|U|V）。
     * GL 还在画上一帧就直接丢掉这一帧（返回 false），收流线程永远不等 GPU。
     */
    fun submit(src: ByteArray, len: Int, w: Int, h: Int, uFirst: Boolean): Boolean {
        if (!ready) return false
        val need = w * h * 3 / 2
        if (len < need) return false
        if (!busy.compareAndSet(false, true)) {
            framesDropped++
            return false
        }
        synchronized(frameLock) {
            var b = pending
            if (b == null || b.capacity() < need) {
                b = ByteBuffer.allocateDirect(need)
                pending = b
            }
            b!!.clear()
            b.put(src, 0, need)
            b.flip()
            pendingW = w
            pendingH = h
            pendingUFirst = uFirst
        }
        if (!handler.post { drawPending() }) busy.set(false)
        return true
    }

    /** 设置/清除手机预览 Surface（同步） */
    fun setPreview(surface: Surface?) = runSync {
        swapTarget(preview, surface, recordable = false)
    }

    /**
     * 设置/清除录像编码器输入 Surface（同步）。
     * @param ptsNs 每帧的显示时间（纳秒，和音频同一时钟原点）
     */
    fun setEncoder(surface: Surface?, width: Int, height: Int, ptsNs: (() -> Long)?) = runSync {
        encoderPtsNs = if (surface != null) ptsNs else null
        encW = width
        encH = height
        swapTarget(encoder, surface, recordable = true)
    }

    /** 设置/清除眼镜输出（同步） */
    fun setLcdSink(sink: RgbaSink?, width: Int = 640, height: Int = 400) = runSync {
        lcdSink = null
        if (lcdSurface != EGL14.EGL_NO_SURFACE) {
            makeCurrent(dummy)
            EGL14.eglDestroySurface(display, lcdSurface)
            lcdSurface = EGL14.EGL_NO_SURFACE
        }
        if (sink != null) {
            val attrs = intArrayOf(EGL14.EGL_WIDTH, width, EGL14.EGL_HEIGHT, height, EGL14.EGL_NONE)
            lcdSurface = EGL14.eglCreatePbufferSurface(display, config, attrs, 0)
            if (lcdSurface == EGL14.EGL_NO_SURFACE) {
                lastError = "pbuffer ${width}x$height 失败 0x${Integer.toHexString(EGL14.eglGetError())}"
                Oplog.logf("UVCGL", "%s", lastError)
                return@runSync
            }
            lcdW = width
            lcdH = height
            lcdBuf = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
            lcdSink = sink
        }
    }

    fun hasLcdSink(): Boolean = lcdSink != null

    fun stats(): String = "gl drawn=$framesDrawn dropped=$framesDropped draw=${lastDrawMs}ms" +
        (if (lastError != null) " err=$lastError" else "")

    fun release() {
        runSync {
            swapTarget(preview, null, false)
            swapTarget(encoder, null, true)
            lcdSink = null
            releaseGl()
        }
        thread.quitSafely()
    }

    // ==================================================================
    // GL 线程
    // ==================================================================

    private fun runSync(block: () -> Unit) {
        if (Thread.currentThread() === thread) {
            block()
            return
        }
        val latch = CountDownLatch(1)
        val posted = handler.post {
            try {
                block()
            } catch (t: Throwable) {
                lastError = "${t.javaClass.simpleName}: ${t.message}"
                Log.e(TAG, "gl task failed", t)
                Oplog.logf("UVCGL", "任务异常 %s", lastError)
            } finally {
                latch.countDown()
            }
        }
        if (posted) {
            try {
                latch.await(3, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
            }
        }
    }

    private fun initGl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        check(EGL14.eglInitialize(display, ver, 0, ver, 1)) { "eglInitialize failed" }
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribs, 0, cfgs, 0, 1, num, 0) && num[0] > 0) {
            "eglChooseConfig failed"
        }
        config = cfgs[0]
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
        dummy = EGL14.eglCreatePbufferSurface(
            display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
        )
        makeCurrent(dummy)

        program = buildProgram(VS, FS)
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aTex = GLES20.glGetAttribLocation(program, "aTex")
        uScale = GLES20.glGetUniformLocation(program, "uScale")
        GLES20.glUseProgram(program)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uY"), 0)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uU"), 1)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uV"), 2)

        // 全屏四边形；纹理 v=0 是图像第一行（顶部），对应屏幕顶部 y=+1
        quadPos = floatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        quadTex = floatBuffer(floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f))

        GLES20.glGenTextures(3, tex, 0)
        for (t in tex) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 1)
        ready = true
        Oplog.logf(
            "UVCGL", "init EGL %d.%d %s", ver[0], ver[1],
            GLES20.glGetString(GLES20.GL_RENDERER) ?: "?"
        )
    }

    private fun releaseGl() {
        ready = false
        if (display == EGL14.EGL_NO_DISPLAY) return
        makeCurrent(dummy)
        if (program != 0) GLES20.glDeleteProgram(program)
        GLES20.glDeleteTextures(3, tex, 0)
        if (lcdSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, lcdSurface)
        lcdSurface = EGL14.EGL_NO_SURFACE
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (dummy != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, dummy)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
        EGL14.eglTerminate(display)
        display = EGL14.EGL_NO_DISPLAY
        context = EGL14.EGL_NO_CONTEXT
        Oplog.log("UVCGL", "released")
    }

    private fun swapTarget(t: Target, surface: Surface?, recordable: Boolean) {
        if (display == EGL14.EGL_NO_DISPLAY) return
        if (t.egl != EGL14.EGL_NO_SURFACE) {
            makeCurrent(dummy)
            EGL14.eglDestroySurface(display, t.egl)
            t.egl = EGL14.EGL_NO_SURFACE
        }
        t.surface = surface
        if (surface != null && surface.isValid) {
            t.egl = EGL14.eglCreateWindowSurface(
                display, config, surface, intArrayOf(EGL14.EGL_NONE), 0
            )
            if (t.egl == EGL14.EGL_NO_SURFACE) {
                lastError = "eglCreateWindowSurface 失败 0x${Integer.toHexString(EGL14.eglGetError())}" +
                    (if (recordable) "（编码器）" else "（预览）")
                Oplog.logf("UVCGL", "%s", lastError)
            }
        }
    }

    private fun makeCurrent(s: EGLSurface): Boolean =
        EGL14.eglMakeCurrent(display, s, s, context)

    private fun drawPending() {
        try {
            val t0 = SystemClock.elapsedRealtime()
            if (!ready) return
            val w: Int
            val h: Int
            synchronized(frameLock) {
                val b = pending ?: return
                w = pendingW
                h = pendingH
                upload(b, w, h, pendingUFirst)
            }
            drawTargets(w, h)
            framesDrawn++
            lastDrawMs = SystemClock.elapsedRealtime() - t0
            val now = SystemClock.elapsedRealtime()
            if (now - statTick >= 10_000) {
                statTick = now
                Oplog.logf(
                    "UVCGL", "%dx%d drawn=%d dropped=%d draw=%dms preview=%b rec=%b lcd=%b",
                    w, h, framesDrawn, framesDropped, lastDrawMs,
                    preview.egl != EGL14.EGL_NO_SURFACE, encoder.egl != EGL14.EGL_NO_SURFACE,
                    lcdSink != null
                )
            }
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            Log.e(TAG, "draw failed", t)
        } finally {
            busy.set(false)
        }
    }

    /** 三个平面上传成纹理（同尺寸复用 glTexSubImage2D） */
    private fun upload(b: ByteBuffer, w: Int, h: Int, uFirst: Boolean) {
        makeCurrent(dummy)
        val ySize = w * h
        val cSize = ySize / 4
        val uOff = if (uFirst) ySize else ySize + cSize
        val vOff = if (uFirst) ySize + cSize else ySize
        val realloc = w != texW || h != texH
        plane(0, b, 0, w, h, realloc)
        plane(1, b, uOff, w / 2, h / 2, realloc)
        plane(2, b, vOff, w / 2, h / 2, realloc)
        texW = w
        texH = h
    }

    private fun plane(unit: Int, b: ByteBuffer, off: Int, w: Int, h: Int, realloc: Boolean) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[unit])
        b.position(off)
        if (realloc) {
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, w, h, 0,
                GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, b
            )
        } else {
            GLES20.glTexSubImage2D(
                GLES20.GL_TEXTURE_2D, 0, 0, 0, w, h,
                GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, b
            )
        }
        b.position(0)
    }

    private fun drawTargets(w: Int, h: Int) {
        // 1) 眼镜：先画（readPixels 是同步的，越早越不拖后面）
        val sink = lcdSink
        val lbuf = lcdBuf
        if (sink != null && lbuf != null && lcdSurface != EGL14.EGL_NO_SURFACE &&
            sink.wantsFrame(w, h) && makeCurrent(lcdSurface)
        ) {
            // glReadPixels 从左下角开始读：y 取反，读出来的第 0 行就是图像顶部
            val f = if (LcdProtocol.flip180) -1f else 1f  // 跟随投屏的 180° 翻转
            drawFit(lcdW, lcdH, w, h, f, -f)
            lbuf.clear()
            GLES20.glReadPixels(0, 0, lcdW, lcdH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, lbuf)
            lbuf.position(0)
            try {
                sink.onRgba(lbuf, lcdW, lcdH)
            } catch (t: Throwable) {
                Log.w(TAG, "lcd sink failed", t)
            }
        }
        // 2) 录像：通常编码器尺寸 = 摄像头尺寸（整幅画满）；录像中途换了分辨率就等比留黑边
        if (encoder.egl != EGL14.EGL_NO_SURFACE && makeCurrent(encoder.egl)) {
            drawFit(if (encW > 0) encW else w, if (encH > 0) encH else h, w, h, 1f, 1f)
            encoderPtsNs?.let { EGLExt.eglPresentationTimeANDROID(display, encoder.egl, it()) }
            if (!EGL14.eglSwapBuffers(display, encoder.egl)) {
                Oplog.logf("UVCGL", "encoder swap 失败 0x%x", EGL14.eglGetError())
            }
        }
        // 3) 手机预览：按 Surface 实际尺寸等比适配
        if (!previewPaused && preview.egl != EGL14.EGL_NO_SURFACE && makeCurrent(preview.egl)) {
            val sz = IntArray(2)
            EGL14.eglQuerySurface(display, preview.egl, EGL14.EGL_WIDTH, sz, 0)
            EGL14.eglQuerySurface(display, preview.egl, EGL14.EGL_HEIGHT, sz, 1)
            val f = if (previewFlip180) -1f else 1f
            drawFit(sz[0], sz[1], w, h, f, f)
            if (!EGL14.eglSwapBuffers(display, preview.egl)) {
                val err = EGL14.eglGetError()
                // Surface 已被销毁（TextureView 回收）：丢掉这个目标，等 UI 重新设置
                if (err == EGL14.EGL_BAD_SURFACE || err == EGL14.EGL_BAD_NATIVE_WINDOW) {
                    swapTarget(preview, null, false)
                }
            }
        }
    }

    /** 等比缩放到 dw×dh（留黑边） */
    private fun drawFit(dw: Int, dh: Int, sw: Int, sh: Int, fx: Float, fy: Float) {
        GLES20.glViewport(0, 0, dw, dh)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        if (dw <= 0 || dh <= 0 || sw <= 0 || sh <= 0) return
        val da = dw.toFloat() / dh
        val sa = sw.toFloat() / sh
        val sx = if (sa > da) 1f else sa / da
        val sy = if (sa > da) da / sa else 1f
        drawQuad(sx * fx, sy * fy)
    }

    private fun drawQuad(sx: Float, sy: Float) {
        GLES20.glUseProgram(program)
        GLES20.glUniform2f(uScale, sx, sy)
        quadPos.position(0)
        quadTex.position(0)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quadPos)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, quadTex)
        for (i in 0..2) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[i])
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun buildProgram(vs: String, fs: String): Int {
        fun shader(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader compile: " + GLES20.glGetShaderInfoLog(s) }
            return s
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "link: " + GLES20.glGetProgramInfoLog(p) }
        return p
    }

    private fun floatBuffer(a: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(a)
            position(0)
        }

    override fun toString(): String = String.format(Locale.US, "CameraGl(%s)", stats())
}
