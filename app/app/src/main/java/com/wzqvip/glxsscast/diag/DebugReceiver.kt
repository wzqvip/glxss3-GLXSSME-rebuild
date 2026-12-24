package com.wzqvip.glxsscast.diag

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.wzqvip.glxsscast.MainActivity
import com.wzqvip.glxsscast.cast.CastService

/**
 * 实验/取证入口（仅 debug 构建；`exported=false`，用 root shell 的 `am broadcast` 调用）。
 *
 * ```
 * adb shell su -c "am broadcast -n com.wzqvip.glxsscast/.diag.DebugReceiver --es cmd oplog_dump"
 *   cmd = oplog_dump | stats | uvc_start | uvc_stop | uvc_close
 *       | uvc_cycle (--ei n 50 --ei hold 400)
 *       | ctrl_poll (--ei interval 100 --ei seconds 600) | ctrl_poll_stop
 *       | cast | record_start | record_stop | hid_start | hid_stop | status
 * ```
 * cast/record/hid/status 转发给 [MainActivity]（投屏授权仍需在系统对话框上点一下）。
 *
 * 所有命令都包了 try/catch：取证入口自己崩掉的话，正好会毁掉要取的那份现场。
 */
class DebugReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "DebugReceiver"

        /** 调试线程统一兜底：后台线程未捕获异常 = 进程被杀（闪退） */
        private fun bg(name: String, block: () -> Unit) {
            Thread({
                try {
                    block()
                } catch (t: Throwable) {
                    Log.w(TAG, "$name 失败", t)
                    Oplog.logf("DEBUG", "$name 异常 %s: %s", t.javaClass.simpleName, t.message)
                }
            }, name).apply { isDaemon = true }.start()
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val cmd = intent.getStringExtra("cmd") ?: intent.action ?: return
        try {
            Oplog.init(context.applicationContext)
            Oplog.logf("DEBUG", "receiver cmd=%s", cmd)
            val app = context.applicationContext
            when (cmd) {
                "oplog_dump" -> Oplog.dumpCrash(intent.getStringExtra("reason") ?: "manual")
                "dlna_on" -> com.wzqvip.glxsscast.dlna.DlnaService.start(app)
                "dlna_off" -> com.wzqvip.glxsscast.dlna.DlnaService.stop(app)
                "dlna_dump" -> com.wzqvip.glxsscast.dlna.DlnaService.dump(java.io.File(app.getExternalFilesDir(null), "dlna.png"))
                "dlna_toggle" -> com.wzqvip.glxsscast.dlna.DlnaService.togglePlay()
                "stats" -> ExpHarness.writeStats(app)
                "identity" -> bg("ExpId") { GlassProbe.identity(app).lines().forEach { Log.i(TAG, "ID $it") } }
                "hid_rate" -> bg("ExpHidRate") { Log.i(TAG, "RATE " + GlassProbe.interruptRate(app, 3000)) }
                "mic_stereo" -> bg("ExpMic") { Log.i(TAG, "MIC " + GlassProbe.stereoMic(app, 3000)) }
                "sensors" -> bg("ExpSensors") { Log.i(TAG, ExpHarness.enableSensors(app)) }
                "xu_on" -> bg("ExpXu") { Log.i(TAG, ExpHarness.xuSwitch(app, true)) }
                "xu_off" -> bg("ExpXu") { Log.i(TAG, ExpHarness.xuSwitch(app, false)) }
                "flash_boot" -> bg("ExpFlash") {
                    Log.i(TAG, ExpHarness.flashBoot(app, intent.getStringExtra("img")))
                }
                "g26_boot" -> bg("ExpG26") { Log.i(TAG, "G26 " + G26Probe.arm(app, "g26.img")) }
                "g26_arm" -> Log.i(TAG, "G26 " + G26Probe.arm(app, "g26.img", reset = false))
                "g26_version" -> bg("ExpG26") { G26Probe.version(app).lines().forEach { Log.i(TAG, "G26 $it") } }
                // --es model qr.bin [--es frame in.bin] [--ei src 1] [--ei pre 2] [--ez keep true] [--ei n 1] [--ez video true] [--ez screen true] [--ei shaves 4]
                "g26_infer" -> bg("ExpG26") {
                    G26Probe.infer(
                        app, intent.getStringExtra("model") ?: "qr.bin", intent.getStringExtra("frame"),
                        intent.getIntExtra("src", 0).takeIf { it > 0 }, intent.getIntExtra("pre", 0).takeIf { it > 0 },
                        intent.getBooleanExtra("keep", false), intent.getIntExtra("n", 1),
                        intent.getBooleanExtra("video", false), intent.getBooleanExtra("screen", false),
                        intent.getIntExtra("shaves", 0).takeIf { it > 0 }
                    ) { Log.i(TAG, "G26 $it") }
                }
                // [--ei mode 1（1 叠加 / 0 只有主机画面）] [--ei cam 1] [--ei sec 5]
                "g26_screen" -> bg("ExpG26") {
                    G26Probe.screen(
                        app, intent.getIntExtra("mode", 1) == 1, intent.getIntExtra("cam", 1) == 1, intent.getIntExtra("sec", 5)
                    ) { Log.i(TAG, "G26 $it") }
                }
                // 用 files 里的图片试手势识别，不需要眼镜：--es img a.png [--ez gpu false] [--ei hands 1]
                "hand_test" -> bg("ExpHand") {
                    val bmp = android.graphics.BitmapFactory.decodeFile(java.io.File(app.filesDir, intent.getStringExtra("img") ?: "hand.png").path)
                    com.wzqvip.glxsscast.ai.HandTracker(app, intent.getIntExtra("hands", 2), intent.getBooleanExtra("gpu", true)).use { h ->
                        repeat(20) {
                            val t = System.nanoTime()
                            val r = h.track(bmp)
                            Log.i(TAG, "手势 gpu=${h.gpu} ${r.joinToString { "${it.gesture.ifEmpty { "手" }} %.2f 腕(%.2f,%.2f) 食指尖(%.2f,%.2f)".format(it.score, it.x[0], it.y[0], it.x[8], it.y[8]) }} ${(System.nanoTime() - t) / 1000000} ms")
                        }
                    }
                }
                "g26_reboot" -> bg("ExpG26") { G26Probe.reboot(app).lines().forEach { Log.i(TAG, "G26 $it") } }
                "system_reset" -> bg("ExpReset") { Log.i(TAG, ExpHarness.systemReset(app)) }
                "bright", "mode", "screen", "roll", "autobright", "led", "status" -> {
                    val v = intent.getIntExtra("value", 0)
                    bg("ExpLcd") { Log.i(TAG, ExpHarness.lcdControl(app, cmd, v)) }
                }
                "lcd_test" -> bg("ExpLcdTest") { Log.i(TAG, ExpHarness.lcdTest(app)) }
                "rec_start" -> bg("ExpRec") {
                    Log.i(TAG, ExpHarness.recordStart(app, intent.getStringExtra("src") ?: "cast"))
                }
                "rec_stop" -> bg("ExpRec") { Log.i(TAG, ExpHarness.recordStop()) }
                "cast_stop" -> {
                    app.startService(
                        Intent(app, CastService::class.java).setAction(CastService.ACTION_STOP)
                    )
                }
                "uvc_start" -> bg("ExpUvcStart") {
                    ExpHarness.uvcStart(app)
                    ExpHarness.writeStats(app)
                }
                "uvc_stop" -> bg("ExpUvcStop") {
                    ExpHarness.uvcStop()
                    ExpHarness.writeStats(app)
                }
                "uvc_close" -> bg("ExpUvcClose") { ExpHarness.uvcClose() }
                // 扫码看到的那一帧亮度图 → files/luma.pgm
                "luma_dump" -> bg("ExpLuma") {
                    val l = ExpHarness.uiCamera?.lumaCopy()
                    if (l != null) java.io.File(app.filesDir, "luma.pgm").outputStream().use {
                        it.write("P5\n${l.width} ${l.height}\n255\n".toByteArray())
                        it.write(l.data)
                    }
                    Log.i(TAG, "luma ${l?.width}x${l?.height}")
                }
                "uvc_rawdump" -> Log.i(TAG, ExpHarness.uvcRawDump(app, intent.getIntExtra("n", 3)))
                "uvc_bulk" -> bg("ExpUvcBulk") { Log.i(TAG, ExpHarness.uvcBulk(app)) }
                "uvc_snapshot" -> bg("ExpUvcSnap") { Log.i(TAG, ExpHarness.uvcSnapshot()) }
                // 实验：FOV 三档（需 1280×720 流）  --ei level 0|1|2
                // GPU 管线自检：合成彩条喂给 CameraGl（预览 + 录像 + 眼镜读回），不需要摄像头
                "uvc_preview_pause" -> {
                    val on = intent.getBooleanExtra("on", true)
                    ExpHarness.uiCamera?.gl?.previewPaused = on
                    Oplog.logf("DEBUG", "preview paused=%b", on)
                }
                "uvc_gl_selftest" -> {
                    val sec = intent.getIntExtra("sec", 3)
                    bg("ExpGlSelfTest") { Log.i(TAG, ExpHarness.glSelfTest(app, sec)) }
                }
                "uvc_fov" -> {
                    val level = intent.getIntExtra("level", 0)
                    bg("ExpUvcFov") { Log.i(TAG, ExpHarness.uvcFov(level)) }
                }
                // 换尺寸对照实验：--ei w 1920 [--el wait 1000]（wait=0 不断电）
                "uvc_size" -> {
                    val w = intent.getIntExtra("w", 1280)
                    com.wzqvip.glxsscast.uvc.UvcCamera.powerCycleMs = intent.getLongExtra("wait", 1000L)
                    bg("ExpUvcSize") { Log.i(TAG, ExpHarness.uvcSize(w)) }
                }
                // 让接下来 n 次打开摄像头失败：--ei n 2
                "uvc_fail" -> com.wzqvip.glxsscast.uvc.UvcCamera.debugFailOpens = intent.getIntExtra("n", 1)
                "uvc_cycle" -> {
                    val n = intent.getIntExtra("n", 50)
                    val hold = intent.getIntExtra("hold", 400).toLong()
                    bg("ExpUvcCycle") { ExpHarness.uvcCycle(app, n, hold) }
                }
                "ctrl_poll" -> ExpHarness.startCtrlPoll(
                    app,
                    intent.getIntExtra("interval", 100).toLong(),
                    intent.getIntExtra("seconds", 600).toLong() * 1000L
                )
                "ctrl_poll_stop" -> ExpHarness.stopCtrlPoll()
                // 需要 Activity 的命令（投屏授权 / 录像 / HID UI / 状态）
                "fn_click", "fn_long", "photo", "gps_on", "gps_photo", "record_uvc", "glasses_off", "glasses_hud", "glasses_cam",
                "cast", "record_start", "record_stop", "hid_start", "hid_stop", "status",
                "fsr_estimate", "level_calib", "sensor_attr" -> {
                    val i = Intent(app, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        putExtra("cmd", cmd)
                        // 本接收器 exported=false，只有本进程/root 能调到：带上进程内令牌，
                        // 不受「允许 adb 调试命令」开关限制
                        putExtra(MainActivity.EXTRA_DEBUG_TOKEN, MainActivity.DEBUG_TOKEN)
                    }
                    app.startActivity(i)
                }
                else -> {
                    Log.w(TAG, "unknown cmd $cmd")
                    Oplog.logf("DEBUG", "unknown cmd=%s", cmd)
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "DebugReceiver.onReceive 失败 cmd=$cmd", t)
            try {
                Oplog.logf(
                    "DEBUG", "receiver 异常 cmd=%s %s: %s",
                    cmd, t.javaClass.simpleName, t.message
                )
            } catch (ignored: Throwable) {
            }
        }
    }
}

