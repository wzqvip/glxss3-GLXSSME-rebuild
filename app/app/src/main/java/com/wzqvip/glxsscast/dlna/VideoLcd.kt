package com.wzqvip.glxsscast.dlna

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.text.TextPaint
import android.text.TextUtils
import android.view.Surface
import com.wzqvip.glxsscast.diag.Oplog
import com.wzqvip.glxsscast.lcd.LcdProtocol
import com.wzqvip.glxsscast.usb.UsbLink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 视频解码器 → 眼镜 LCD，不经过手机屏幕，所以手机可以真息屏。
 *
 * ```
 * 解码器 → SurfaceTexture（OES 纹理）→ 640×400 pbuffer（等比缩放 + 进度条叠层）→ glReadPixels → USB
 * ```
 *
 * 每个解码帧都要 updateTexImage（否则解码器会被堵住），但只有发送队列空了才读回；
 * 一帧在发、一帧备好，吞吐由 USB 决定（约 33 ms / 帧），来不及的帧直接丢。
 */
class VideoLcd(private val usb: UsbLink, private val onUsbFail: () -> Unit) {

    /** 底部进度条 */
    data class Bar(val title: String, val status: String, val posMs: Long, val durMs: Long)

    /** 叠在画面上的信息；null = 不显示 */
    data class Overlay(val bar: Bar?, val hud: VideoHud?)

    /** 画面怎么放进 640×400 */
    enum class Fit(val label: String) {
        CONTAIN("适应"), COVER("裁切"), STRETCH("拉伸");

        /** 画面相对屏幕的横、纵缩放；> 1 的部分被裁掉 */
        fun scale(video: Float, screen: Float): Pair<Float, Float> = when (this) {
            CONTAIN -> if (video >= screen) 1f to screen / video else video / screen to 1f
            COVER -> if (video >= screen) video / screen to 1f else 1f to screen / video
            STRETCH -> 1f to 1f
        }

        companion object {
            fun from(i: Int) = entries.getOrElse(i) { CONTAIN }
        }
    }

    private companion object {
        const val W = LcdProtocol.WIDTH
        const val H = LcdProtocol.HEIGHT
        const val FAIL_LIMIT = 5
        const val VS = "attribute vec4 p; attribute vec4 t; uniform mat4 m; uniform vec2 s; varying vec2 v;" +
            "void main(){ gl_Position = vec4(p.xy * s, 0.0, 1.0); v = (m * t).xy; }"
        /**
         * 坐标必须 highp：半精度在 1080P 上误差约 1 像素。
         * o = 四个采样点的偏移（缩小 1.5 倍以上才用，避免漏像素）；c = 有效画面的边界。
         */
        const val FS_VIDEO = "#extension GL_OES_EGL_image_external : require\nprecision highp float;" +
            "varying vec2 v; uniform samplerExternalOES x; uniform vec2 o; uniform vec4 c;" +
            "vec3 g(vec2 d){ return texture2D(x, clamp(v + d, c.xy, c.zw)).rgb; }" +
            "void main(){ gl_FragColor = vec4(o == vec2(0.0) ? g(o) :" +
            " 0.25 * (g(o) + g(-o) + g(vec2(o.x, -o.y)) + g(vec2(-o.x, o.y))), 1.0); }"
        const val FS_BMP = "precision mediump float; varying vec2 v; uniform sampler2D x; void main(){ gl_FragColor = texture2D(x, v); }"
        val IDENTITY = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0) }
    }

    private val gl = HandlerThread("dlna-gl").apply { start() }
    private val handler = Handler(gl.looper)
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var progVideo = 0
    private var progBmp = 0
    private val tex = IntArray(2)
    private var st: SurfaceTexture? = null
    private val stMatrix = FloatArray(16)
    private val quad = floats(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private val texUp = floats(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
    /** Bitmap 第 0 行在顶部 */
    private val texDown = floats(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)

    /** 播放器往这里输出 */
    @Volatile var surface: Surface? = null; private set
    @Volatile private var videoW = 0
    @Volatile private var videoH = 0
    private val bounds = FloatArray(4)
    /** 显示宽高比（已含像素宽高比） */
    @Volatile private var aspect = 16f / 9f

    private var fit = Fit.CONTAIN
    private var hasVideo = false
    private var dirty = false
    private var overlay: Overlay? = null
    private var overlayUploaded = false
    private val overlayBmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)

    // ---- 发送：front 在发，back 备好 ----
    private val lock = Object()
    private var back = LcdProtocol.frame(ByteArray(LcdProtocol.PAYLOAD_SIZE))
    private var front = LcdProtocol.frame(ByteArray(LcdProtocol.PAYLOAD_SIZE))
    private var full = false
    private val pixels = ByteBuffer.allocateDirect(LcdProtocol.PAYLOAD_SIZE).order(ByteOrder.nativeOrder())
    @Volatile private var alive = true
    /** false = 不占用眼镜（没在播） */
    @Volatile private var enabled = false
    @Volatile var sent = 0L; private set
    @Volatile var decoded = 0L; private set

    init {
        val ready = CountDownLatch(1)
        handler.post {
            try {
                initGl()
            } catch (t: Throwable) {
                Oplog.logf("DLNA", "GL 初始化失败 %s", t.message)
            }
            ready.countDown()
        }
        ready.await(3, TimeUnit.SECONDS)
        Thread({ sendLoop() }, "dlna-lcd").apply { isDaemon = true }.start()
    }

    fun setVideoSize(w: Int, h: Int, pixelAspect: Float) {
        videoW = w
        videoH = h
        val a = w * pixelAspect / h
        if (a.isFinite() && a > 0.1f) aspect = a
    }

    /** 立即生效，暂停时也会重画 */
    fun setFit(f: Fit) {
        handler.post {
            fit = f
            dirty = true
            render()
        }
    }

    fun setEnabled(on: Boolean) {
        enabled = on
        handler.post {
            if (!on) hasVideo = false
            dirty = on
            render()
        }
    }

    fun setOverlay(o: Overlay?) {
        handler.post {
            if (o == overlay) return@post
            overlay = o
            overlayUploaded = false
            dirty = true
            render()
        }
    }

    /** 调试：把最近准备好的一帧（发给眼镜的原始像素）存成 PNG */
    fun dump(f: java.io.File) {
        val px = synchronized(lock) { front.copyOfRange(LcdProtocol.HEADER_SIZE, front.size) }
        val b = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        b.copyPixelsFromBuffer(ByteBuffer.wrap(px))
        f.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        b.recycle()
    }

    fun release() {
        alive = false
        enabled = false
        synchronized(lock) { lock.notifyAll() }
        handler.post {
            surface?.release()
            surface = null
            st?.release()
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(display, pbuffer)
                EGL14.eglDestroyContext(display, context)
                EGL14.eglReleaseThread()
            }
            overlayBmp.recycle()
        }
        gl.quitSafely()
    }

    // ---------------------------------------------------------------- GL 线程

    private fun initGl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2)
        check(EGL14.eglInitialize(display, v, 0, v, 1)) { "eglInitialize" }
        val cfg = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        EGL14.eglChooseConfig(
            display, intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE
            ), 0, cfg, 0, 1, n, 0
        )
        check(n[0] > 0) { "eglChooseConfig" }
        context = EGL14.eglCreateContext(
            display, cfg[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        pbuffer = EGL14.eglCreatePbufferSurface(display, cfg[0], intArrayOf(EGL14.EGL_WIDTH, W, EGL14.EGL_HEIGHT, H, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) { "eglMakeCurrent" }
        progVideo = program(FS_VIDEO)
        progBmp = program(FS_BMP)
        GLES20.glGenTextures(2, tex, 0)
        texture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0])
        texture(GLES20.GL_TEXTURE_2D, tex[1])
        GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 1)
        val s = SurfaceTexture(tex[0])
        s.setOnFrameAvailableListener({ onFrame(it) }, handler)
        st = s
        surface = Surface(s)
    }

    private fun texture(target: Int, id: Int) {
        GLES20.glBindTexture(target, id)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun program(fs: String): Int {
        fun sh(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { GLES20.glGetShaderInfoLog(s) }
            return s
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, sh(GLES20.GL_VERTEX_SHADER, VS))
        GLES20.glAttachShader(p, sh(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        return p
    }

    private fun onFrame(s: SurfaceTexture) {
        if (!alive) return
        s.updateTexImage()
        s.getTransformMatrix(stMatrix)
        decoded++
        hasVideo = true
        dirty = true
        render()
    }

    private fun render() {
        if (!dirty || !enabled || !alive || surface == null) return
        synchronized(lock) { if (full) return }
        dirty = false
        GLES20.glViewport(0, 0, W, H)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val f = if (LcdProtocol.flip180) -1f else 1f
        if (hasVideo) {
            val (sx, sy) = fit.scale(aspect, W.toFloat() / H)
            fixCrop(0, 12, videoW, 0)
            fixCrop(5, 13, videoH, 1)
            GLES20.glUseProgram(progVideo)
            GLES20.glUniform4fv(GLES20.glGetUniformLocation(progVideo, "c"), 1, bounds, 0)
            val shrinkX = videoW / (sx * W)
            val shrinkY = videoH / (sy * H)
            val many = maxOf(shrinkX, shrinkY) > 1.5f
            GLES20.glUniform2f(
                GLES20.glGetUniformLocation(progVideo, "o"),
                if (many) stMatrix[0] * 0.25f / (sx * W) else 0f, if (many) stMatrix[5] * 0.25f / (sy * H) else 0f
            )
            draw(progVideo, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0], stMatrix, texUp, sx * f, -sy * f)
        }
        overlay?.let { o ->
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[1])
            if (!overlayUploaded) {
                paint(o)
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, overlayBmp, 0)
                overlayUploaded = true
            }
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            draw(progBmp, GLES20.GL_TEXTURE_2D, tex[1], IDENTITY, texDown, f, -f)
            GLES20.glDisable(GLES20.GL_BLEND)
        }
        // y 已取反：读出来的第 0 行就是画面顶部
        pixels.clear()
        GLES20.glReadPixels(0, 0, W, H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
        pixels.position(0)
        synchronized(lock) {
            pixels.get(back, LcdProtocol.HEADER_SIZE, LcdProtocol.PAYLOAD_SIZE)
            full = true
            lock.notifyAll()
        }
    }

    /**
     * 解码缓冲常比画面大（360 行的视频放在 368 行里）。SurfaceTexture 给的矩阵为防止采到边外，
     * 两头各多裁 1 像素，画面因此被拉长 0.6%，360P 就不能和屏幕逐像素对齐。
     * 这里还原成真正的画面范围，防越界改由着色器里的 [bounds] 负责。
     */
    private fun fixCrop(scale: Int, offset: Int, size: Int, axis: Int) {
        val fixed = LcdMath.uncrop(stMatrix[scale], stMatrix[offset], size)
        val s = fixed.scale
        val o = fixed.offset
        stMatrix[scale] = s
        stMatrix[offset] = o
        bounds[axis] = minOf(o, o + s) + fixed.margin
        bounds[axis + 2] = maxOf(o, o + s) - fixed.margin
    }

    private fun draw(p: Int, target: Int, id: Int, m: FloatArray, t: FloatBuffer, sx: Float, sy: Float) {
        GLES20.glUseProgram(p)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(target, id)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(p, "m"), 1, false, m, 0)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(p, "s"), sx, sy)
        for ((name, buf) in listOf("p" to quad, "t" to t)) {
            val a = GLES20.glGetAttribLocation(p, name)
            GLES20.glEnableVertexAttribArray(a)
            GLES20.glVertexAttribPointer(a, 2, GLES20.GL_FLOAT, false, 0, buf)
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun paint(o: Overlay) {
        overlayBmp.eraseColor(Color.TRANSPARENT)
        val c = Canvas(overlayBmp)
        o.hud?.draw(c, if (o.bar != null) H - 104f else H.toFloat())
        o.bar?.let { paintBar(c, it) }
    }

    private fun paintBar(c: Canvas, o: Bar) {
        fill.color = Color.argb(150, 0, 0, 0)
        c.drawRect(0f, H - 104f, W.toFloat(), H.toFloat(), fill)
        text.textSize = 24f
        text.textAlign = Paint.Align.LEFT
        val right = 24f + text.measureText(o.status)
        c.drawText(TextUtils.ellipsize(o.title, text, W - 24f - right - 16f, TextUtils.TruncateAt.END).toString(), 24f, H - 70f, text)
        text.textAlign = Paint.Align.RIGHT
        c.drawText(o.status, W - 24f, H - 70f, text)
        fill.color = Color.argb(110, 255, 255, 255)
        c.drawRoundRect(RectF(24f, H - 52f, W - 24f, H - 45f), 4f, 4f, fill)
        if (o.durMs > 0) {
            fill.color = Color.rgb(90, 200, 255)
            val x = 24f + (W - 48f) * (o.posMs.toFloat() / o.durMs).coerceIn(0f, 1f)
            c.drawRoundRect(RectF(24f, H - 52f, x, H - 45f), 4f, 4f, fill)
        }
        text.textSize = 22f
        text.textAlign = Paint.Align.LEFT
        c.drawText(Upnp.time(o.posMs), 24f, H - 16f, text)
        text.textAlign = Paint.Align.RIGHT
        c.drawText(if (o.durMs > 0) Upnp.time(o.durMs) else "直播", W - 24f, H - 16f, text)
    }

    // ---------------------------------------------------------------- 发送线程

    private fun sendLoop() {
        var fails = 0
        while (alive) {
            synchronized(lock) {
                while (alive && !full) lock.wait(1000)
                val t = front
                front = back
                back = t
                full = false
            }
            if (!alive) return
            handler.post { render() }
            if (!enabled) continue
            val ok = try {
                usb.isOpen && usb.sendFrame(front)
            } catch (t: Throwable) {
                Oplog.logf("DLNA", "发送异常 %s", t.message)
                false
            }
            if (ok) {
                sent++
                fails = 0
            } else {
                if (++fails == FAIL_LIMIT) onUsbFail()
                Thread.sleep(50)
            }
        }
    }

    private fun floats(vararg v: Float): FloatBuffer =
        ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(v); position(0) }
}
