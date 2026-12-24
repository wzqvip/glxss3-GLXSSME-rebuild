package com.wzqvip.glxsscast

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.wzqvip.glxsscast.audio.AudioEnh
import com.wzqvip.glxsscast.diag.Oplog
import com.wzqvip.glxsscast.lcd.LcdControl
import com.wzqvip.glxsscast.lcd.LcdProtocol
import com.wzqvip.glxsscast.lcd.ProductInfo
import com.wzqvip.glxsscast.media.GallerySaver
import com.wzqvip.glxsscast.record.RecordSource
import com.wzqvip.glxsscast.record.VideoRecorder
import com.wzqvip.glxsscast.settings.HidAction
import com.wzqvip.glxsscast.settings.Prefs
import com.wzqvip.glxsscast.stress.CpuSampler
import com.wzqvip.glxsscast.usb.Firmware
import com.wzqvip.glxsscast.usb.HidSensor
import com.wzqvip.glxsscast.usb.Peripherals
import com.wzqvip.glxsscast.usb.UsbLink
import com.wzqvip.glxsscast.uvc.UvcCamera
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 单页控制台。功能分区：
 * 1. 连接（自动重连 / 手动连接 / 断开）
 * 2. UVC 摄像头（描述符档位下拉 / 拍照 / 原始抓包）
 * 3. 投屏（开始 / 停止 / 画面模式 / 画面调整）
 * 4. LCD 控制（读状态字段 / 读产品信息 / 开屏 / 亮度 / 自动亮度 / 测试图 / 固件版本）
 * 5. 外设（HID / 麦克风 / 扬声器）
 * 6. 固件恢复
 *
 * 设置持久化统一走 [Prefs]（SharedPreferences `prefs`），重启后恢复。
 */
class MainActivity : ComponentActivity() {

    companion object {
        /** 内部转发（[com.wzqvip.glxsscast.diag.DebugReceiver]）携带的令牌 extra 名 */
        const val EXTRA_DEBUG_TOKEN = "debug_token"

        /** 进程内随机令牌：外部 App 拿不到，所以带它的调试 intent 一定来自本进程 */
        val DEBUG_TOKEN: String = java.util.UUID.randomUUID().toString()

        private const val GLASSES_OFF = 0
        private const val GLASSES_HUD = 1
        private const val GLASSES_CAMERA = 2
        /** 「眼镜显示」选项的顺序 */
        private val GLASSES_MODES = listOf(GLASSES_HUD to "取景 HUD", GLASSES_CAMERA to "摄像头画面", GLASSES_OFF to "关")
        /** 摄像头打不开时自动重试的次数、间隔，以及怎样算打开成功 */
        private const val CAMERA_RETRIES = 3
        private const val CAMERA_RETRY_DELAY_MS = 500L
        private const val CAMERA_OK_FRAMES = 5
        private const val CAMERA_FRAME_WAIT_MS = 2800L
        private val TABS = listOf("投屏", "摄像头", "眼镜", "高级")
        private val FOV_LABELS = listOf("1.0×", "1.5×", "2.0×")
    }

    private lateinit var usb: UsbLink
    private lateinit var prefs: Prefs

    // ---- 基础状态 ----
    private var status by mutableStateOf("未连接")
    private var statusFields by mutableStateOf("")
    private var frames by mutableStateOf(0)
    private var brightness by mutableStateOf(180)
    private var castInfo by mutableStateOf("未投屏")
    private var fillMode by mutableStateOf(com.wzqvip.glxsscast.cast.CastService.MODE_CROP)
    private var showUvc by mutableStateOf(false)
    private var uvcOpenJob: Job? = null
    /** 正在打开（含自动重试），这期间不显示收流线程报的错 */
    private var uvcOpening by mutableStateOf(false)
    /** 当前页：见 [TABS] */
    private var tab by mutableStateOf(0)
    /** 系统是否已对本 App 忽略电池优化，每 0.5 秒刷新 */
    private var batteryExempt by mutableStateOf(false)
    /** 展开着的 [Fold]；放在这里，切页回来还是展开的 */
    private val openFolds = androidx.compose.runtime.mutableStateMapOf<String, Boolean>()
    /** usb.isOpen / CastService.running 的界面副本，每 0.5 秒刷新 */
    private var usbOpen by mutableStateOf(false)
    private var casting by mutableStateOf(false)
    private var busy by mutableStateOf(false)

    // ---- 画面方向（软件实现，不走设备 roll） ----
    /** 投屏 + 测试图 180° 翻转；状态唯一来源是 CastService.flip180 / LcdProtocol.flip180 */
    private var flip180 by mutableStateOf(false)
    /** UVC 预览独立翻转（默认关，不影响投屏/测试图） */
    private var uvcFlip180 by mutableStateOf(false)
    /** 眼镜上显示什么：关 / 取景 HUD（原厂做法）/ 摄像头画面 */
    private var uvcGlasses by mutableStateOf(GLASSES_OFF)
    private var uvcHudOut: com.wzqvip.glxsscast.uvc.CameraHudOut? = null
    @Volatile private var hudNotice = ""
    private var hudNoticeJob: Job? = null
    private var fovJob: Job? = null
    private var recGuard: Job? = null
    private var takingPhoto by mutableStateOf(false)
    private var uvcAe by mutableStateOf(com.wzqvip.glxsscast.uvc.AeMode.CENTER)
    private var uvcAntibanding by mutableStateOf(com.wzqvip.glxsscast.uvc.Antibanding.HZ50)
    private var uvcPhotoWidth by mutableStateOf(3264)
    private var uvcLcdOut: com.wzqvip.glxsscast.uvc.CameraLcdOut? = null
    /** FOV 档位（0/1/2 = 1.0×/1.5×/2.0×），只在 1280×720 / 1920×1080 有效 */
    private var uvcFov by mutableStateOf(0)

    // ---- 画面调整 ----
    private var zoom by mutableStateOf(1f)
    private var offsetX by mutableStateOf(0f)
    private var offsetY by mutableStateOf(0f)

    // ---- 开关（持久化） ----
    private var autoBrightness by mutableStateOf(true)
    private var hidOn by mutableStateOf(false)
    private var autoReconnect by mutableStateOf(true)

    // ---- HID 传感器 / Fn 按键 ----
    private var hidSensor: HidSensor? = null
    private var hidInfo by mutableStateOf("HID 未启动")
    private var hidHex by mutableStateOf("")
    private var hidClickAction by mutableStateOf(HidAction.SNAPSHOT)
    private var hidLongAction by mutableStateOf(HidAction.CAST_TOGGLE)
    /** 摄像头开着时用这两个 */
    private var camClickAction by mutableStateOf(HidAction.SNAPSHOT)
    private var camLongAction by mutableStateOf(HidAction.RECORD_TOGGLE)
    private var hidMode by mutableStateOf(HidSensor.Mode.INTERRUPT)
    private val compass = com.wzqvip.glxsscast.usb.Compass()
    private var compassInfo by mutableStateOf("方位：等待数据")
    private var compassCollecting by mutableStateOf(false)
    private var micPick by mutableStateOf(com.wzqvip.glxsscast.record.MicPick.MIX)

    // ---- 传感器量程 / 姿态可视化（演示用） ----
    private data class Vec3(val x: Float, val y: Float, val z: Float) {
        companion object { val ZERO = Vec3(0f, 0f, 0f) }
    }

    /** 一帧姿态：acc/gyro 已换算；acc/pitch/roll 已减去「水平零点」 */
    private data class Attitude(
        val acc: Vec3 = Vec3.ZERO,
        val gyro: Vec3 = Vec3.ZERO,
        val accMagG: Float = 0f,
        val accRawMag: Float = 0f,
        val pitch: Float = 0f,
        val roll: Float = 0f,
        val bubbleX: Float = 0f,
        val bubbleY: Float = 0f
    )

    private var accFsr by mutableStateOf(1)
    private var gyroFsr by mutableStateOf(3)
    private var accFsrMenu by mutableStateOf(false)
    private var gyroFsrMenu by mutableStateOf(false)
    private var hwFsrLine by mutableStateOf("硬件 FSR：启动 HID 后自动读 0x06")
    private var fsrEstimate by mutableStateOf("量程估计：未运行（先启动 HID，再点「自动估计量程」）")
    private var fsrEstimating by mutableStateOf(false)
    private var attitude by mutableStateOf(Attitude())
    private var zeroRaw by mutableStateOf<IntArray?>(null)
    private var zeroPending = true
    /** 取零点前先凑 5 帧取中位数，避开 HID 启动时的第一帧瞬态/抖动 */
    private val zeroSamples = ArrayList<IntArray>()
    private var lastRawAcc: IntArray? = null

    // ---- 崩溃现场 ----
    private var crashInfo by mutableStateOf("")
    private var debugIntents by mutableStateOf(false)
    private var crashDialog by mutableStateOf(false)
    private var crashText by mutableStateOf("")

    /** 用户主动点「断开」后暂停自动重连（插拔/手动连接会恢复） */
    private var reconnectPaused = false

    // ---- 固件（APK 内置 assets/firmware → filesDir/firmware 首次解包） ----
    private var firmwareInfo by mutableStateOf("固件：检查中…")
    private var firmwareBusy by mutableStateOf(false)

    // ---- EEPROM 产品信息 ----
    private var productInfo by mutableStateOf<ProductInfo?>(null)
    private var productDialog by mutableStateOf(false)

    // ---- UVC 档位 ----
    private var uvcOptions by mutableStateOf<List<UvcCamera.StreamOption>>(emptyList())
    private var uvcSelected by mutableStateOf<UvcCamera.StreamOption?>(null)
    private var uvcMenuOpen by mutableStateOf(false)
    private var uvcErr by mutableStateOf("")

    // ---- 录像 ----
    private val recorder by lazy { VideoRecorder(this) }
    private var recSource by mutableStateOf(RecordSource.CAST)
    private var recInfo by mutableStateOf("未录像")
    private var recPath by mutableStateOf("")
    /** 摄像头卡片里显示的「最近保存」一行（照片/录像存到相册的位置） */
    private var lastMedia by mutableStateOf("")

    // ---- 音频增强 ----
    private var micDevices by mutableStateOf<List<String>>(emptyList())
    private var audioInfo by mutableStateOf("音频：未测试")
    private var volume by mutableStateOf(AudioEnh.Volume(0, 0))

    // ---- 三路并发压力测试 ----
    private var stressRunning by mutableStateOf(false)
    private var stressInfo by mutableStateOf("")
    private var stressJob: Job? = null
    private var stressCancelled = false

    /** Compose 里 rememberUvcCamera 创建的实例，录像/压力测试需要直接拿它挂旁路 */
    private var activeUvc by mutableStateOf<UvcCamera?>(null)

    /** USB 打开/重连串行化，避免自动重连循环和手动操作打架 */
    private val usbMutex = Mutex()
    private var lastPermissionRequestAt = 0L

    // ---- 固件灌写 / 华为 ROM 主动轮询（0.1.6） ----
    /**
     * 正在灌固件（含「传输完成后等 03E7→2E09 重枚举」的窗口）。
     * 灌写期间忽略 ATTACH 广播，避免 attach(2E09) → connect 与 flash 线程抢设备、
     * 或对同一个引导设备重复灌写（重复灌写 = 用户看到的「加载固件后闪退」）。
     */
    private val flashing = AtomicBoolean(false)
    /** detach 清理线程只跑一次，避免自动重连循环每秒都 spawn 一个清理线程 */
    private val detachCleanupRunning = AtomicBoolean(false)
    /** 最近一次刷写结束（成功/失败）时间 + 设备 id：轮询时不要对同一台设备立刻重灌 */
    private var lastFlashFinishedAt = 0L
    private var lastFlashDeviceId = -1
    /** 已经为该引导设备弹过一次权限请求（设备 id），避免每 2 秒循环弹框 */
    private var bootPermissionRequestedFor = -1
    /** 前台 2 秒轮询 job（onResume 启动 / onPause 取消） */
    private var usbPollJob: Job? = null
    @Volatile private var foreground = false

    private data class UvcOpenResult(
        val options: List<UvcCamera.StreamOption>,
        val selected: UvcCamera.StreamOption?,
        val status: String
    )

    // ==================================================================
    // 崩溃兜底 / 主线程安全（0.1.6）
    // ==================================================================

    /**
     * [lifecycleScope.launch] 的兜底版本。
     *
     * 协程里未捕获的 Throwable 会走 `AndroidExceptionPreHandler` → 主线程
     * UncaughtExceptionHandler → **进程被杀**（用户看到的就是「闪退」）。
     * 设备重枚举/拔出时 `usb.open`、`controlTransfer`、`claimInterface` 都可能抛，
     * 统一在这里接住：落 oplog + 状态栏提示，不让 App 死。
     */
    private fun launchSafe(block: suspend CoroutineScope.() -> Unit): Job = lifecycleScope.launch {
        try {
            block()
        } catch (t: Throwable) {
            // 协程被取消（onPause/onDestroy）是正常流程，不是错误
            if (t is CancellationException) throw t
            reportInternalError("coroutine", t)
        }
    }

    private fun reportInternalError(where: String, t: Throwable) {
        try {
            Oplog.logf(
                "CONN", "%s 异常 %s: %s", where, t.javaClass.simpleName,
                (t.message ?: "").take(200)
            )
        } catch (ignored: Throwable) {
        }
        try {
            status = "内部错误（$where）：${t.javaClass.simpleName}: ${(t.message ?: "").take(80)}"
        } catch (ignored: Throwable) {
        }
    }

    private val usbManager: UsbManager
        get() = getSystemService(Context.USB_SERVICE) as UsbManager

    private val projectionManager by lazy {
        getSystemService(android.media.projection.MediaProjectionManager::class.java)
    }

    private var castSkipConfirm by mutableStateOf(false)
    private var castKeepConsent by mutableStateOf(true)
    /** 正在申请的授权是不是给 AA 投屏的 */
    private var pendingSingleApp = false

    private var photoGps by mutableStateOf(true)
    private var gpsGranted by mutableStateOf(false)
    private val gpsPermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) {
        gpsGranted = com.wzqvip.glxsscast.media.PhotoLocation.granted(this)
        if (!gpsGranted) {
            switchPhotoGps(false)
            status = "没有定位权限，照片不写坐标。要用的话在系统设置里给 App 定位权限"
        }
    }

    private fun switchPhotoGps(on: Boolean) {
        photoGps = on
        prefs.photoGps = on
        gpsGranted = com.wzqvip.glxsscast.media.PhotoLocation.granted(this)
        if (on && !gpsGranted) gpsPermission.launch(com.wzqvip.glxsscast.media.PhotoLocation.PERMISSIONS)
    }

    private val mpLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        try {
            val data = result.data
            if (result.resultCode == android.app.Activity.RESULT_OK && data != null) {
                val i = Intent(this, com.wzqvip.glxsscast.cast.CastService::class.java).apply {
                    action = com.wzqvip.glxsscast.cast.CastService.ACTION_START
                    putExtra(
                        com.wzqvip.glxsscast.cast.CastService.EXTRA_RESULT_CODE, result.resultCode
                    )
                    putExtra(com.wzqvip.glxsscast.cast.CastService.EXTRA_RESULT_DATA, data)
                    putExtra(com.wzqvip.glxsscast.cast.CastService.EXTRA_MODE, fillMode)
                    putExtra(com.wzqvip.glxsscast.cast.CastService.EXTRA_SINGLE_APP, pendingSingleApp)
                }
                androidx.core.content.ContextCompat.startForegroundService(this, i)
                status = "投屏已启动"
            } else {
                status = "投屏授权被取消"
            }
        } catch (t: Throwable) {
            // Android 12+ 后台/超时启动前台服务会抛 ForegroundServiceStartNotAllowedException
            reportInternalError("mpLauncher", t)
        }
    }

    /**
     * USB 权限回调（主线程）。
     *
     * 整个 onReceive 包 try：这是 BroadcastReceiver 的主线程回调，任何未捕获异常
     * 都会直接杀进程 —— 华为机上「点加载固件后闪退」很可能就发生在权限回调之后的
     * connect/autoFlashBoot 里。
     */
    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            try {
                if (intent.action != UsbLink.ACTION_PERMISSION) return
                val dev = extraDevice(intent)
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                Oplog.logf(
                    "CONN", "USB permission result dev=%s granted=%b",
                    dev?.deviceName ?: "null", granted
                )
                when {
                    dev == null -> status = "USB 权限被拒绝"
                    !granted -> status = "USB 权限被拒绝"
                    // 引导模式设备：继续灌固件（不能当正常设备连接）
                    dev.vendorId == com.wzqvip.glxsscast.usb.MyriadBootLoader.BOOT_VID -> autoFlashBoot(dev)
                    dev.productId == com.wzqvip.glxsscast.diag.G26Probe.PID -> status = "AI 固件（G26）运行中"
                    else -> connect(dev)
                }
            } catch (t: Throwable) {
                reportInternalError("permissionReceiver", t)
            }
        }
    }

    /**
     * 拔插自动重连：
     * - ATTACHED：VID 0x2E09 的 GLXSS3（正常模式 2e09:0030）自动连接；
     * - DETACHED：停投屏 / 停 UVC+HID / 关 USB，后台清理线程收尾（主线程不阻塞）。
     *
     * 0.1.6 加固：
     * - 灌固件期间（[flashing]）忽略所有 attach —— 重枚举出来的 2E09 由 flash 成功回调
     *   自己等 1.5 s 后再连，避免 attach 里的 connect 和 flash 线程抢设备；
     * - detach 不再在主线程 `usb.close()`（releaseInterface 在设备已消失时会抛），
     *   改到后台线程，并先停 UVC/HID 线程。
     */
    private val attachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            try {
                when (intent.action) {
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                        // 重新插上 = 用户想用设备了：解除「断开」暂停，交给自动重连/自动连接
                        reconnectPaused = false
                        val dev = extraDevice(intent)
                        if (dev == null) {
                            Oplog.log("CONN", "attach 广播没有 UsbDevice extra")
                            return
                        }
                        if (flashing.get()) {
                            Oplog.logf(
                                "CONN", "忽略 attach（正在灌固件）dev=%s %04x:%04x",
                                dev.deviceName, dev.vendorId, dev.productId
                            )
                            status = "固件写入中，等待设备重新枚举…"
                            return
                        }
                        if (dev.vendorId == com.wzqvip.glxsscast.usb.MyriadBootLoader.BOOT_VID) {
                            status = "检测到引导模式设备"
                            // 掉回引导模式 = 固件崩溃复位；先把最后 200 条操作固化下来
                            Oplog.dumpCrash("boot_mode_03e7(attach)")
                            autoFlashBoot(dev)
                        } else if (dev.productId == com.wzqvip.glxsscast.diag.G26Probe.PID) {
                            status = "AI 固件（G26）运行中"
                            Oplog.log("CONN", "G26 固件已枚举 2e09:0041，不连接")
                        } else if (dev.vendorId == UsbLink.VID) {
                            status = "检测到眼镜（2e09:%04x），自动连接…".format(dev.productId)
                            connect(dev)
                        }
                    }
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        val dev = extraDevice(intent)
                        // 灌固件后引导设备消失 = 正常的重枚举，不当作「设备断开」清理
                        if (flashing.get() &&
                            dev != null &&
                            dev.vendorId == com.wzqvip.glxsscast.usb.MyriadBootLoader.BOOT_VID
                        ) {
                            Oplog.log("CONN", "引导设备 detach（刷写后的重枚举，预期内）")
                            return
                        }
                        // 引导设备 detach（灌固件后的重枚举）也要清理，否则会残留半开状态
                        val relevant = dev == null ||
                            dev.vendorId == UsbLink.VID ||
                            dev.vendorId == com.wzqvip.glxsscast.usb.MyriadBootLoader.BOOT_VID
                        if (relevant) handleUsbDetach(dev)
                    }
                }
            } catch (t: Throwable) {
                reportInternalError("attachReceiver", t)
            }
        }
    }

    /**
     * USB DETACHED 收尾（主线程只做「非阻塞」的部分）：
     * 1. 立刻停投屏（CastService 自己也监听 detach，这里是第二道保险）；
     * 2. 状态栏提示 + 留 crash 现场；
     * 3. UVC/HID 线程 stop（join 最多 2s）+ usb.close() 全丢到后台线程，
     *    主线程绝不阻塞（否则华为 ROM 上会 ANR / 被系统判死）。
     */
    private fun handleUsbDetach(dev: UsbDevice?) {
        try {
            Oplog.logf(
                "CONN", "detach dev=%s %04x:%04x",
                dev?.deviceName ?: "null", dev?.vendorId ?: -1, dev?.productId ?: -1
            )
            try {
                Oplog.dumpCrash("usb_detached(productId=${dev?.productId})")
            } catch (ignored: Throwable) {
            }
            reconnectPaused = false
            status = "设备已断开（等待自动重连…）"
            castInfo = "未投屏"
            uvcErr = "USB 已断开"
            // 停止投屏（避免继续往已消失的设备写帧）；失败只记日志
            try {
                if (com.wzqvip.glxsscast.cast.CastService.running) stopCastService()
            } catch (t: Throwable) {
                Oplog.logf("CAST", "detach: stop cast 异常 %s", t.javaClass.simpleName)
            }
            cleanupUsbAsync(dev, force = false)
        } catch (t: Throwable) {
            reportInternalError("handleUsbDetach", t)
        }
    }

    /**
     * 停 UVC / HID 并关 USB（后台线程，主线程不阻塞）。拔线和「断开」按钮共用。
     *
     * 竞态处理：
     * - 清理期间 [detachCleanupRunning]=true，所有打开路径（[openGated]）都会等它结束，
     *   不会在「旧 UVC/HID 还没停完」时就打开新连接；
     * - 关 USB 时持 [usbMutex]，并且 [force]=false（拔线）只关属于 [dev] 的旧连接
     *   （[UsbLink.closeIfMatches]）—— 万一新连接已经建好，不会被误关。
     * - HID 只 stop 不改 prefs.hidEnabled：重连成功后 [applyPersistedDeviceSettings] 会自动重启。
     */
    private fun cleanupUsbAsync(dev: UsbDevice?, force: Boolean) {
        if (!detachCleanupRunning.compareAndSet(false, true)) return
        Thread({
            try {
                // 拔下的不是当前连接的那台（例如引导设备 03E7 消失，而 2E09 已经连着）：
                // 什么都不停，否则会把正在用的 UVC/HID 停掉却不触发重连。
                if (!force && !usb.isStale(dev)) {
                    Oplog.logf("CONN", "cleanup: 拔下的 %s 不是当前连接，跳过", dev?.deviceName ?: "null")
                    return@Thread
                }
                try {
                    activeUvc?.stop()
                    activeUvc?.close()
                } catch (t: Throwable) {
                    Oplog.logf(
                        "UVC", "cleanup: uvc stop/close 异常 %s: %s",
                        t.javaClass.simpleName, t.message
                    )
                }
                try {
                    hidSensor?.stop()
                } catch (t: Throwable) {
                    Oplog.logf(
                        "HID", "cleanup: hid stop 异常 %s: %s",
                        t.javaClass.simpleName, t.message
                    )
                }
                runOnUiThread { hidOn = false }
                try {
                    val closed = kotlinx.coroutines.runBlocking {
                        usbMutex.withLock { if (force) { usb.close(); true } else usb.closeIfMatches(dev) }
                    }
                    Oplog.logf("CONN", "cleanup: usb close force=%b closed=%b", force, closed)
                } catch (t: Throwable) {
                    Oplog.logf(
                        "CONN", "cleanup: usb.close 异常 %s: %s",
                        t.javaClass.simpleName, t.message
                    )
                }
                Oplog.log("CONN", "usb cleanup done")
            } finally {
                detachCleanupRunning.set(false)
            }
        }, "UsbCleanup").apply { isDaemon = true }.start()
    }

    /**
     * 所有「打开 USB」的统一入口：先等正在进行的拔线/断开清理结束（最多 6 s），
     * 再在 [usbMutex] 下 open。避免清理线程把刚打开的新连接关掉。
     */
    private suspend fun openGated(dev: UsbDevice): Boolean {
        var waited = 0L
        while (detachCleanupRunning.get() && waited < 6000) {
            delay(50)
            waited += 50
        }
        if (waited > 0) Oplog.logf("CONN", "open 等清理结束 %d ms", waited)
        return usbMutex.withLock { usb.open(dev) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usb = UsbLink.get(this)
        Oplog.init(this)
        prefs = Prefs.get(this)

        // ---- 恢复持久化设置 ----
        fillMode = prefs.fillMode.coerceIn(0, 2)
        castSkipConfirm = prefs.castSkipConfirm || com.wzqvip.glxsscast.cast.CastConsent.isSkipped(this)
        castKeepConsent = prefs.castKeepConsent
        com.wzqvip.glxsscast.cast.CastService.fillMode = fillMode
        zoom = prefs.zoom
        offsetX = prefs.offsetX
        offsetY = prefs.offsetY
        applyAdjust(zoom, offsetX, offsetY, persist = false)
        flip180 = prefs.flip180
        com.wzqvip.glxsscast.cast.CastService.flip180 = flip180
        uvcFlip180 = prefs.uvcFlip180
        uvcAe = com.wzqvip.glxsscast.uvc.AeMode.from(prefs.uvcAe)
        uvcAntibanding = com.wzqvip.glxsscast.uvc.Antibanding.from(prefs.uvcAntibanding)
        uvcPhotoWidth = prefs.uvcPhotoWidth
        autoBrightness = prefs.autoBrightness
        brightness = prefs.brightness
        autoReconnect = prefs.autoReconnect
        debugIntents = prefs.debugIntents
        hidClickAction = HidAction.from(prefs.hidClickAction)
        hidLongAction = HidAction.from(prefs.hidLongAction)
        photoGps = prefs.photoGps
        gpsGranted = com.wzqvip.glxsscast.media.PhotoLocation.granted(this)
        camClickAction = HidAction.from(prefs.camClickAction)
        camLongAction = HidAction.from(prefs.camLongAction)
        if (prefs.dlnaOn) runCatching { com.wzqvip.glxsscast.dlna.DlnaService.start(this) }
            .onFailure { Oplog.logf("DLNA", "自动启动失败 %s", it.message) }
        compass.load(prefs.compassCal)
        micPick = com.wzqvip.glxsscast.record.MicPick.from(prefs.micPick)
        hidMode = if (prefs.hidMode == "interrupt") HidSensor.Mode.INTERRUPT else HidSensor.Mode.POLL
        accFsr = prefs.accFsr
        gyroFsr = prefs.gyroFsr
        hidOn = false
        volume = AudioEnh.volume(this)
        refreshAudioDevices()
        updateCrashInfo()
        // 首次运行把 APK 内置的固件解包到 filesDir/firmware（1.5 MB / IO 线程；失败只提示，不崩）
        prewarmFirmware()

        // UVC 设备需要 CAMERA 权限才会授予 USB 访问
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.CAMERA
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.CAMERA), 1)
        }
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.RECORD_AUDIO
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 2)
        }
        // 投屏通知（含「停止投屏 / 画面模式」动作）需要通知权限才可见
        if (Build.VERSION.SDK_INT >= 33 &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.POST_NOTIFICATIONS
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 3)
        }

        try {
            androidx.core.content.ContextCompat.registerReceiver(
                this, permissionReceiver, IntentFilter(UsbLink.ACTION_PERMISSION),
                // 自定义 action：只接收本 App 的 PendingIntent（系统以本 App 身份投递），
                // 不让其它 App 伪造「USB 权限已授予」广播
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (t: Throwable) {
            reportInternalError("registerReceiver(permission)", t)
        }
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        try {
            androidx.core.content.ContextCompat.registerReceiver(
                this, attachReceiver, filter,
                androidx.core.content.ContextCompat.RECEIVER_EXPORTED
            )
        } catch (t: Throwable) {
            reportInternalError("registerReceiver(attach)", t)
        }

        startAutoReconnectLoop()
        startLightSampler()
        // 进程里 USB 已经连着（Activity 被销毁后重新打开，CastService 让进程活着）：
        // 重连循环看到 isOpen 不会再走「连接成功」分支，这里按偏好恢复 HID/自动亮度。
        if (usb.isOpen) applyPersistedDeviceSettings()
        setContent { App() }
        // 实验/自动化脚本用：`am start ... --es cmd cast` 这类命令在 onCreate 后延迟执行
        window.decorView.postDelayed({
            try {
                handleDebugIntent(intent)
            } catch (t: Throwable) {
                reportInternalError("handleDebugIntent", t)
            }
        }, 800)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        try {
            handleDebugIntent(intent)
        } catch (t: Throwable) {
            reportInternalError("onNewIntent", t)
        }
    }

    /**
     * 实验 harness 入口（`diag.DebugReceiver` / `adb am start --es cmd ...`）。
     *
     * 只服务长跑实验与取证：投屏需要系统授权对话框，所以这里只负责把
     * `createScreenCaptureIntent()` 弹出来，授权仍需点一下。
     *
     * 主线程入口：整体兜 Throwable，坏命令不能杀 App。
     */
    private fun handleDebugIntent(intent: Intent?) {
        try {
            val cmd = intent?.getStringExtra("cmd") ?: return
            // MainActivity 是 exported 的：任何 App 都能带 cmd 启动它（开始录像、改偏好、
            // 推帧……）。只接受本进程转发（带令牌）或用户手动打开开关后的命令。
            val internal = intent.getStringExtra(EXTRA_DEBUG_TOKEN) == DEBUG_TOKEN
            if (!internal && !prefs.debugIntents) {
                Oplog.logf("DEBUG", "拒绝外部调试命令 cmd=%s（未开启「允许 adb 调试命令」）", cmd)
                status = "已忽略外部调试命令「$cmd」（页面底部可开启「允许 adb 调试命令」）"
                return
            }
            Oplog.logf("DEBUG", "intent cmd=%s internal=%b", cmd, internal)
            when (cmd) {
                "cast" -> {
                    if (com.wzqvip.glxsscast.cast.CastService.running) {
                        status = "投屏已在运行"
                    } else if (!usb.isOpen) {
                        status = "投屏前先连接眼镜"
                    } else {
                        status = "请求投屏授权…"
                        requestCast()
                    }
                }
                "fn_click" -> handleHidEvent(HidSensor.Event.Click(0))
                "fn_long" -> handleHidEvent(HidSensor.Event.LongPress(0))
                "photo" -> takePhoto()
                "gps_on" -> switchPhotoGps(true)
                // 不接眼镜也能测：定位后存一张灰图，走同一套写坐标的代码
                "gps_photo" -> launchSafe {
                    val gps = com.wzqvip.glxsscast.media.PhotoLocation
                    gps.start(applicationContext)
                    var n = 0
                    while (gps.current() == null && n++ < 60) delay(500)
                    val bmp = android.graphics.Bitmap.createBitmap(64, 48, android.graphics.Bitmap.Config.ARGB_8888)
                    val s = withContext(Dispatchers.IO) { GallerySaver.savePhoto(this@MainActivity, bmp, false, gps.current()) }
                    bmp.recycle()
                    if (!showUvc) gps.stop(applicationContext)
                    status = "测试图 ${if (gps.current() != null) "有坐标" else "没定到位"}：${s?.label}"
                }
                "record_uvc" -> startRecording(RecordSource.UVC)
                "glasses_off" -> setUvcGlasses(activeUvc, GLASSES_OFF)
                "glasses_hud" -> setUvcGlasses(activeUvc, GLASSES_HUD)
                "glasses_cam" -> setUvcGlasses(activeUvc, GLASSES_CAMERA)
                "record_start" -> startRecording()
                "record_stop" -> stopRecording()
                "hid_start" -> startHidSensor()
                "hid_stop" -> stopHidSensor()
                "fsr_estimate" -> estimateAccRange()
                "level_calib" -> calibrateLevel()
                "sensor_attr" -> readImuAttributes()
                "oplog_dump" -> {
                    Oplog.dumpCrash("manual")
                    updateCrashInfo()
                    status = "已写 crash_last.txt"
                }
                "status" -> readStatusFields()
                else -> status = "未知调试命令: $cmd"
            }
        } catch (t: Throwable) {
            reportInternalError("handleDebugIntent(${intent?.getStringExtra("cmd")})", t)
        }
    }

    private fun updateCrashInfo() {
        crashInfo = buildString {
            append("oplog ${Oplog.entryCount()} 条 / ${Oplog.fileSize() / 1024} KB")
            val reason = Oplog.lastCrashReason
            if (reason != null) append(" · 上次现场: $reason")
            else append(" · 暂无 crash 现场")
            // 工作线程异常原本会直接杀掉进程（闪退）；0.1.5 起被兜住并记在这里
            Oplog.lastWorkerCrash?.let { append("\n工作线程异常已兜住: $it") }
        }
    }

    private fun openCrashSnapshot() {
        val f = java.io.File(filesDir, "crash_last.txt")
        crashText = if (!f.exists()) {
            "还没有 crash_last.txt（未发生掉线/崩溃，或还没手动 dump）。\n\n" +
                "oplog.txt 路径: ${java.io.File(filesDir, "oplog.txt").absolutePath}"
        } else {
            runCatching { f.readLines().takeLast(200).joinToString("\n") }
                .getOrElse { "读取失败: ${it.message}" }
        }
        updateCrashInfo()
        crashDialog = true
    }

    override fun onDestroy() {
        // unregisterReceiver 在「注册失败/进程被复用」时会抛 IllegalArgumentException，
        // 以前这行会让 onDestroy 本身崩掉（退出 App 时闪退）
        try {
            unregisterReceiver(permissionReceiver)
        } catch (t: Throwable) {
            android.util.Log.w("MainActivity", "unregister permissionReceiver failed", t)
        }
        try {
            unregisterReceiver(attachReceiver)
        } catch (t: Throwable) {
            android.util.Log.w("MainActivity", "unregister attachReceiver failed", t)
        }
        usbPollJob?.cancel()
        usbPollJob = null
        // HID 轮询线程的回调指向本 Activity：Activity 真被销毁（返回键/系统回收）后
        // 继续跑只会泄漏本实例，新实例再启动一个就成了两个线程同时轮询。
        // 这里停掉（不改 prefs.hidEnabled），新实例的 onCreate 会按偏好重新启动。
        // stop() 会 join 最多 1.2 s，放后台线程，不卡 onDestroy。
        hidSensor?.let { s ->
            s.onReport = null
            s.onEvent = null
            hidSensor = null
            Thread({
                try {
                    s.stop()
                } catch (t: Throwable) {
                    Oplog.logf("HID", "onDestroy stop 异常 %s", t.javaClass.simpleName)
                }
            }, "HidStopOnDestroy").apply { isDaemon = true }.start()
        }
        // 录像要在进程里收尾，否则 muxer 的 mp4 索引写不完
        try {
            if (com.wzqvip.glxsscast.cast.CastService.frameTap === recorder) {
                com.wzqvip.glxsscast.cast.CastService.frameTap = null
            }
            activeUvc?.let { if (it.frameTap === recorder) it.frameTap = null }
            if (recorder.isRecording) recorder.stop()
        } catch (t: Throwable) {
            android.util.Log.w("MainActivity", "stop recorder on destroy failed", t)
        }
        // 连接是进程内共享的（CastService 可能还在用），这里不关闭
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        try {
            foreground = true
            // 每次打开/回到页面都按当前姿态重新取水平零点（符合「每次打开都按照水平」）
            zeroPending = true
            zeroSamples.clear()
            // 华为 ROM 可能不投递 USB_DEVICE_ATTACHED（或只在拿到权限后才投递）：
            // 前台每 2 秒主动扫一次 deviceList，进前台立刻扫一次。
            startUsbPoll()
            // 回到前台时如果还没连上，立刻试一次（不等 1s 轮询）
            if (!usb.isOpen && prefs.autoReconnect && !reconnectPaused) {
                launchSafe {
                    delay(300)
                    if (!usb.isOpen) tryOpenFound()
                }
            }
        } catch (t: Throwable) {
            reportInternalError("onResume", t)
        }
    }

    override fun onPause() {
        foreground = false
        usbPollJob?.cancel()
        usbPollJob = null
        super.onPause()
    }

    // ==================================================================
    // 连接 / 重连
    // ==================================================================

    /**
     * 前台 USB 轮询（2 s 一次）。
     *
     * 解决的正是「打开 App 不会自动加载固件」：华为 ROM 在眼镜处于 03E7:2150 引导模式时
     * 不一定把 `USB_DEVICE_ATTACHED` 投递给 App（也可能要等拿到权限后才投递）。
     * 轮询不依赖广播：扫 `UsbManager.deviceList` 发现引导设备 →
     * 有权限就自动灌固件，没权限只请求一次（同一个设备 id 不重复弹框）。
     */
    private fun startUsbPoll() {
        usbPollJob?.cancel()
        usbPollJob = launchSafe {
            while (isActive) {
                if (foreground) {
                    try {
                        pollUsbOnce()
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        Oplog.logf(
                            "CONN", "usb poll 异常 %s: %s",
                            t.javaClass.simpleName, (t.message ?: "").take(120)
                        )
                    }
                }
                delay(2000)
            }
        }
    }

    private suspend fun pollUsbOnce() {
        val list = withContext(Dispatchers.IO) {
            try {
                usbManager.deviceList.values.toList()
            } catch (t: Throwable) {
                Oplog.logf(
                    "CONN", "deviceList 读取失败 %s: %s",
                    t.javaClass.simpleName, t.message
                )
                null
            }
        } ?: return
        if (!foreground) return

        val boot = list.firstOrNull {
            it.vendorId == com.wzqvip.glxsscast.usb.MyriadBootLoader.BOOT_VID &&
                it.productId == com.wzqvip.glxsscast.usb.MyriadBootLoader.BOOT_PID
        }
        if (boot != null) {
            if (flashing.get()) return
            // 刚刷完（还没重枚举）的同一台引导设备不要立刻再刷一遍：给 10 s 窗口
            val recentlyFlashed = boot.deviceId == lastFlashDeviceId &&
                System.currentTimeMillis() - lastFlashFinishedAt < 10_000
            if (recentlyFlashed) return
            val hasPerm = try {
                usb.hasPermission(boot)
            } catch (t: Throwable) {
                false
            }
            if (hasPerm) {
                Oplog.logf(
                    "CONN", "poll: 发现引导模式设备 %s（广播可能没来），自动灌固件",
                    boot.deviceName
                )
                autoFlashBoot(boot)
            } else if (boot.deviceId != bootPermissionRequestedFor) {
                // 同一设备只请求一次权限，避免每 2 秒弹一次系统框
                bootPermissionRequestedFor = boot.deviceId
                Oplog.logf("CONN", "poll: 引导设备无权限，请求一次 USB 权限")
                status = "发现引导模式设备（03E7:2150），请求 USB 权限…"
                requestPermissionSafe(boot)
            }
        }
    }

    private fun autoFlashBoot(dev: UsbDevice) {
        try {
            Oplog.logf(
                "CONN", "autoFlashBoot dev=%s hasPerm=%b flashing=%b",
                dev.deviceName, usb.hasPermission(dev), flashing.get()
            )
            if (flashing.get()) {
                status = "固件正在写入，请稍候…"
                return
            }
            if (!usb.hasPermission(dev)) {
                status = "引导模式设备，请求 USB 权限…"
                requestPermissionSafe(dev)
                return
            }
            com.wzqvip.glxsscast.diag.G26Probe.take()?.let { img ->
                flashing.set(true)
                lastFlashDeviceId = dev.deviceId
                status = "试启动 ${img.name}…"
                com.wzqvip.glxsscast.usb.MyriadBootLoader.flash(this, dev, img, { _, _ -> }, { ok, msg ->
                    lastFlashFinishedAt = System.currentTimeMillis()
                    flashing.set(false)
                    Oplog.logf("CONN", "G26 试启动 ok=%b: %s", ok, msg)
                }, raw = true)
                return
            }
            status = "检测到引导模式，准备固件…"
            flashBootDevice(dev)
        } catch (t: Throwable) {
            reportInternalError("autoFlashBoot", t)
        }
    }

    /**
     * USB 权限请求的兜底：`PendingIntent` / 系统服务在部分 ROM 上会抛异常，
     * 而这个函数是在 BroadcastReceiver（主线程）里被调的 —— 抛出去就是闪退。
     */
    private fun requestPermissionSafe(dev: UsbDevice) {
        try {
            usb.requestPermission(dev)  // UsbLink 内部已用 FLAG_MUTABLE 的 PendingIntent 处理 Android 12+
        } catch (t: Throwable) {
            Oplog.logf("CONN", "requestPermission failed %s: %s", t.javaClass.simpleName, t.message)
            status = "USB 权限请求失败：${t.message}"
        }
    }

    /**
     * 灌固件前的「确保内置固件已解包」步骤。
     *
     * 把 APK 里 `assets/firmware/` 的两个文件复制到 `filesDir/firmware/`：
     * 解包/校验都在 IO 线程，失败只把 [Firmware.Result.message] 写到状态栏，不往主线程抛。
     */
    private suspend fun ensureFirmware(): Firmware.Result = withContext(Dispatchers.IO) {
        runCatching { Firmware.ensure(applicationContext) }.getOrElse {
            Firmware.Result(
                false, null,
                "固件准备失败: ${it.javaClass.simpleName}: ${it.message}"
            )
        }
    }

    /** 启动时预热：新装用户第一次进来就把固件解包好，插上眼镜时不用等 */
    private fun prewarmFirmware() {
        launchSafe {
            val r = ensureFirmware()
            firmwareInfo = if (r.ok) Firmware.describe(this@MainActivity) else "固件：不可用 —— ${r.message}"
            Oplog.logf("BOOT", "firmware prewarm ok=%b: %s", r.ok, r.message)
        }
    }

    /** 删掉 `filesDir/firmware` 缓存再重新解包（固件区被写坏/想强制校验时用） */
    private fun rebuildFirmwareCache() {
        if (firmwareBusy) return
        firmwareBusy = true
        status = "重新解包内置固件…"
        launchSafe {
            try {
                withContext(Dispatchers.IO) { Firmware.reset(applicationContext) }
                val r = ensureFirmware()
                firmwareInfo = if (r.ok) Firmware.describe(this@MainActivity) else "固件：不可用 —— ${r.message}"
                status = r.message
            } finally {
                firmwareBusy = false
            }
        }
    }

    /**
     * 给处于引导模式（03E7:2150）的眼镜灌内置固件。
     *
     * 旧实现只认 `getExternalFilesDir(null)/G25_MainFW_1.9.1.img`：普通用户装完 APK
     * 根本没有这个文件 → 无法恢复；而且文件缺失/设备被拔时的异常路径没兜底。
     * 现在统一走 APK 内置 + 私有目录，任何一步失败都给状态栏提示而不是崩。
     *
     * 0.1.6：用 [flashing] 做闸门（attach 广播 / 2s 轮询 / 权限回调都可能同时触发），
     * 传输完成后由 [onFlashFinished] 等重枚举再连接。
     */
    private fun flashBootDevice(dev: UsbDevice) {
        if (!flashing.compareAndSet(false, true)) {
            status = "固件正在写入，请稍候…"
            return
        }
        // 先记下设备 id：即使后面在「解包/校验」阶段就失败，轮询也不会对同一台
        // 引导设备每 2 秒重复触发一次
        lastFlashDeviceId = dev.deviceId
        launchSafe {
            try {
                val r = ensureFirmware()
                val img = r.file
                if (!r.ok || img == null) {
                    firmwareInfo = "固件：不可用 —— ${r.message}"
                    status = "缺少固件：${r.message}"
                    flashing.set(false)
                    lastFlashFinishedAt = System.currentTimeMillis()
                    return@launchSafe
                }
                firmwareInfo = Firmware.describe(this@MainActivity)
                // 再就地校验一次（目录可能刚被系统清理/写坏）
                val invalid = com.wzqvip.glxsscast.usb.MyriadBootLoader.validate(img)
                if (invalid != null) {
                    status = "固件不可用：$invalid"
                    flashing.set(false)
                    lastFlashFinishedAt = System.currentTimeMillis()
                    return@launchSafe
                }
                status = "正在灌固件…"
                Oplog.logf("CONN", "flash start dev=%s img=%s", dev.deviceName, img.name)
                com.wzqvip.glxsscast.usb.MyriadBootLoader.flash(
                    this@MainActivity, dev, img,
                    { p, m ->
                        runOnUiThread {
                            try {
                                status = "$p% $m"
                            } catch (ignored: Throwable) {
                            }
                        }
                    },
                    { ok, msg ->
                        runOnUiThread {
                            try {
                                onFlashFinished(dev, ok, msg)
                            } catch (t: Throwable) {
                                reportInternalError("onFlashFinished", t)
                            }
                        }
                    }
                )
            } catch (t: Throwable) {
                flashing.set(false)
                lastFlashFinishedAt = System.currentTimeMillis()
                reportInternalError("flashBootDevice", t)
            }
        }
    }

    /**
     * 灌固件结束（主线程回调）。
     *
     * - 失败：复位 [flashing] + 状态栏提示（不自动重试，避免把同一台设备刷写死循环）；
     * - 成功：设备会 03E7 → 2E09 重枚举，**先等 1.5 s**，再在后台线程反复尝试连接；
     *   连接失败只提示，绝不再走「attach → connect → 协程异常 → 闪退」这条老路。
     */
    private fun onFlashFinished(dev: UsbDevice, ok: Boolean, msg: String) {
        lastFlashDeviceId = dev.deviceId
        lastFlashFinishedAt = System.currentTimeMillis()
        if (!ok) {
            flashing.set(false)
            status = "固件加载失败：$msg"
            Oplog.logf("CONN", "flash failed: %s", msg)
            return
        }
        status = msg
        Oplog.log("CONN", "flash sent OK, waiting re-enum (1.5s)")
        launchSafe {
            // 等设备从引导模式重枚举成 2E09:0030（这期间 attach 广播会被 flashing 忽略）
            withContext(Dispatchers.IO) {
                try {
                    Thread.sleep(1500)
                } catch (ignored: InterruptedException) {
                }
            }
            flashing.set(false)
            status = "固件已灌入，等待设备重枚举…"
            Oplog.log("CONN", "flash wait done, trying connect")
            var connected = false
            for (attempt in 1..12) {
                val d = withContext(Dispatchers.IO) {
                    try {
                        usb.findDevice()
                    } catch (t: Throwable) {
                        null
                    }
                }
                if (d != null) {
                    if (!usb.hasPermission(d)) {
                        status = "固件已灌入，等待 USB 授权…"
                        requestPermissionThrottled(d)
                    } else {
                        val opened = try {
                            withContext(Dispatchers.IO) {
                                openGated(d)
                            }
                        } catch (t: Throwable) {
                            Oplog.logf(
                                "CONN", "flash 后连接异常 %s: %s",
                                t.javaClass.simpleName, t.message
                            )
                            false
                        }
                        if (opened) {
                            connected = true
                            status = "固件已灌入，已连接: ${safeProductName(d)}"
                            Oplog.log("CONN", "flash → connect OK")
                            applyPersistedDeviceSettings()
                            break
                        }
                    }
                }
                delay(700)
            }
            if (!connected) {
                status = "固件已灌入（$msg）。等设备以 2E09:0030 出现后点「连接眼镜」"
                Oplog.log("CONN", "flash done but not connected yet")
            }
        }
    }

    /** `productName` 在 USB 服务异常时会抛（部分 ROM），取名字一律走这里 */
    private fun safeProductName(dev: UsbDevice): String = try {
        dev.productName ?: dev.deviceName
    } catch (t: Throwable) {
        dev.deviceName
    }

    /**
     * 「加载固件（引导模式 03E7:2150）」按钮（主线程 Compose 回调）。
     *
     * 用户手动灌固件是**闪退报告集中的路径**：以前直接在主线程做
     * findBootDevice / hasPermission / flashBootDevice，任何一步抛异常就是闪退。
     * 现在：全部兜底 + 走 [flashing] 闸门 + 成功后等重枚举再连接。
     */
    private fun loadFirmwareManually() {
        try {
            if (flashing.get()) {
                status = "固件正在写入，请稍候…"
                return
            }
            val bootDev = try {
                com.wzqvip.glxsscast.usb.BootLoader.findBootDevice(usbManager)
            } catch (t: Throwable) {
                Oplog.logf(
                    "CONN", "findBootDevice 失败 %s: %s", t.javaClass.simpleName, t.message
                )
                null
            }
            if (bootDev == null) {
                status = if (usb.findDevice() != null) {
                    "未检测到引导模式设备（眼镜已在正常模式 2E09:0030，点「连接眼镜」）"
                } else {
                    "未检测到引导模式设备(03E7:2150)"
                }
                return
            }
            if (!usb.hasPermission(bootDev)) {
                status = "请求引导设备权限…"
                requestPermissionSafe(bootDev)
                return
            }
            Oplog.logf("CONN", "manual flash dev=%s", bootDev.deviceName)
            autoFlashBoot(bootDev)
        } catch (t: Throwable) {
            reportInternalError("loadFirmwareManually", t)
        }
    }

    /** 手动连接：先看权限，再在 IO 线程打开 */
    /** API 33 才有 getParcelableExtra(name, Class)，Android 12 及以下必须走旧重载 */
    @Suppress("DEPRECATION")
    private fun extraDevice(intent: android.content.Intent): UsbDevice? =
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(android.hardware.usb.UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            intent.getParcelableExtra(android.hardware.usb.UsbManager.EXTRA_DEVICE)
        }

    /**
     * 手动连接（主线程入口）：先看权限，再在 IO 线程打开。
     *
     * 0.1.6：设备可能刚被拔出/正在重枚举 —— 先确认它还在 deviceList，
     * 打开失败只写状态栏；`open` 本身已经不会抛（UsbLink.open 内部兜底）。
     */
    private fun connect(dev: UsbDevice) {
        try {
            reconnectPaused = false
            if (!usb.hasPermission(dev)) {
                status = "请求 USB 权限…"
                requestPermissionThrottled(dev)
                return
            }
            launchSafe {
                val present = withContext(Dispatchers.IO) {
                    try {
                        usb.isDevicePresent(dev)
                    } catch (t: Throwable) {
                        false
                    }
                }
                if (!present) {
                    status = "设备已断开（未连接）"
                    Oplog.logf("CONN", "connect: 设备已不在 deviceList %s", dev.deviceName)
                    return@launchSafe
                }
                val ok = try {
                    withContext(Dispatchers.IO) {
                        openGated(dev)
                    }
                } catch (t: Throwable) {
                    Oplog.logf(
                        "CONN", "connect/open 异常 %s: %s", t.javaClass.simpleName, t.message
                    )
                    false
                }
                status = if (ok) "已连接: ${safeProductName(dev)}" else "打开失败（设备可能被占用）"
                if (ok) applyPersistedDeviceSettings()
            }
        } catch (t: Throwable) {
            reportInternalError("connect", t)
        }
    }

    private fun requestPermissionThrottled(dev: UsbDevice) {
        val now = System.currentTimeMillis()
        if (now - lastPermissionRequestAt < 5000) return
        lastPermissionRequestAt = now
        requestPermissionSafe(dev)
    }

    /** 设过了自动亮度 / HID 的话，连接成功后恢复（失败只提示，不影响已建立的连接） */
    private fun applyPersistedDeviceSettings() {
        val ab = autoBrightness
        launchSafe {
            try {
                withContext(Dispatchers.IO) {
                    val c = usb.connection ?: return@withContext
                    usb.ensureHid()
                    LcdControl.setAutoBrightness(c, ab)
                    if (!ab) LcdControl.setBrightness(c, prefs.brightness)
                }
            } catch (t: Throwable) {
                // 设备重枚举/拔线后 controlTransfer 会抛：旧代码会变成主线程协程崩溃（闪退）
                Oplog.logf(
                    "CONN", "恢复自动亮度失败 %s: %s", t.javaClass.simpleName, t.message
                )
            }
            if ((prefs.hidEnabled || hudNeedsSensor()) && hidSensor?.running != true) {
                try {
                    startHidSensor()
                } catch (t: Throwable) {
                    Oplog.logf("HID", "自动启动 HID 失败 %s: %s", t.javaClass.simpleName, t.message)
                }
            }
        }
    }

    /** 后台重连：设备在但没打开时按指数退避重试（500ms → 15s 上限） */
    private fun startAutoReconnectLoop() {
        launchSafe {
            var attempt = 0
            while (isActive) {
                delay(1000)
                // 每轮整体兜一层：deviceList/open/close 在拔插竞态里都可能抛，
                // 以前这会变成「后台重连循环把主线程弄崩」的闪退。
                try {
                    if (!autoReconnect || !prefs.autoReconnect || reconnectPaused) {
                        attempt = 0
                        continue
                    }
                    if (usb.isOpen) {
                        // 系统没发 DETACH 广播（进程被冻/服务抢占）时，用 deviceList 自行校验
                        val d = usb.device
                        if (d != null && !usb.isDevicePresent(d)) {
                            Oplog.log("CONN", "重连循环: 已打开的设备已不在 deviceList → 按 detach 处理")
                            handleUsbDetach(d)
                        }
                        attempt = 0
                        continue
                    }
                    val dev = usb.findDevice()
                    if (dev == null) {
                        attempt = 0
                        continue
                    }
                    if (!usb.hasPermission(dev)) {
                        status = "重连: 请求 USB 权限…"
                        requestPermissionThrottled(dev)
                        attempt++
                        delay(backoffMs(attempt))
                        continue
                    }
                    val ok = try {
                        withContext(Dispatchers.IO) {
                            openGated(dev)
                        }
                    } catch (t: Throwable) {
                        Oplog.logf(
                            "CONN", "重连 open 异常 %s: %s", t.javaClass.simpleName, t.message
                        )
                        false
                    }
                    if (ok) {
                        attempt = 0
                        status = "已自动重连: %s".format(safeProductName(dev))
                        applyPersistedDeviceSettings()
                    } else {
                        attempt++
                        val wait = backoffMs(attempt)
                        status = "重连失败（第 $attempt 次），%.1fs 后重试".format(wait / 1000f)
                        delay(wait)
                    }
                } catch (t: Throwable) {
                    attempt = 0
                    Oplog.logf(
                        "CONN", "重连循环异常 %s: %s", t.javaClass.simpleName, (t.message ?: "").take(120)
                    )
                    delay(1000)
                }
            }
        }
    }

    /** 指数退避：500ms、1s、2s、4s、8s…，上限 15s */
    private fun backoffMs(attempt: Int): Long {
        val exp = (attempt - 1).coerceIn(0, 6)
        return (500L shl exp).coerceAtMost(15_000L)
    }

    private suspend fun tryOpenFound() {
        try {
            val dev = usb.findDevice() ?: return
            if (!usb.hasPermission(dev)) return
            val ok = try {
                withContext(Dispatchers.IO) { openGated(dev) }
            } catch (t: Throwable) {
                Oplog.logf(
                    "CONN", "tryOpenFound 异常 %s: %s", t.javaClass.simpleName, t.message
                )
                false
            }
            if (ok) {
                status = "已连接: ${safeProductName(dev)}"
                applyPersistedDeviceSettings()
            }
        } catch (t: Throwable) {
            Oplog.logf("CONN", "tryOpenFound 失败 %s: %s", t.javaClass.simpleName, t.message)
        }
    }

    // ==================================================================
    // LCD / EEPROM
    // ==================================================================

    private fun readStatusFields() {
        if (busy) return
        busy = true
        launchSafe {
            try {
                val st = withContext(Dispatchers.IO) {
                    val c = usb.connection ?: return@withContext null
                    LcdControl.readStatus(c)
                }
                if (st != null) {
                    statusFields = st.describe()
                    status = "读状态成功"
                    brightness = st.luminance.coerceIn(100, 254)
                } else {
                    status = "读状态失败（未连接？）"
                }
            } finally {
                // USB 在拔插竞态里会抛：busy 必须复位，否则所有按钮永久变灰
                busy = false
            }
        }
    }

    private fun readProductInfo() {
        if (busy) return
        busy = true
        launchSafe {
            try {
                val pi = withContext(Dispatchers.IO) {
                    val c = usb.connection ?: return@withContext null
                    LcdControl.readProductInfo(c)
                }
                if (pi == null) {
                    status = "读产品信息失败（0xA1/0x07 无响应）"
                } else {
                    productInfo = pi
                    productDialog = true
                    status = "产品信息: " + pi.summary()
                }
            } finally {
                busy = false
            }
        }
    }

    private fun readFirmwareVersion() {
        if (busy) return
        busy = true
        launchSafe {
            try {
                val v = withContext(Dispatchers.IO) {
                    val c = usb.connection ?: return@withContext null
                    // HID 接口的 claim 是"按 fd"的：UVC 抢走后要重新 ensureHid()
                    usb.ensureHid()
                    LcdControl.getFirmwareVersion(c)
                }
                status = if (v.isNullOrBlank()) "读固件版本失败（HID 接口被占用？）" else "真实固件版本: $v"
            } finally {
                busy = false
            }
        }
    }

    private fun openScreen() {
        launchSafe {
            val (sw, md) = withContext(Dispatchers.IO) {
                val c = usb.connection ?: return@withContext false to false
                // 原厂 LCDService.c()：屏没开就先 setSwitch(true)，再切 displayMode
                val s = LcdControl.setScreenOn(c, true)
                val m = LcdControl.setDisplayMode(c, 2)
                s to m
            }
            status = "开屏: switch=$sw mode2=$md"
            readStatusFields()
        }
    }

    /** 手动调亮度。自动亮度开着时固件一秒内就会改回去，所以同时转为手动 */
    private fun changeBrightness(v: Int) {
        brightness = v.coerceIn(100, 254)
        val b = brightness
        val wasAuto = autoBrightness
        autoBrightness = false
        prefs.autoBrightness = false
        prefs.brightness = b
        launchSafe {
            val ok = withContext(Dispatchers.IO) {
                val c = usb.connection ?: return@withContext false
                if (wasAuto) LcdControl.setAutoBrightness(c, false)
                LcdControl.setBrightness(c, b)
            }
            status = "亮度 = $b" + (if (wasAuto) "，已转为手动" else "") + if (ok) "" else "（未连接/未 ACK）"
        }
    }

    private fun hudNeedsSensor() =
        prefs.hudItems and com.wzqvip.glxsscast.dlna.VideoHud.SENSOR_ITEMS != 0

    /** HUD 选了光照 / 水平：自动打开传感器 */
    private fun onHudItems() {
        if (hudNeedsSensor() && usb.isOpen && hidSensor?.running != true) startHidSensor()
    }

    /** 手动亮度时光感是关的：HUD 要显示光照就每 5 秒取一次 */
    @Volatile private var sampledLux = -1

    private fun startLightSampler() {
        launchSafe {
            var at = 0L
            while (isActive) {
                delay(1000)
                val need = !autoBrightness && hidSensor?.running == true &&
                    prefs.hudItems and com.wzqvip.glxsscast.dlna.VideoHud.LUX != 0
                if (!need) {
                    sampledLux = -1
                    at = 0L
                    continue
                }
                val now = SystemClock.elapsedRealtime()
                if (at != 0L && now - at < 5000) continue
                at = now
                try {
                    withContext(Dispatchers.IO) {
                        val c = usb.connection ?: return@withContext
                        sampledLux = LcdControl.sampleLight(c, prefs.brightness)
                        // 取数期间用户刚好打开了自动亮度：补开
                        if (prefs.autoBrightness) LcdControl.setAutoBrightness(c, true)
                    }
                } catch (t: Throwable) {
                    Oplog.logf("CTRL", "取光照异常 %s", t.message)
                }
            }
        }
    }

    private fun setAutoBrightnessByUser(on: Boolean) {
        autoBrightness = on
        prefs.autoBrightness = on
        launchSafe {
            val ok = withContext(Dispatchers.IO) {
                val c = usb.connection ?: return@withContext false
                LcdControl.setAutoBrightness(c, on) && (on || LcdControl.setBrightness(c, prefs.brightness))
            }
            if (!on) brightness = prefs.brightness
            status = "自动亮度 = " + (if (on) "开" else "关") + if (ok) "" else "（未连接/未 ACK）"
        }
    }

    // ==================================================================
    // 投屏 / 画面调整
    // ==================================================================

    /**
     * 眼镜显示：[GLASSES_HUD] = 摄像头画面 + 参数和计时；[GLASSES_CAMERA] = 只有摄像头画面；
     * [GLASSES_OFF] = 黑屏。前两者都会停掉手机投屏，画面由眼镜固件直接上屏，不经过手机。
     * 180° 软件翻转时固件那层翻不了：摄像头画面改走手机中转，HUD 只剩信息。
     */
    private fun setUvcGlasses(cam: UvcCamera?, mode: Int, force: Boolean = false) {
        if (mode == uvcGlasses && !force) return
        cam?.gl?.setLcdSink(null)
        uvcLcdOut?.stop()
        uvcLcdOut = null
        uvcHudOut?.stop()
        uvcHudOut = null
        uvcGlasses = GLASSES_OFF
        if (mode == GLASSES_OFF) {
            blankGlasses()
            status = "眼镜显示已关"
            return
        }
        if (!usb.isOpen) {
            status = "眼镜未连接"
            return
        }
        if (com.wzqvip.glxsscast.cast.CastService.running) stopCastService()
        val direct = !flip180
        if (mode == GLASSES_HUD || direct) {
            val out = com.wzqvip.glxsscast.uvc.CameraHudOut(usb, mode == GLASSES_HUD, direct) { hudState() }
            if (!out.start()) {
                status = "眼镜显示启动失败：${out.lastError}"
                return
            }
            uvcHudOut = out
        } else {
            val gl = cam?.gl
            if (gl == null) {
                status = "摄像头 GPU 管线没起来，不能投到眼镜"
                return
            }
            val out = com.wzqvip.glxsscast.uvc.CameraLcdOut(usb)
            if (!out.start()) {
                status = "摄像头投眼镜失败：${out.lastError}"
                return
            }
            uvcLcdOut = out
            gl.setLcdSink(out)
        }
        status = if (mode == GLASSES_HUD) "眼镜显示：取景 HUD" else "眼镜显示：摄像头画面"
        uvcGlasses = mode
    }

    /** 眼镜显示关：发一帧黑并切到模式 2。留在模式 1 的话固件会自己把摄像头画面送上屏 */
    private fun blankGlasses() {
        val c = usb.connection ?: return
        if (com.wzqvip.glxsscast.cast.CastService.running || com.wzqvip.glxsscast.dlna.DlnaService.showing) return
        usb.sendFrame(LcdProtocol.frame(LcdProtocol.solid(0, 0, 0)))
        LcdControl.setDisplayMode(c, 2)
    }

    /** 开摄像头 / 换档的 vendor 前置命令会把显示模式切成 1，按当前用途改回来（IO 线程） */
    private fun restoreDisplayMode() {
        val c = usb.connection ?: return
        val casting = com.wzqvip.glxsscast.cast.CastService.running || com.wzqvip.glxsscast.dlna.DlnaService.showing
        if (!casting && uvcGlasses == GLASSES_OFF) {
            blankGlasses()
        } else {
            val mode = if (casting || flip180) 2 else 1
            Oplog.logf("UVC", "眼镜有输出，显示模式 %d -> %b", mode, LcdControl.setDisplayMode(c, mode))
        }
    }

    /** HUD 线程调用 */
    private fun hudState(): com.wzqvip.glxsscast.uvc.CameraHudOut.State {
        val (w, h) = activeUvc?.currentSize() ?: (0 to 0)
        val rec = recorder.isRecording && recorder.source == RecordSource.UVC
        return com.wzqvip.glxsscast.uvc.CameraHudOut.State(
            size = when {
                w == 0 -> "--"
                w * 9 == h * 16 -> "${h}P"
                else -> "$w×$h"
            },
            fov = if (fovSupported(w, h)) FOV_LABELS[uvcFov] else null,
            ae = uvcAe.label,
            recording = rec,
            elapsedSec = if (rec) recorder.elapsedMs / 1000 else 0,
            notice = hudNotice
        )
    }

    private fun showHudNotice(text: String, ms: Long = 1500) {
        hudNoticeJob?.cancel()
        hudNotice = text
        hudNoticeJob = launchSafe {
            delay(ms)
            hudNotice = ""
        }
    }

    private fun fovSupported(w: Int, h: Int) = (w == 1280 && h == 720) || (w == 1920 && h == 1080)

    /** 切视场：立即更新显示，连按时只把最后一档发给摄像头（原厂同样防抖） */
    private fun changeFov(level: Int, prefix: String = "") {
        val cam = activeUvc
        val (w, h) = cam?.currentSize() ?: (0 to 0)
        if (cam == null || !cam.isRunning || !fovSupported(w, h) || cam.isCapturingStill) {
            status = prefix + "现在不能切视场（需要摄像头开着且是 1280×720 或 1920×1080）"
            return
        }
        uvcFov = level
        fovJob?.cancel()
        fovJob = launchSafe {
            delay(250)
            val err = withContext(Dispatchers.IO) { cam.setFov(level) }
            if (err == null) {
                status = prefix + "视场 ${FOV_LABELS[level]}"
            } else {
                uvcFov = cam.fovLevel
                status = prefix + "切视场失败：$err"
            }
        }
    }

    /**
     * 软复位：`0xA1/0x18` 让眼镜重启回引导模式，App 的 attach 流程自动重灌固件并重连。
     * 媒体流水线卡死（控制命令正常、摄像头 0 字节）时等效于拔插。
     */
    private fun resetGlasses(cam: UvcCamera) {
        if (recorder.isRecording) stopRecording()
        setUvcGlasses(cam, GLASSES_OFF)
        showUvc = false
        uvcOptions = emptyList()
        uvcSelected = null
        uvcErr = ""
        launchSafe {
            val ok = withContext(Dispatchers.IO) {
                cam.close()
                usb.connection?.let { LcdControl.systemReset(it) } ?: false
            }
            status = if (ok) "正在复位眼镜，约 5 秒后自动重连，再打开摄像头即可" else "复位命令没有被接受，请拔插眼镜"
        }
    }

    private fun applyCameraControls() {
        prefs.uvcAe = uvcAe.id
        prefs.uvcAntibanding = uvcAntibanding.id
        val cam = activeUvc ?: return
        launchSafe {
            val ok = withContext(Dispatchers.IO) { cam.setControls(uvcAe, uvcAntibanding) }
            status = "测光 ${uvcAe.label} · 防频闪 ${uvcAntibanding.label}" + if (ok) "" else "（摄像头没有接受）"
        }
    }

    /** 停投屏：Android 12+ 后台 startService 可能抛 ForegroundServiceStartNotAllowed */
    private fun stopCastService() {
        try {
            startService(
                Intent(this, com.wzqvip.glxsscast.cast.CastService::class.java)
                    .setAction(com.wzqvip.glxsscast.cast.CastService.ACTION_STOP)
            )
        } catch (t: Throwable) {
            Oplog.logf("CAST", "stopCastService 失败 %s: %s", t.javaClass.simpleName, t.message)
        }
    }

    /**
     * 画面调整实时生效：写 CastService 静态字段（下一帧映射就用新值，不重启投屏），
     * 同时把数值持久化到 SharedPreferences（键 zoom/ox/oy）。
     */
    private fun applyAdjust(z: Float, ox: Float, oy: Float, persist: Boolean = true) {
        val zz = z.coerceIn(1f, 2f)
        val xx = ox.coerceIn(-1f, 1f)
        val yy = oy.coerceIn(-1f, 1f)
        zoom = zz
        offsetX = xx
        offsetY = yy
        val cs = com.wzqvip.glxsscast.cast.CastService
        cs.zoom = zz
        cs.offsetX = xx
        cs.offsetY = yy
        if (persist) {
            prefs.zoom = zz
            prefs.offsetX = xx
            prefs.offsetY = yy
        }
    }

    /**
     * 画面 180° 软件翻转（实时生效）：
     * 写 CastService.flip180（内部就是 LcdProtocol.flip180），下一帧投屏立即翻转；
     * 测试图 bars/solid 生成时读同一开关，所以色条也会一起翻。持久化到 Prefs.flip180。
     */
    private fun applyFlip180(on: Boolean) {
        flip180 = on
        com.wzqvip.glxsscast.cast.CastService.flip180 = on
        prefs.flip180 = on
        if (uvcGlasses != GLASSES_OFF) setUvcGlasses(activeUvc, uvcGlasses, force = true)
        status = if (on) {
            "画面已翻转 180°（软件，投屏/测试图实时生效）"
        } else {
            "画面恢复正常方向（0°）"
        }
    }

    private fun resyncOrientation() {
        startService(
            Intent(this, com.wzqvip.glxsscast.cast.CastService::class.java)
                .setAction(com.wzqvip.glxsscast.cast.CastService.ACTION_RESYNC)
        )
        status = "已请求重新适配屏幕方向"
    }

    private fun selectFillMode(m: Int) {
        fillMode = m
        com.wzqvip.glxsscast.cast.CastService.fillMode = m
        prefs.fillMode = m
        status = "画面模式: " + com.wzqvip.glxsscast.cast.CastService.modeName(m)
    }

    /**
     * 一键「AA 投屏」：把映射设成**最适合 AA** 的组合，然后在没投屏时拉起系统授权。
     *
     * - 模式 = 适应（[com.wzqvip.glxsscast.cast.CastService.MODE_AA]）：等比缩放、内容不丢；
     * - 内容区识别 = 开：先剥掉 OpenHeadUnit 的左右 letterbox 黑边，16:9 → 640×360，
     *   上下各 20 px 留边（屏高 5%），而不是旧版 cover 左右各切 13%；
     * - 缩放/偏移复位（免得沿用上次的裁剪参数）。
     *
     * 已在投屏时只切模式（下一帧生效），不会去申请第二个 MediaProjection。
     */
    private fun startAaCast() {
        com.wzqvip.glxsscast.cast.CastService.applyAaLanding()
        fillMode = com.wzqvip.glxsscast.cast.CastService.MODE_AA
        zoom = com.wzqvip.glxsscast.cast.CastService.zoom
        offsetX = com.wzqvip.glxsscast.cast.CastService.offsetX
        offsetY = com.wzqvip.glxsscast.cast.CastService.offsetY
        prefs.fillMode = fillMode
        prefs.zoom = zoom
        prefs.offsetX = offsetX
        prefs.offsetY = offsetY
        prefs.aaContentDetect = true
        com.wzqvip.glxsscast.cast.CastService.aaContent = true
        if (com.wzqvip.glxsscast.cast.CastService.running) {
            status = "已切到 AA 模式：适应 + 内容区识别（下一帧生效）"
            return
        }
        status = "AA 投屏：适应 + 内容区识别，等待系统授权…"
        requestCast(singleApp = true)
    }

    /**
     * 申请投屏。默认整个屏幕；[singleApp] = AA 投屏，要让用户选应用。
     * 上次的授权还留着（待命）就直接恢复，不弹窗。
     * 开了「从不询问」时先把系统权限调成这一次需要的状态。
     */
    private fun requestCast(singleApp: Boolean = false) {
        val svc = com.wzqvip.glxsscast.cast.CastService
        if (svc.running) {
            status = "投屏已在运行"
            return
        }
        if (svc.standby && svc.grantSingleApp == singleApp) {
            castCommand(svc.ACTION_RESUME)
            status = "投屏已启动（沿用上次授权）"
            return
        }
        pendingSingleApp = singleApp
        launchSafe {
            val consent = com.wzqvip.glxsscast.cast.CastConsent
            // 权限也可能是用户用 adb 开的：记下来，AA 临时收回后下次还能恢复
            if (consent.isSkipped(this@MainActivity)) prefs.castSkipConfirm = true
            if (prefs.castSkipConfirm) {
                withContext(Dispatchers.IO) { consent.setSkipped(this@MainActivity, !singleApp) }
            }
            // createScreenCaptureIntent / launch 在部分 ROM 上会抛（闪退）
            runCatching { mpLauncher.launch(consent.intent(projectionManager, singleApp)) }.onFailure {
                status = "投屏授权启动失败: ${it.javaClass.simpleName}: ${it.message}"
                Oplog.logf("CAST", "launch projection 失败 %s: %s", it.javaClass.simpleName, it.message)
            }
        }
    }

    private fun castCommand(action: String) {
        try {
            startService(
                Intent(this, com.wzqvip.glxsscast.cast.CastService::class.java).setAction(action)
                    .putExtra(com.wzqvip.glxsscast.cast.CastService.EXTRA_MODE, fillMode)
            )
        } catch (t: Throwable) {
            Oplog.logf("CAST", "%s 失败 %s: %s", action, t.javaClass.simpleName, t.message)
        }
    }

    private fun setSkipConfirm(on: Boolean) {
        launchSafe {
            val ok = withContext(Dispatchers.IO) {
                com.wzqvip.glxsscast.cast.CastConsent.setSkipped(this@MainActivity, on)
            }
            // 以系统里的实际状态为准：没有 root 时开关都改不动
            val now = com.wzqvip.glxsscast.cast.CastConsent.isSkipped(this@MainActivity)
            prefs.castSkipConfirm = now
            castSkipConfirm = now
            status = when {
                ok && on -> "投屏不再询问，直接投整个屏幕"
                ok -> "投屏前会先询问"
                else -> "没有 root，改不了。可以在电脑上用 adb 执行下面那条命令"
            }
        }
    }

    private fun sendAsync(payload: ByteArray) {
        if (busy) return
        busy = true
        launchSafe {
            try {
                val r = withContext(Dispatchers.IO) {
                    // 发测试图前先停止投屏，避免画面被投屏覆盖
                    if (com.wzqvip.glxsscast.cast.CastService.running) {
                        stopCastService()
                        Thread.sleep(400)
                    }
                    val c = usb.connection
                    var screenOn = false
                    var modeOk = false
                    if (c != null) {
                        // 停止投屏会把显示模式切回 1（关屏）——先切回 2（投屏）
                        modeOk = LcdControl.setDisplayMode(c, 2)
                        // 原厂 App 停止投屏后会 0xA1/0x03 关屏；关屏状态下只发帧是看不到的，必须显式开屏
                        screenOn = LcdControl.setScreenOn(c, true)
                    }
                    val sent = usb.sendFrame(LcdProtocol.frame(payload))
                    Triple(sent, screenOn, modeOk)
                }
                val sent = r.first
                val screenOn = r.second
                val modeOk = r.third
                if (sent) {
                    frames++
                    val warn = when {
                        !modeOk && !screenOn -> "（警告：开屏/显示模式都没 ACK）"
                        !screenOn -> "（警告：开屏命令没 ACK）"
                        !modeOk -> "（警告：显示模式没 ACK）"
                        else -> ""
                    }
                    status = "已发送 $frames 帧（已停止投屏）$warn"
                } else {
                    status = if (usb.isOpen) "发送失败（bulk OUT 没有写完）"
                    else "发送失败（未连接眼镜）"
                }
            } finally {
                busy = false
            }
        }
    }

    // ==================================================================
    // UVC
    // ==================================================================

    /** 枚举设备描述符里的档位 → 按保存的偏好选档 → 开始取流 */
    /**
     * 启动摄像头。没画面或报错时关掉重开，最多自动重试 [CAMERA_RETRIES] 次。
     * @param fresh 刚打开摄像头：出画面后眼镜默认显示取景 HUD（正在投屏 / 放视频时不抢屏幕）
     */
    private fun startUvc(cam: UvcCamera, fresh: Boolean = false) {
        if (cam.isCapturingStill) return
        val old = uvcOpenJob
        uvcOpenJob = launchSafe {
            old?.cancel()
            old?.join()
            uvcErr = ""
            uvcOpening = true
            try {
                var err = ""
                for (attempt in 0..CAMERA_RETRIES) {
                    if (attempt > 0) {
                        status = "摄像头没打开，自动重试 $attempt/$CAMERA_RETRIES …"
                        Oplog.logf("UVC", "自动重试 %d/%d：%s", attempt, CAMERA_RETRIES, err)
                        withContext(Dispatchers.IO) { cam.stop() }
                        delay(CAMERA_RETRY_DELAY_MS)
                    }
                    err = openUvcOnce(cam) ?: return@launchSafe
                    if (err.isEmpty()) {
                        if (fresh) {
                            // 摄像头模式要用眼镜按键，顺手打开读取
                            if (!hidOn && (camClickAction != HidAction.NONE || camLongAction != HidAction.NONE)) startHidSensor()
                            showDefaultGlasses(cam)
                        }
                        return@launchSafe
                    }
                }
                Oplog.logf("UVC", "重试 %d 次仍失败：%s", CAMERA_RETRIES, err)
                status = "摄像头没打开"
                uvcErr = "$err。已自动重试 $CAMERA_RETRIES 次，请点「更多摄像头设置」里的「复位眼镜」（不用拔线）。"
            } finally {
                uvcOpening = false
            }
        }
    }

    /** 开一次摄像头并等到连续出画面。@return 空串 = 成功，null = 在等 USB 授权（不重试），其他 = 失败原因 */
    private suspend fun openUvcOnce(cam: UvcCamera): String? {
        val dev = runCatching { cam.findDevice() }.getOrNull() ?: return "未找到眼镜"
        if (!cam.hasPermission(dev)) {
            status = "请求设备权限…"
            requestPermissionThrottled(dev)
            return null
        }
        val before = cam.frameCount()
        val res = withContext(Dispatchers.IO) {
            try {
                // 单 owner：UVC 复用 UsbLink 的连接（不再 open(dev, null) 拿第二个 fd）
                if (!usb.isOpen && !openGated(dev)) {
                    return@withContext UvcOpenResult(emptyList(), null, "USB 打开失败（${cam.lastError() ?: "设备被占用"}）")
                }
                if (!cam.prepare(dev, usb.connection)) {
                    return@withContext UvcOpenResult(emptyList(), null, "打开失败: ${cam.lastError()}")
                }
                val opts = cam.options()
                val want = opts.firstOrNull {
                    prefs.hasUvcSelection && it.matches(prefs.uvcFormat, prefs.uvcWidth, prefs.uvcHeight)
                }
                cam.setControls(uvcAe, uvcAntibanding)
                if (!cam.select(want)) {
                    return@withContext UvcOpenResult(opts, null, "协商失败: ${cam.lastError()}")
                }
                cam.start()
                UvcOpenResult(opts, cam.currentOption(), "摄像头: ${cam.negotiatedInfo()}")
            } catch (t: Throwable) {
                Oplog.logf("UVC", "打开异常 %s: %s", t.javaClass.simpleName, t.message)
                UvcOpenResult(emptyList(), null, "打开异常: ${t.javaClass.simpleName}")
            }
        }
        if (res.options.isNotEmpty()) uvcOptions = res.options
        val sel = res.selected ?: return res.status
        uvcSelected = sel
        uvcFov = 0
        // 只出一两帧就停也算失败
        val deadline = SystemClock.elapsedRealtime() + CAMERA_FRAME_WAIT_MS
        while (cam.frameCount() - before < CAMERA_OK_FRAMES) {
            if (SystemClock.elapsedRealtime() > deadline) return "摄像头没有画面"
            delay(50)
        }
        prefs.saveUvc(sel.formatName, sel.width, sel.height)
        status = res.status
        return ""
    }

    private fun showDefaultGlasses(cam: UvcCamera) {
        if (com.wzqvip.glxsscast.cast.CastService.running || com.wzqvip.glxsscast.dlna.DlnaService.showing) return
        if (uvcGlasses == GLASSES_OFF) setUvcGlasses(cam, GLASSES_HUD)
    }

    /** 下拉换档位 → 重启 UVC 流并持久化 */
    private fun selectUvc(cam: UvcCamera, opt: UvcCamera.StreamOption) {
        uvcMenuOpen = false
        if (cam.isCapturingStill) {
            status = "正在拍照，稍等再切"
            return
        }
        if (recorder.isRecording && recorder.source == RecordSource.UVC) {
            status = "录像中不能切分辨率，先停止录像"
            return
        }
        uvcOpenJob?.cancel()
        uvcErr = ""
        status = "切换档位: ${opt.label} …"
        launchSafe {
            val res: Pair<UvcCamera.StreamOption?, String> = withContext(Dispatchers.IO) {
                if (cam.restartStream(opt)) {
                    cam.currentOption() to "摄像头: ${cam.negotiatedInfo()}"
                } else {
                    null to "切换失败: ${cam.lastError()}"
                }
            }
            val sel = res.first
            if (sel != null) {
                uvcSelected = sel
                uvcFov = 0  // 重新 probe 后固件回到默认视场
                prefs.saveUvc(sel.formatName, sel.width, sel.height)
            }
            status = res.second
        }
    }

    // ==================================================================
    // HID 传感器 / Fn 按键
    // ==================================================================

    private fun startHidSensor() {
        if (!usb.isOpen) {
            status = "先连接眼镜再启动 HID"
            return
        }
        val s = hidSensor ?: HidSensor(usb).also { sensor ->
            hidSensor = sensor
            sensor.onReport = { r ->
                // HID 线程 → 主线程：主线程回调里任何异常都会闪退，这里兜住
                runOnUiThread {
                    try {
                        applySensorReport(r)
                        hidInfo = r.sensorLine(accFsr, gyroFsr)
                        hidHex = r.hex()
                        updateCompass(r)
                    } catch (t: Throwable) {
                        reportInternalError("hid.onReport", t)
                    }
                }
            }
            sensor.onEvent = { e ->
                runOnUiThread {
                    try {
                        handleHidEvent(e)
                    } catch (t: Throwable) {
                        reportInternalError("hid.onEvent", t)
                    }
                }
            }
        }
        s.accFsr = accFsr
        s.gyroFsr = gyroFsr
        if (try {
                s.start(hidMode)
            } catch (t: Throwable) {
                Oplog.logf("HID", "start 异常 %s: %s", t.javaClass.simpleName, t.message)
                false
            }
        ) {
            prefs.hidEnabled = true
            prefs.hidMode = if (s.mode == HidSensor.Mode.POLL) "poll" else "interrupt"
            hidOn = true
            // 启动即把当前姿态当作水平零点
            zeroPending = true
            zeroSamples.clear()
            status = "HID 传感器已启动（${s.mode.label}）"
            readImuAttributes()
        } else {
            status = "HID 启动失败: ${s.lastError}"
        }
    }

    private fun stopHidSensor() {
        try {
            hidSensor?.stop()
        } catch (t: Throwable) {
            Oplog.logf("HID", "stop 异常 %s: %s", t.javaClass.simpleName, t.message)
        }
        prefs.hidEnabled = false
        hidOn = false
        status = "HID 已停止"
    }

    /** 按键事件（已在主线程）：按配置执行动作 */
    private fun handleHidEvent(e: HidSensor.Event) {
        try {
            // 正在放投过来的视频：单击固定是暂停 / 继续
            if (e is HidSensor.Event.Click && com.wzqvip.glxsscast.dlna.DlnaService.togglePlay()) {
                Oplog.log("HID", "button Click → dlna play/pause")
                return
            }
            val action = when (e) {
                is HidSensor.Event.Click -> if (showUvc) camClickAction else hidClickAction
                is HidSensor.Event.LongPress -> if (showUvc) camLongAction else hidLongAction
            }
            Oplog.logf("HID", "button %s → %s", e.javaClass.simpleName, action.id)
            if (showUvc && uvcOpening && action != HidAction.NONE) {
                status = "Fn：摄像头正在打开，稍等"
                return
            }
            when (action) {
                HidAction.NONE -> status = "Fn 按键（未绑定动作）"
                HidAction.SNAPSHOT -> takePhoto("Fn：")
                HidAction.CAST_TOGGLE -> {
                    if (com.wzqvip.glxsscast.cast.CastService.running) {
                        stopCastService()
                        status = "Fn 长按：停止投屏"
                    } else if (!usb.isOpen) {
                        status = "Fn 长按：未连接眼镜，无法投屏"
                    } else {
                        status = "Fn 长按：请求投屏授权…"
                        requestCast()
                    }
                }
                HidAction.RECORD_TOGGLE -> {
                    // 摄像头开着就录摄像头，否则按「录像」里选的来源
                    if (recorder.isRecording) stopRecording()
                    else if (activeUvc?.isRunning == true) startRecording(RecordSource.UVC)
                    else startRecording()
                }
                HidAction.RECORD_START -> when {
                    recorder.isRecording -> status = "Fn：已经在录像"
                    activeUvc?.isRunning == true -> startRecording(RecordSource.UVC)
                    else -> status = "Fn：摄像头还没出画面"
                }
                HidAction.RECORD_STOP -> if (recorder.isRecording) stopRecording() else status = "Fn：没有在录像"
                HidAction.PREVIEW_CYCLE -> {
                    val i = GLASSES_MODES.indexOfFirst { it.first == uvcGlasses }
                    setUvcGlasses(activeUvc, GLASSES_MODES[(i + 1) % GLASSES_MODES.size].first)
                }
                HidAction.FOV_CYCLE -> changeFov((uvcFov + 1) % FOV_LABELS.size, "Fn：")
            }
        } catch (t: Throwable) {
            reportInternalError("handleHidEvent", t)
        }
    }

    private fun cycleHidMode() {
        val next = if (hidMode == HidSensor.Mode.POLL) HidSensor.Mode.INTERRUPT else HidSensor.Mode.POLL
        val wasRunning = hidSensor?.running == true
        if (wasRunning) stopHidSensor()
        hidMode = next
        prefs.hidMode = if (next == HidSensor.Mode.POLL) "poll" else "interrupt"
        if (wasRunning) startHidSensor()
        status = "HID 读法 = ${next.label}"
    }

    // ---------------- 量程 / 姿态可视化 ----------------

    /**
     * 把 28 B 报告换算成 UI 姿态：acc 减去「水平零点」，pitch/roll 用 docs 约定
     * （`pitch=atan2(x,hypot(y,z))`、`roll=atan2(z,y)`）算绝对角后减去零点角，
     * 气泡偏移 = 校准后 acc / |acc|（|acc| 用未校准的重力模长，静止时 ≈1g，避免零点附近抖动）。
     */
    private fun applySensorReport(r: HidSensor.Report) {
        val raw = r.acc
        lastRawAcc = raw.copyOf()
        // 刚使能的头几帧可能还是全 0，不能拿来当零点
        if (zeroPending && raw.any { it != 0 }) {
            zeroSamples.add(raw.copyOf())
            if (zeroSamples.size >= 5) {
                zeroRaw = IntArray(3) { axis -> medianOf(zeroSamples.map { it[axis] }) }
                zeroSamples.clear()
                zeroPending = false
                val z = zeroRaw!!
                Oplog.logf("HID", "水平零点(5帧中位数)=raw(%d,%d,%d)", z[0], z[1], z[2])
            }
        }
        val zero = zeroRaw ?: return
        val aScale = HidSensor.accScale(accFsr)
        val gScale = HidSensor.gyroScale(gyroFsr)
        val dx = ((raw[0] - zero[0]) * aScale).toFloat()
        val dy = ((raw[1] - zero[1]) * aScale).toFloat()
        val dz = ((raw[2] - zero[2]) * aScale).toFloat()
        val rawMag = kotlin.math.sqrt(
            raw[0].toDouble() * raw[0] + raw[1].toDouble() * raw[1] + raw[2].toDouble() * raw[2]
        ).toFloat()
        val mag = (rawMag * aScale).toFloat()
        val denom = mag.coerceAtLeast(0.05f)
        // 绝对 pitch/roll 相减：零点处严格为 0，避免 atan2(0,0) 在噪声下乱跳
        val pitch = (pitchOf(raw) - pitchOf(zero)).toFloat()
        val roll = wrapDegrees(rollOf(raw) - rollOf(zero)).toFloat()
        attitude = Attitude(
            acc = Vec3(dx, dy, dz),
            gyro = Vec3(
                (r.gyro[0] * gScale).toFloat(),
                (r.gyro[1] * gScale).toFloat(),
                (r.gyro[2] * gScale).toFloat()
            ),
            accMagG = mag,
            accRawMag = rawMag,
            pitch = pitch,
            roll = roll,
            bubbleX = (dx / denom).coerceIn(-1f, 1f),
            bubbleY = (dy / denom).coerceIn(-1f, 1f)
        )
        // 同一帧姿态喂给投屏 HUD 叠加层（息屏/后台时 HID 仍在跑 → 眼镜上的水平仪继续动）
        try {
            // 有重力就不可能三轴全 0：那是传感器没出数据，别把 0 当读数显示
            if (rawMag > 0f) com.wzqvip.glxsscast.dlna.VideoHud.pushPose(
                pitch, roll, if (autoBrightness) r.lux else sampledLux
            )
        } catch (t: Throwable) {
            Oplog.logf("CAST", "HUD pushPose 异常 %s", t.javaClass.simpleName)
        }
    }

    private fun updateCompass(r: HidSensor.Report) {
        if (compass.collecting) {
            compass.add(r.compass)
            compassInfo = "校准中：慢慢把眼镜朝各个方向转一圈\n三轴跨度 %s · 样本 %d".format(
                compass.spans().joinToString(" / "), compass.samples
            )
            return
        }
        val h = compass.heading(r.compass, r.acc)
        compassInfo = if (r.compass.all { it == 0 }) "方位：罗盘没有数据，可以拔插眼镜再试"
        else if (h == null) "方位：朝向太陡，算不出"
        else "方位：%.0f° %s%s".format(
            Locale.US, h, com.wzqvip.glxsscast.usb.Compass.name(h), if (compass.valid) "" else "（未校准，不准）"
        )
    }

    private fun toggleCompassCal() {
        if (!compass.collecting) {
            if (hidSensor?.running != true) {
                status = "先启动 HID 传感器再校准罗盘"
                return
            }
            compass.start()
        } else if (compass.finish()) {
            prefs.compassCal = compass.save()
            status = "罗盘校准完成"
        } else {
            status = "转得不够，没有保存。三个方向都要转到"
        }
        compassCollecting = compass.collecting
    }

    /** docs 约定：抬头为 +；pitch = atan2(x, hypot(y,z)) */
    private fun pitchOf(acc: IntArray): Double = Math.toDegrees(
        kotlin.math.atan2(acc[0].toDouble(), kotlin.math.hypot(acc[1].toDouble(), acc[2].toDouble()))
    )

    /** docs 约定：roll = atan2(z, y) */
    private fun rollOf(acc: IntArray): Double =
        Math.toDegrees(kotlin.math.atan2(acc[2].toDouble(), acc[1].toDouble()))

    private fun wrapDegrees(v: Double): Double = ((v + 180.0) % 360.0 + 360.0) % 360.0 - 180.0

    private fun medianOf(values: List<Int>): Int {
        val s = values.sorted()
        return if (s.size % 2 == 1) s[s.size / 2]
        else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
    }

    /** 「水平校准」：以当前姿态为零点 */
    private fun calibrateLevel() {
        val raw = lastRawAcc
        if (raw == null) {
            status = "还没有 HID 数据（先启动 HID 传感器）"
            return
        }
        zeroRaw = raw.copyOf()
        zeroPending = false
        zeroSamples.clear()
        status = "水平校准：零点 raw=(%d, %d, %d)".format(raw[0], raw[1], raw[2])
        Oplog.logf("HID", "水平校准 raw=(%d,%d,%d)", raw[0], raw[1], raw[2])
        hidSensor?.report?.let { applySensorReport(it) }
    }

    /**
     * 「自动估计量程」：采样 2 s（300ms 轮询 → 约 6–7 个新报告），
     * 用 |acc| 中位数反推 FSR（静止时 |acc|=1g → raw≈32768/FSR），取最接近档位并套用。
     */
    private fun estimateAccRange() {
        if (hidSensor?.running != true) {
            status = "先启动 HID 传感器再估计量程"
            return
        }
        if (fsrEstimating) return
        fsrEstimating = true
        fsrEstimate = "量程估计：采样 2 秒…（请把眼镜平放静止）"
        launchSafe {
            val mags = ArrayList<Double>()
            var lastPoll = -1L
            val t0 = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() - t0 < 2000) {
                val s = hidSensor
                val rep = s?.report
                val pc = s?.pollCount ?: 0L
                if (rep != null && pc != lastPoll) {
                    lastPoll = pc
                    val a = rep.acc
                    val m = kotlin.math.sqrt(
                        a[0].toDouble() * a[0] + a[1].toDouble() * a[1] + a[2].toDouble() * a[2]
                    )
                    if (m > 0.0) mags.add(m)
                }
                delay(100)
            }
            fsrEstimating = false
            val est = HidSensor.estimateAccRange(mags)
            if (est == null) {
                fsrEstimate = "量程估计失败：样本不足或 acc 全 0（先点「使能传感器」）"
                status = "量程估计失败（acc 全 0？先使能传感器）"
                return@launchSafe
            }
            selectAccFsr(est.nearestIndex, manual = false)
            fsrEstimate = String.format(
                Locale.US,
                "估计 FSR≈%.1fg（最接近 ±%dg）· 原始 |acc| 中位数≈%.0f counts · 样本 %d · 已套用",
                est.fsrG, est.nearestG, est.medianRaw, est.sampleCount
            )
            status = String.format(
                Locale.US, "量程估计：FSR≈%.1fg → 选 ±%dg（raw |acc|≈%.0f）",
                est.fsrG, est.nearestG, est.medianRaw
            )
            Oplog.logf(
                "HID", "estimate acc: fsr=%.2fg medianRaw=%.1f samples=%d -> ±%dg",
                est.fsrG, est.medianRaw, est.sampleCount, est.nearestG
            )
        }
    }

    private fun selectAccFsr(index: Int, manual: Boolean = true) {
        accFsr = index.coerceIn(0, 3)
        prefs.accFsr = accFsr
        prefs.fsrInitialized = true
        hidSensor?.accFsr = accFsr
        hidSensor?.report?.let { hidInfo = it.sensorLine(accFsr, gyroFsr) }
        if (manual) {
            fsrEstimate = "量程：acc ±${HidSensor.ACC_FSR_G[accFsr]}g（手动）"
            Oplog.logf("HID", "手动 acc FSR = ±%dg", HidSensor.ACC_FSR_G[accFsr])
        }
    }

    private fun selectGyroFsr(index: Int) {
        gyroFsr = index.coerceIn(0, 3)
        prefs.gyroFsr = gyroFsr
        prefs.fsrInitialized = true
        hidSensor?.gyroFsr = gyroFsr
        hidSensor?.report?.let { hidInfo = it.sensorLine(accFsr, gyroFsr) }
        Oplog.logf("HID", "手动 gyro FSR = ±%d°/s", HidSensor.GYRO_FSR_DPS[gyroFsr])
    }

    /** 读 `0x06` 的 IMU 属性：拿硬件真实 acc_fsr / gyro_fsr；首次连接用它初始化量程 */
    private fun readImuAttributes() {
        launchSafe {
            val attr = withContext(Dispatchers.IO) {
                val c = usb.connection ?: return@withContext null
                LcdControl.readImuAttributes(c)
            }
            if (attr == null) {
                hwFsrLine = "硬件 FSR：读取失败（0x06；可手动选量程）"
                return@launchSafe
            }
            hwFsrLine = if (attr.fsrValid) {
                "硬件 FSR：acc_fsr=${attr.accFsr}（±${HidSensor.ACC_FSR_G[attr.accFsr]}g）· " +
                    "gyro_fsr=${attr.gyroFsr}（±${HidSensor.GYRO_FSR_DPS[attr.gyroFsr]}°/s）· " +
                    "chip=0x%016x".format(Locale.US, attr.chipId)
            } else {
                "硬件 FSR：acc_fsr=${attr.accFsr} / gyro_fsr=${attr.gyroFsr} 超出 0..3，" +
                    "保留当前选择 · raw=${attr.hex()}"
            }
            Oplog.logf("HID", "0x06 %s", hwFsrLine)
            if (!prefs.fsrInitialized && attr.fsrValid) {
                accFsr = attr.accFsr
                gyroFsr = attr.gyroFsr
                prefs.accFsr = accFsr
                prefs.gyroFsr = gyroFsr
                prefs.fsrInitialized = true
                hidSensor?.accFsr = accFsr
                hidSensor?.gyroFsr = gyroFsr
                hidSensor?.report?.let { hidInfo = it.sensorLine(accFsr, gyroFsr) }
                status = "传感器量程按硬件 0x06 初始化：acc ±${HidSensor.ACC_FSR_G[accFsr]}g / " +
                    "gyro ±${HidSensor.GYRO_FSR_DPS[gyroFsr]}°/s"
                Oplog.logf(
                    "HID", "量程初始化自硬件: acc=±%dg gyro=±%d°/s",
                    HidSensor.ACC_FSR_G[accFsr], HidSensor.GYRO_FSR_DPS[gyroFsr]
                )
            }
        }
    }

    // ==================================================================
    // 录像
    // ==================================================================

    /** 录像分辨率：投屏固定 640×400（LCD 输出同一帧）；UVC 用当前出帧尺寸 */
    private fun recordSize(src: RecordSource): Pair<Int, Int> {
        if (src == RecordSource.CAST) {
            return LcdProtocol.WIDTH to LcdProtocol.HEIGHT
        }
        val sz = activeUvc?.currentSize() ?: (640 to 480)
        // H.264 要求偶数
        return (sz.first / 2 * 2).coerceAtLeast(16) to (sz.second / 2 * 2).coerceAtLeast(16)
    }

    private fun startRecording(src: RecordSource = recSource) {
        if (recorder.isRecording) return
        if (takingPhoto && src == RecordSource.UVC) {
            status = "正在拍照，稍等再录"
            return
        }
        recSource = src
        val (w, h) = recordSize(src)
        if (src == RecordSource.CAST && !com.wzqvip.glxsscast.cast.CastService.running) {
            status = "投屏未运行：录像会开始但没有帧（先「开始投屏」）"
        }
        if (src == RecordSource.UVC && activeUvc?.isRunning != true) {
            status = "UVC 未出流：录像会开始但没有帧（先「打开摄像头」）"
        }
        // 摄像头录像带眼镜麦克风；预览翻转 180° 时写旋转标记，播放方向与预览一致
        val isUvc = src == RecordSource.UVC
        // GPU 管线：编码器的输入 Surface 直接交给 CameraGl 画，不经过 CPU
        val gl = if (isUvc) activeUvc?.gl else null
        val err = recorder.start(
            src, w, h,
            withAudio = isUvc,
            rotationDegrees = if (isUvc && uvcFlip180) 180 else 0,
            surfaceSink = gl?.let { g -> { s, pts -> g.setEncoder(s, w, h, pts) } }
        )
        if (err != null) {
            recInfo = "录像启动失败: $err"
            status = "录像启动失败: $err"
            return
        }
        if (src == RecordSource.CAST) {
            com.wzqvip.glxsscast.cast.CastService.frameTap = recorder
        } else if (gl == null) {
            activeUvc?.frameTap = recorder
        }
        recPath = recorder.outputFile?.absolutePath ?: ""
        recInfo = "● REC 0.0s"
        startRecordGuard(src)
        status = "开始录像：${src.label} ${w}×$h" +
            if (recorder.audioNote.isNotEmpty()) " · ${recorder.audioNote}" else ""
    }

    /**
     * 录像看护（同原厂）：每 30 分钟自动分段（MP4 索引在结尾才写，分段后意外断电最多丢一段）；
     * 剩余空间 < 500 MB 或电量 ≤ 5% 且没在充电时自动停止并保存。
     */
    private fun startRecordGuard(src: RecordSource) {
        recGuard?.cancel()
        recGuard = launchSafe {
            while (recorder.isRecording) {
                delay(2000)
                if (!recorder.isRecording) break
                val why = VideoRecorder.stopReason(this@MainActivity)
                if (why != null) {
                    Oplog.logf("REC", "自动停止：%s", why)
                    stopRecording()
                    status = "录像已自动停止并保存：$why"
                    showHudNotice(why, 5000)
                    break
                }
                if (recorder.elapsedMs >= VideoRecorder.SEGMENT_MS) {
                    Oplog.log("REC", "自动分段")
                    stopRecording()
                    startRecording(src)
                    break
                }
            }
        }
    }

    /**
     * 停止录像。[publish] = true 时把 MP4 发布到相册 `DCIM/GLXSS3`（压力测试传 false，
     * 不往相册里塞测试文件）。
     */
    private fun stopRecording(publish: Boolean = true) {
        recGuard?.cancel()
        recGuard = null
        if (com.wzqvip.glxsscast.cast.CastService.frameTap === recorder) {
            com.wzqvip.glxsscast.cast.CastService.frameTap = null
        }
        activeUvc?.let { if (it.frameTap === recorder) it.frameTap = null }
        recorder.stop()
        val f = recorder.outputFile
        val size = f?.length() ?: 0L
        recPath = f?.absolutePath ?: ""
        recInfo = if (size > 0) {
            String.format(
                Locale.US, "已停止: %d 帧 · %.1fs · %.1f fps · %.2f MB",
                recorder.framesWritten, recorder.videoDurationUs / 1e6,
                recorder.encodedFps, size / 1048576.0
            )
        } else {
            "未产生文件: " + recorder.lastError.ifEmpty { "没有帧" }
        }
        if (size <= 0 || f == null) {
            status = recInfo
            return
        }
        if (!publish) {
            status = "录像已保存：$recPath（${size / 1024} KB）"
            return
        }
        val audio = if (recorder.hasAudio) "有声音" else recorder.audioNote.ifEmpty { "无声音" }
        launchSafe {
            val saved = withContext(Dispatchers.IO) { GallerySaver.publishVideo(this@MainActivity, f) }
            if (saved != null) {
                recPath = saved.label
                lastMedia = "录像 → ${saved.label}（${size / 1024} KB，$audio）"
                status = "录像已保存：${saved.label}"
            } else {
                status = "录像发布到相册失败，文件在 $recPath"
            }
        }
    }

    /** 拍照：当前 UVC 帧 → JPEG → 相册 `DCIM/GLXSS3`（方向与预览一致） */
    private fun takePhoto(prefix: String = "") {
        val cam = activeUvc
        if (cam == null || !cam.isRunning) {
            status = prefix + "拍照失败：摄像头没开（先「打开摄像头」）"
            return
        }
        if (takingPhoto) return
        if (uvcOpening) {
            status = prefix + "摄像头正在打开，稍等"
            return
        }
        // 录像中不切档位（会断画面），直接存当前帧；其余时候按设置切到 800 万 / 1300 万像素
        val still = if (recorder.isRecording && recorder.source == RecordSource.UVC) null
            else cam.stillOptions().firstOrNull { it.width == uvcPhotoWidth }
        takingPhoto = true
        if (still != null) {
            status = prefix + "正在拍 ${still.width}×${still.height}，拿稳约 2 秒…"
            showHudNotice("请拿稳", 8000)
        }
        launchSafe {
            try {
                var hiresFailed = false
                val saved = withContext(Dispatchers.IO) {
                    // 坐标只在开关开着时写
                    val loc = if (photoGps) com.wzqvip.glxsscast.media.PhotoLocation.current() else null
                    val save = { bmp: android.graphics.Bitmap ->
                        try {
                            GallerySaver.savePhoto(this@MainActivity, bmp, uvcFlip180, loc)?.let { it to "${bmp.width}×${bmp.height}" }
                        } finally {
                            bmp.recycle()
                        }
                    }
                    if (still != null) {
                        // 存盘和恢复预览同时进行
                        var job: kotlinx.coroutines.Deferred<Pair<GallerySaver.Saved, String>?>? = null
                        cam.captureStill(still, onExposed = {
                            runOnUiThread {
                                status = prefix + "拍好了，正在恢复预览…"
                                showHudNotice("拍好了", 2500)
                            }
                        }) { bmp -> job = this@withContext.async { save(bmp) } }
                        job?.let { return@withContext it.await() }
                        hiresFailed = true
                    }
                    cam.snapshotBitmap()?.let(save)
                }
                if (saved != null) {
                    val (m, size) = saved
                    lastMedia = "照片 $size → ${m.label}（${m.bytes / 1024} KB）"
                    status = prefix + (if (hiresFailed) "高清拍照失败，已存预览帧：" else "已拍照：") + m.label
                    if (still == null || hiresFailed) showHudNotice("已拍照")
                } else {
                    status = prefix + "拍照失败（摄像头没有新画面，或写相册失败）"
                    showHudNotice("拍照失败")
                }
                uvcFov = cam.fovLevel
            } finally {
                takingPhoto = false
            }
        }
    }

    /** 录像状态栏文字（UI 每 300ms 轮询） */
    private fun recordStatusLine(): String {
        if (!recorder.isRecording) return recInfo
        return String.format(
            Locale.US, "● REC %.1fs · %.1f fps · %d kbps · %.2f MB · 丢 %d",
            recorder.elapsedMs / 1000.0, recorder.encodedFps, recorder.bitrateKbps,
            recorder.bytesWritten / 1048576.0, recorder.framesDropped
        )
    }

    // ==================================================================
    // 音频增强
    // ==================================================================

    private fun refreshAudioDevices() {
        launchSafe {
            val list = withContext(Dispatchers.IO) {
                AudioEnh.inputDevices(this@MainActivity).map { it.line() }
            }
            micDevices = list
        }
    }

    private fun runAudioProbe() {
        status = "音频实测中（1 秒，强制 USB 麦克风）…"
        launchSafe {
            val p = withContext(Dispatchers.IO) { AudioEnh.probe(this@MainActivity, 1.0) }
            audioInfo = p.line() + if (p.usbFound) "" else " · 没有 USB 输入设备"
            status = if (p.ok) "音频实测完成" else "音频实测失败"
            refreshAudioDevices()
        }
    }

    private fun runDuplexTest() {
        status = "双向通话测试中（2 秒：播放 440Hz + 录音）…"
        launchSafe {
            val p = withContext(Dispatchers.IO) { AudioEnh.duplex(this@MainActivity, 2.0) }
            audioInfo = if (!p.ok) {
                "双向测试失败: ${p.error}"
            } else {
                String.format(
                    Locale.US,
                    "双向通话 OK：扬声器播放 440Hz %dms + 麦克风（%s）录到 RMS %d / 峰值 %.1f dBFS · 采样率 %d Hz",
                    p.tonePlayedMs, p.deviceName, p.rms, p.peakDbfs, p.sampleRate
                )
            }
            status = if (p.ok) "双向通话测试完成" else "双向通话测试失败"
            refreshAudioDevices()
        }
    }

    // ==================================================================
    // 三重并发压力测试（投屏 + UVC + 录像 30s）
    // ==================================================================

    private fun startStress() {
        if (stressRunning) {
            stressCancelled = true
            stressJob?.cancel()
            return
        }
        val castOn = com.wzqvip.glxsscast.cast.CastService.running
        val cam = activeUvc
        val uvcOn = cam?.isRunning == true
        if (!castOn && !uvcOn) {
            stressInfo = "投屏和摄像头都没开。先打开至少一个再测"
            return
        }
        val autoRec = !recorder.isRecording
        if (autoRec) {
            recSource = if (castOn) RecordSource.CAST else RecordSource.UVC
            startRecording()
            if (!recorder.isRecording) {
                stressInfo = "压力测试未启动：" + recorder.lastError.ifEmpty { "录像启动失败" }
                return
            }
        }
        stressCancelled = false
        stressRunning = true
        stressInfo = "压力测试中… 投屏${if (castOn) "运行" else "未运行"} · " +
            "UVC${if (uvcOn) "运行" else "无流"} · 录像中"
        val rec0 = recorder.framesWritten
        val uvc0 = cam?.frameCount() ?: 0L
        val cores = CpuSampler.cores()
        val cpu0 = CpuSampler.cpuMs()
        stressJob = launchSafe {
            val t0 = System.currentTimeMillis()
            var castSum = 0.0
            var castN = 0
            var uvcSum = 0.0
            var uvcN = 0
            var lastRec = rec0
            val rows = StringBuilder()
            try {
                for (i in 1..30) {
                    delay(1000)
                    val now = System.currentTimeMillis()
                    val cf = com.wzqvip.glxsscast.cast.CastService.fps
                    val uf = cam?.currentFps() ?: 0f
                    castSum += cf
                    castN++
                    uvcSum += uf
                    uvcN++
                    val dWall = (now - t0).coerceAtLeast(1)
                    val cpuPct = (CpuSampler.cpuMs() - cpu0) * 100.0 / (dWall * cores)
                    val dRec = recorder.framesWritten - lastRec
                    lastRec = recorder.framesWritten
                    rows.append(
                        String.format(
                            Locale.US, "%02ds cast=%.1ffps uvc=%.1ffps rec=+%d cpu=%.0f%%\n",
                            i, cf, uf, dRec, cpuPct
                        )
                    )
                    stressInfo = String.format(
                        Locale.US,
                        "压力测试 %2ds/30s · 投屏 %.1f fps · UVC %.1f fps · 录像 %d 帧 · CPU %.0f%%",
                        i, cf, uf, recorder.framesWritten - rec0, cpuPct
                    )
                    android.util.Log.i("Stress", rows.lineSequence().last())
                    if (!isActive) break
                }
            } finally {
                if (autoRec) {
                    runCatching { stopRecording(publish = false) }
                }
                if (stressCancelled) {
                    stressInfo = "压力测试已取消（已录帧数 ${recorder.framesWritten - rec0}）"
                } else {
                    val wall = (System.currentTimeMillis() - t0).coerceAtLeast(1)
                    val cpuMs = CpuSampler.cpuMs() - cpu0
                    val cpuPct = cpuMs * 100.0 / (wall * cores)
                    val cpuTotalPct = cpuMs * 100.0 / wall
                    val recFrames = recorder.framesWritten - rec0
                    val size = recorder.outputFile?.length() ?: 0L
                    val durS = recorder.videoDurationUs / 1e6
                    val avgCast = if (castN > 0) castSum / castN else 0.0
                    val avgUvc = if (uvcN > 0) uvcSum / uvcN else 0.0
                    val uvcFrames = (cam?.frameCount() ?: 0L) - uvc0
                    val lines = String.format(
                        Locale.US,
                        "三重并发 %.1fs（%d 核）\n" +
                            "投屏: %.1f fps（%s）\n" +
                            "UVC: %.1f fps（%s，累计 +%d 帧）\n" +
                            "录像: %d 帧 / %.1fs / %.1f fps / %.2f MB\n" +
                            "CPU: %.0f%%（%d 核归一）· %.0f%% 累计",
                        wall / 1000.0, cores,
                        avgCast, if (castOn) "运行" else "未运行",
                        avgUvc, if (uvcOn) "运行" else "无流", uvcFrames,
                        recFrames, durS, recorder.encodedFps, size / 1048576.0,
                        cpuPct, cores, cpuTotalPct
                    ) + if (recorder.lastError.isNotEmpty()) "\n备注: " + recorder.lastError else ""
                    stressInfo = lines
                    android.util.Log.i("Stress", "=== triple concurrency 30s ===\n$rows$lines")
                    // 落盘一份，adb pull 取证用
                    runCatching {
                        val dir = getExternalFilesDir(null) ?: filesDir
                        java.io.File(dir, "stress_last.txt")
                            .writeText(rows.toString() + lines + "\n")
                    }
                }
                stressRunning = false
                stressJob = null
            }
        }
    }


    // ==================================================================
    // UI
    // ==================================================================

    /**
     * 水平仪气泡（演示用，无姿态融合）：
     * 圆框 + 十字 + 中间小球；小球偏移 = 校准后 acc / |acc|（已减「水平零点」）。
     * 另画一条橙色箭头表示 gyro x/y 方向的角速度（长度 ∝ |gyro| / 满量程）。
     */
    @Composable
    private fun LevelBubble(att: Attitude, gyroFullScaleDps: Int, modifier: Modifier = Modifier) {
        val bg = Color(0xFF211A35)
        val grid = Color(0xFF4A3F73)
        val ring = Color(0xFF8B78E6)
        val ball = Color(0xFF00E5A0)
        val gyroColor = Color(0xFFFFB74D)
        Canvas(modifier) {
            val cx = size.width / 2f
            val cy = size.height / 2f
            val r = minOf(size.width, size.height) / 2f - 4.dp.toPx()
            drawCircle(bg, radius = r, center = Offset(cx, cy))
            drawCircle(ring, radius = r, center = Offset(cx, cy), style = Stroke(2.dp.toPx()))
            drawCircle(grid, radius = r * 0.66f, center = Offset(cx, cy), style = Stroke(1.dp.toPx()))
            drawCircle(grid, radius = r * 0.33f, center = Offset(cx, cy), style = Stroke(1.dp.toPx()))
            drawLine(grid, Offset(cx - r, cy), Offset(cx + r, cy), strokeWidth = 1.dp.toPx())
            drawLine(grid, Offset(cx, cy - r), Offset(cx, cy + r), strokeWidth = 1.dp.toPx())
            // 角速度指示：gyro x/y 平面，静止时几乎不显示（不做姿态融合）
            val gMag = kotlin.math.sqrt(att.gyro.x * att.gyro.x + att.gyro.y * att.gyro.y)
            if (gMag > 0.5f && gyroFullScaleDps > 0) {
                val k = (gMag / gyroFullScaleDps).coerceIn(0f, 1f)
                val ux = att.gyro.x / gMag
                val uy = att.gyro.y / gMag
                val ex = cx + ux * r * 0.9f * k
                val ey = cy + uy * r * 0.9f * k
                drawLine(gyroColor, Offset(cx, cy), Offset(ex, ey), strokeWidth = 2.dp.toPx())
                drawCircle(gyroColor, radius = 3.dp.toPx(), center = Offset(ex, ey))
            }
            // 气泡：偏移钳在 ±1，最大贴到外圈
            val bx = cx + att.bubbleX * r * 0.82f
            val by = cy + att.bubbleY * r * 0.82f
            drawCircle(ball.copy(alpha = 0.18f), radius = 15.dp.toPx(), center = Offset(bx, by))
            drawCircle(ball, radius = 9.dp.toPx(), center = Offset(bx, by))
            drawCircle(
                Color.White, radius = 9.dp.toPx(), center = Offset(bx, by),
                style = Stroke(1.dp.toPx())
            )
        }
    }

    @Composable
    fun App() {
        // 投屏时保持屏幕常亮（Activity 在前台时生效；停止投屏立刻清掉）
        androidx.compose.runtime.LaunchedEffect(Unit) {
            var keepOn = false
            while (true) {
                // Compose 协程跑在主线程：window 操作/状态读取抛异常会直接闪退
                try {
                    val on = com.wzqvip.glxsscast.cast.CastService.running
                    if (on != keepOn) {
                        keepOn = on
                        if (on) {
                            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        } else {
                            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        }
                    }
                } catch (t: Throwable) {
                    Oplog.logf("BOOT", "keepScreenOn 异常 %s: %s", t.javaClass.simpleName, t.message)
                }
                delay(500)
            }
        }

        MaterialTheme {
            if (productDialog && productInfo != null) {
                val pi = productInfo!!
                AlertDialog(
                    onDismissRequest = { productDialog = false },
                    title = { Text("EEPROM 产品信息") },
                    text = {
                        Column(
                            Modifier
                                .heightIn(max = 460.dp)
                                .verticalScroll(rememberScrollState())
                        ) {
                            Text(
                                pi.detail(),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { productDialog = false }) { Text("关闭") }
                    }
                )
            }

            if (crashDialog) {
                AlertDialog(
                    onDismissRequest = { crashDialog = false },
                    title = { Text("崩溃现场 crash_last.txt") },
                    text = {
                        Column(
                            Modifier
                                .heightIn(max = 460.dp)
                                .verticalScroll(rememberScrollState())
                        ) {
                            Text(
                                crashText,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { crashDialog = false }) { Text("关闭") }
                    }
                )
            }

            StatusPolling()
            if (showUvc) CameraHost()
            val scrolls = List(TABS.size) { rememberScrollState() }
            Scaffold(
                topBar = { TopAppBar(title = { Text("GLXSS3 Cast " + BuildConfig.VERSION_NAME) }) }
            ) { pad ->
                Column(Modifier.padding(pad).fillMaxSize()) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                    ) {
                        Box(
                            Modifier.size(10.dp)
                                .background(if (usbOpen) Color(0xFF2E9E5B) else Color(0xFF9E9E9E), CircleShape)
                        )
                        Text(status, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 4)
                        if (!usbOpen) Button(onClick = { connectByUser() }) { Text("连接") }
                    }
                    androidx.compose.material3.TabRow(selectedTabIndex = tab) {
                        TABS.forEachIndexed { i, name ->
                            androidx.compose.material3.Tab(
                                selected = tab == i, onClick = { tab = i }, text = { Text(name) }
                            )
                        }
                    }
                    Column(
                        Modifier.fillMaxSize().verticalScroll(scrolls[tab]).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        when (tab) {
                            0 -> CastTab()
                            1 -> CameraTab()
                            2 -> GlassesTab()
                            else -> AdvancedTab()
                        }
                    }
                }
            }
        }
    }

    private fun connectByUser() {
        val dev = usb.findDevice()
        if (dev == null) status = "未找到眼镜（VID 0x2E09）" else connect(dev)
    }

    /** 点标题展开 / 收起的一组设置，默认收起 */
    @Composable
    private fun Fold(title: String, content: @Composable () -> Unit) {
        val open = openFolds[title] == true
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                (if (open) "▾ " else "▸ ") + title,
                Modifier.fillMaxWidth().clickable { openFolds[title] = !open }.padding(vertical = 8.dp),
                style = MaterialTheme.typography.titleSmall
            )
            if (open) content()
        }
    }

    @Composable
    private fun Note(text: String) = Text(
        text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    /** 与当前在哪一页无关的状态轮询 */
    @Composable
    private fun StatusPolling() {
        androidx.compose.runtime.LaunchedEffect(Unit) {
            while (true) {
                try {
                    castInfo = if (com.wzqvip.glxsscast.cast.CastService.running) {
                        "投屏中: %.1f fps · 抓取 %s · 累计 %d 帧".format(
                            com.wzqvip.glxsscast.cast.CastService.fps,
                            com.wzqvip.glxsscast.cast.CastService.captureDesc.ifEmpty { "?" },
                            com.wzqvip.glxsscast.cast.CastService.frames
                        )
                    } else {
                        "未投屏"
                    }
                    usbOpen = usb.isOpen
                    batteryExempt = isBatteryExempt()
                    val nowCasting = com.wzqvip.glxsscast.cast.CastService.running
                    // 投屏自己停了（拔线、发送失败）：把原因写出来，别留着「投屏已启动」
                    if (casting && !nowCasting) {
                        com.wzqvip.glxsscast.cast.CastService.lastError.takeIf { it.isNotEmpty() }?.let { status = it }
                    }
                    casting = nowCasting
                    hidOn = hidSensor?.running == true
                    // 中断端点没数据时会自动退回控制请求，界面跟着变
                    if (hidOn) hidSensor?.let { hidMode = it.mode }
                    updateCrashInfo()
                // 通知栏「画面模式」改了服务侧模式后，回 App 时同步显示
                    val svcMode = com.wzqvip.glxsscast.cast.CastService.fillMode
                    if (svcMode != fillMode) fillMode = svcMode
                } catch (t: Throwable) {
                    Oplog.logf(
                        "CAST", "UI 状态轮询异常 %s: %s",
                        t.javaClass.simpleName, t.message
                    )
                }
                delay(500)
            }
        }

        androidx.compose.runtime.LaunchedEffect(Unit) {
            while (true) {
                try {
                    recInfo = recordStatusLine()
                    volume = AudioEnh.volume(this@MainActivity)
                } catch (t: Throwable) {
                    Oplog.logf(
                        "CAST", "录像/音量轮询异常 %s: %s",
                        t.javaClass.simpleName, t.message
                    )
                }
                delay(300)
            }
        }
    }

    /** 摄像头本体放在页面外面：切到别的页时继续取流、录像、往眼镜上显示 */
    @Composable
    private fun CameraHost() {
        val cam = com.wzqvip.glxsscast.uvc.rememberUvcCamera()
        // 摄像头开着才定位；第一次会弹权限，拒绝就关掉这个功能
        androidx.compose.runtime.LaunchedEffect(Unit) { if (photoGps && !gpsGranted) switchPhotoGps(true) }
        DisposableEffect(photoGps, gpsGranted) {
            if (photoGps && gpsGranted) com.wzqvip.glxsscast.media.PhotoLocation.start(this@MainActivity.applicationContext)
            onDispose { com.wzqvip.glxsscast.media.PhotoLocation.stop(this@MainActivity.applicationContext) }
        }
    // 录像 / 压力测试要直接挂到这台相机上（预览监听器不受影响）
        DisposableEffect(cam) {
            activeUvc = cam
            com.wzqvip.glxsscast.diag.ExpHarness.uiCamera = cam
            cam.onDisplayModeReset = { restoreDisplayMode() }
            onDispose {
                uvcOpenJob?.cancel()
                if (com.wzqvip.glxsscast.diag.ExpHarness.uiCamera === cam) {
                    com.wzqvip.glxsscast.diag.ExpHarness.uiCamera = null
                }
            // 摄像头没了还在录 = 后面全是空帧：顺手停掉并存到相册
                if (recorder.isRecording && recorder.source == RecordSource.UVC) {
                    runCatching { stopRecording() }
                }
                if (uvcGlasses != GLASSES_OFF) runCatching { setUvcGlasses(cam, GLASSES_OFF) }
                if (activeUvc === cam) activeUvc = null
            }
        }
    // 打开即出画面（以前要再点一次「枚举/启动」）
        androidx.compose.runtime.LaunchedEffect(cam) {
            if (usb.isOpen && !cam.isRunning) startUvc(cam, fresh = true)
        }
    }

    // ---------------- 投屏 ----------------

    @Composable
    private fun CastTab() {
        Button(
            onClick = {
                if (casting) {
                    stopCastService()
                    status = "已停止投屏"
                } else {
                    requestCast()
                }
            },
            enabled = usbOpen || casting,
            modifier = Modifier.fillMaxWidth()
        ) { Text(if (casting) "停止投屏" else "开始投屏（整个屏幕）") }
        if (casting) {
            Note(castInfo)
            val rec = recInfo.isNotEmpty() && recorder.isRecording && recorder.source == RecordSource.CAST
            OutlinedButton(
                onClick = {
                    when {
                        recorder.isRecording && recorder.source == RecordSource.CAST -> stopRecording()
                        recorder.isRecording -> status = "正在录摄像头，先在「摄像头」页停止"
                        else -> startRecording(RecordSource.CAST)
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (rec) "■ 停止录像 · $recInfo" else "● 录下投屏画面") }
        }
        com.wzqvip.glxsscast.uvc.ChoiceRow("画面", listOf("适应", "裁剪", "拉伸"), fillMode) { selectFillMode(it) }
        Fold("微调缩放和位置") {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "缩放 %.2f×（1.0 = 原始裁切，2.0 = 放大一倍）".format(zoom),
                    style = MaterialTheme.typography.bodySmall
                )
                Slider(
                    value = zoom,
                    onValueChange = { applyAdjust(it, offsetX, offsetY, persist = false) },
                    onValueChangeFinished = { applyAdjust(zoom, offsetX, offsetY) },
                    valueRange = 1f..2f,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "水平偏移 %+.2f（0 = 居中，向左/右微调）".format(offsetX),
                    style = MaterialTheme.typography.bodySmall
                )
                Slider(
                    value = offsetX,
                    onValueChange = { applyAdjust(zoom, it, offsetY, persist = false) },
                    onValueChangeFinished = { applyAdjust(zoom, offsetX, offsetY) },
                    valueRange = -1f..1f,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "垂直偏移 %+.2f（0 = 居中，向上/下微调）".format(offsetY),
                    style = MaterialTheme.typography.bodySmall
                )
                Slider(
                    value = offsetY,
                    onValueChange = { applyAdjust(zoom, offsetX, it, persist = false) },
                    onValueChangeFinished = { applyAdjust(zoom, offsetX, offsetY) },
                    valueRange = -1f..1f,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { applyAdjust(1f, 0f, 0f) },
                        modifier = Modifier.weight(1f)
                    ) { Text("重置") }
                    Button(
                        onClick = { resyncOrientation() },
                        modifier = Modifier.weight(1f)
                    ) { Text("重新适配方向") }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("只询问一次", style = MaterialTheme.typography.bodyMedium)
                Text(
                    if (com.wzqvip.glxsscast.cast.CastService.standby) {
                        "授权保留中，现在没有录屏。再点投屏会直接开始"
                    } else {
                        "停止投屏后保留授权，下次直接投，不用 root。App 被关掉或手机重启后要再确认一次"
                    },
                    style = MaterialTheme.typography.bodySmall
                )
            }
            if (com.wzqvip.glxsscast.cast.CastService.standby) {
                androidx.compose.material3.TextButton(onClick = {
                    castCommand(com.wzqvip.glxsscast.cast.CastService.ACTION_RELEASE)
                    status = "已收回投屏授权，下次会再询问"
                }) { Text("收回授权") }
            }
            Switch(checked = castKeepConsent, onCheckedChange = {
                castKeepConsent = it
                prefs.castKeepConsent = it
                if (!it && com.wzqvip.glxsscast.cast.CastService.standby) {
                    castCommand(com.wzqvip.glxsscast.cast.CastService.ACTION_RELEASE)
                }
            })
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("从不询问", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "开启后本 App 随时能录屏，不再弹系统确认。要 root，或在电脑上执行一次：\n" +
                        "adb shell appops set $packageName PROJECT_MEDIA allow",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Switch(checked = castSkipConfirm, onCheckedChange = { setSkipConfirm(it) })
        }
        HorizontalDivider()
        com.wzqvip.glxsscast.dlna.DlnaSection()
        BatteryRow()

        HorizontalDivider()
        com.wzqvip.glxsscast.dlna.HudSection { onHudItems() }

        HorizontalDivider()
        Fold("Android Auto 投屏") {
        // 一键「AA 投屏」：适应模式 + 内容区识别 + 无缩放偏移，再拉起系统授权
            Button(
                onClick = { startAaCast() },
                enabled = usbOpen,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    if (com.wzqvip.glxsscast.cast.CastService.running) {
                        "AA 投屏：切到「适应 + 内容区识别」（完整画面）"
                    } else {
                        "▶ AA 投屏（一键：完整 AA 画面、无裁切）"
                    }
                )
            }
            com.wzqvip.glxsscast.cast.AaCastSection { status = it }
            com.wzqvip.glxsscast.cast.CastHudSection { status = it }
        }
    }

    private fun isBatteryExempt() = getSystemService(android.os.PowerManager::class.java)
        ?.isIgnoringBatteryOptimizations(packageName) == true

    /** 忽略电池优化：绿点 = 已允许；没允许时点按钮弹系统确认框 */
    @Composable
    private fun BatteryRow() {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(10.dp)
                    .background(if (batteryExempt) Color(0xFF2E9E5B) else Color(0xFF9E9E9E), CircleShape)
            )
            Column(Modifier.weight(1f)) {
                Text("忽略电池优化")
                Note(if (batteryExempt) "已允许，息屏播放更稳定" else "未允许，息屏后系统可能限制联网和后台播放")
            }
            if (!batteryExempt) Button(onClick = { requestBatteryExempt() }) { Text("允许") }
        }
    }

    @android.annotation.SuppressLint("BatteryLife") // 不上架 Play，息屏播放需要
    private fun requestBatteryExempt() {
        val ask = Intent(
            android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            android.net.Uri.parse("package:$packageName")
        )
        val list = Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        // 有的系统没有直接确认框，退到电池优化列表
        if (listOf(ask, list).none { runCatching { startActivity(it) }.isSuccess }) {
            status = "打不开电池优化设置，请在系统设置里搜「电池优化」"
        }
    }

    // ---------------- 摄像头 ----------------

    /** 摄像头模式下的眼镜按键：动作多，用下拉选 */
    @Composable
    private fun ActionPicker(label: String, current: HidAction, onPick: (HidAction) -> Unit) {
        var open by androidx.compose.runtime.remember { mutableStateOf(false) }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
        ) {
            Text("按键$label", Modifier.widthIn(min = 56.dp), style = MaterialTheme.typography.bodySmall)
            Box(Modifier.weight(1f)) {
                OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) { Text(current.label + "  ▾") }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    HidAction.CAMERA.forEach { a ->
                        DropdownMenuItem(
                            text = { Text(a.label + if (a == current) "  ✓" else "") },
                            onClick = { open = false; onPick(a) }
                        )
                    }
                }
            }
        }
    }

    /** 打开最近一张照片 / 录像，相册里可以左右翻；还没有就打开系统相册 */
    private fun openGallery() {
        launchSafe {
            val last = withContext(Dispatchers.IO) { GallerySaver.latest(this@MainActivity) }
            val view = last?.let {
                Intent(Intent.ACTION_VIEW).setDataAndType(it.first, it.second)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val app = Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_GALLERY)
            if (listOfNotNull(view, app).none { runCatching { startActivity(it) }.isSuccess }) {
                status = "没找到相册 App，文件在 DCIM/GLXSS3"
            }
        }
    }

    @Composable
    private fun CameraTab() {
        val cam = activeUvc
        if (!showUvc || cam == null) {
            Button(
                onClick = { showUvc = true },
                enabled = usbOpen && !showUvc,
                modifier = Modifier.fillMaxWidth()
            ) { Text("打开摄像头") }
            Note("拍照、录像、在眼镜上取景。打开后切到别的页也会继续工作。")
            return
        }
        com.wzqvip.glxsscast.uvc.UvcPreview(
            cam,
            Modifier.fillMaxWidth().height(300.dp),
            flip180 = uvcFlip180,
            onError = { msg: String -> if (!uvcOpening && uvcErr.isEmpty()) uvcErr = msg }
        )
        if (uvcErr.isNotEmpty()) {
            Text(
                "⚠ " + uvcErr,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }

        // 读一次 recInfo：recorder 自己的状态变了不会触发重组
        val recUvc = recInfo.isNotEmpty() && recorder.isRecording && recorder.source == RecordSource.UVC
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = { takePhoto() },
                enabled = !takingPhoto && !uvcOpening,
                modifier = Modifier.weight(1f)
            ) { Text(if (takingPhoto) "拍照中…" else "拍照") }
            Button(
                onClick = {
                    // 现查状态：界面可能还没刷新到「录像中」
                    if (recorder.isRecording && recorder.source == RecordSource.UVC) {
                        stopRecording()
                    } else if (recorder.isRecording) {
                        status = "正在录投屏画面，先在「投屏」页停止"
                    } else if (!cam.isRunning || uvcOpening) {
                        status = "摄像头还没出画面，稍等或点「重新启动」"
                    } else {
                        startRecording(RecordSource.UVC)
                    }
                },
                colors = if (recUvc) {
                    androidx.compose.material3.ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error
                    )
                } else {
                    androidx.compose.material3.ButtonDefaults.buttonColors()
                },
                modifier = Modifier.weight(1f)
            ) { Text(if (recUvc) "■ 停止录像" else "● 录像") }
        }
        if (recUvc) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Box(
                    Modifier
                        .background(Color.Red, CircleShape)
                        .size(10.dp)
                )
                androidx.compose.foundation.layout.Spacer(Modifier.size(6.dp))
                Text(
                    recInfo,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
            }
            if (recorder.audioNote.isNotEmpty()) {
                Text(
                    "声音：" + recorder.audioNote,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        if (lastMedia.isNotEmpty()) {
            Text(
                "最近保存：$lastMedia",
                style = MaterialTheme.typography.bodySmall
            )
        }
        Text(
            "照片和录像都存在相册的「GLXSS3」里（DCIM/GLXSS3）。录像中拍照存的是当前画面尺寸。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OutlinedButton(onClick = { openGallery() }, modifier = Modifier.fillMaxWidth()) { Text("打开相册") }
        ActionPicker("短按", camClickAction) { camClickAction = it; prefs.camClickAction = it.id }
        ActionPicker("长按", camLongAction) { camLongAction = it; prefs.camLongAction = it.id }
        if (!hidOn) Note("按键读取没开，按眼镜上的键没反应。到「眼镜」页打开「读取按键和传感器」")
        com.wzqvip.glxsscast.uvc.ChoiceRow(
            "录像收声", com.wzqvip.glxsscast.record.MicPick.entries.map { it.label }, micPick.ordinal,
            enabled = !recorder.isRecording
        ) {
            micPick = com.wzqvip.glxsscast.record.MicPick.entries[it]
            prefs.micPick = micPick.id
        }
        com.wzqvip.glxsscast.uvc.ChoiceRow(
            "眼镜显示", GLASSES_MODES.map { it.second }, GLASSES_MODES.indexOfFirst { it.first == uvcGlasses }
        ) { setUvcGlasses(cam, GLASSES_MODES[it].first) }
        if (flip180 && uvcGlasses != GLASSES_OFF) {
            Text(
                "已开 180° 翻转：眼镜内直显翻不了，摄像头画面改由手机中转（会慢一些），取景 HUD 只有信息。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    // FOV 三档（原厂 setFov：1280×720 / 1920×1080 下按"请求帧率"切视场）
        val (fw, fh) = cam.currentSize()
        val fovOk = fovSupported(fw, fh)
        com.wzqvip.glxsscast.uvc.ChoiceRow(
            "视场", FOV_LABELS, if (fovOk) uvcFov else -1,
            enabled = fovOk && cam.isRunning && !takingPhoto
        ) { changeFov(it) }
        if (!fovOk) {
            Text(
                "视场切换只在 1280×720 / 1920×1080 档位可用（原厂同样限制）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        val photoOpts = listOf(3264 to "800 万", 4128 to "1300 万", 0 to "快拍")
        com.wzqvip.glxsscast.uvc.ChoiceRow(
            "照片", photoOpts.map { it.second },
            photoOpts.indexOfFirst { it.first == uvcPhotoWidth }
        ) {
            uvcPhotoWidth = photoOpts[it].first
            prefs.uvcPhotoWidth = uvcPhotoWidth
        }
        Note(if (uvcPhotoWidth == 0) "快拍：立刻存当前画面，不停顿，清晰度同预览" else "高清：眼镜要切换拍照档位，按下后拿稳约 2 秒，看到「拍好了」就能动")
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("照片写入 GPS 坐标")
                val loc by androidx.compose.runtime.produceState<android.location.Location?>(null) {
                    while (true) {
                        value = com.wzqvip.glxsscast.media.PhotoLocation.current()
                        delay(1000)
                    }
                }
                Note(
                    when {
                        !photoGps -> "关：照片里没有位置信息"
                        loc == null -> "正在定位…定到之前拍的照片没有坐标"
                        else -> "已定位，误差约 ${loc!!.accuracy.toInt()} 米。把照片原图发给别人会带上位置"
                    }
                )
            }
            Switch(checked = photoGps, onCheckedChange = { switchPhotoGps(it) })
        }
    // ---- 分辨率/格式下拉（来自设备描述符） ----
        val selLabel = uvcSelected?.label
            ?: if (uvcOptions.isEmpty()) "格式/分辨率：未枚举" else "格式/分辨率：自动"
        Box {
            OutlinedButton(
                onClick = { uvcMenuOpen = true },
                modifier = Modifier.fillMaxWidth()
            ) { Text(selLabel) }
            DropdownMenu(
                expanded = uvcMenuOpen,
                onDismissRequest = { uvcMenuOpen = false }
            ) {
                if (uvcOptions.isEmpty()) {
                    DropdownMenuItem(
                        text = { Text("摄像头启动后才有档位（点「重新启动摄像头」）") },
                        onClick = { uvcMenuOpen = false },
                        enabled = false
                    )
                }
                uvcOptions.forEach { opt ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                opt.label +
                                    if (opt == uvcSelected) "  ✓" else ""
                            )
                        },
                        onClick = { selectUvc(cam, opt) }
                    )
                }
            }
        }
        Fold("更多摄像头设置") {
            val aes = com.wzqvip.glxsscast.uvc.AeMode.entries
            com.wzqvip.glxsscast.uvc.ChoiceRow("测光", aes.map { it.label }, uvcAe.ordinal) {
                uvcAe = aes[it]
                applyCameraControls()
            }
            val abs = com.wzqvip.glxsscast.uvc.Antibanding.entries
            com.wzqvip.glxsscast.uvc.ChoiceRow("防频闪", abs.map { it.label }, uvcAntibanding.ordinal) {
                uvcAntibanding = abs[it]
                applyCameraControls()
            }
            OutlinedButton(
                onClick = { startUvc(cam) },
                modifier = Modifier.fillMaxWidth()
            ) { Text("重新启动摄像头") }

            OutlinedButton(
                onClick = { resetGlasses(cam) },
                enabled = usbOpen && !takingPhoto,
                modifier = Modifier.fillMaxWidth()
            ) { Text("复位眼镜（摄像头卡死时用，约 5 秒，不用拔线）") }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
            ) {
                Text(
                    "预览翻转 180°（仅 UVC 预览，独立开关）",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall
                )
                Switch(
                    checked = uvcFlip180,
                    onCheckedChange = {
                        uvcFlip180 = it
                        prefs.uvcFlip180 = it
                        status = if (it) "UVC 预览已翻转 180°" else "UVC 预览恢复正常方向"
                    }
                )
            }
            Button(
                onClick = {
                    val dir = java.io.File(
                        getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES), "uvc"
                    )
                    val f = java.io.File(
                        dir,
                        "uvc_raw_%d.bin".format(System.currentTimeMillis())
                    )
                    status = if (cam.startRawDump(f, 30))
                    "正在抓 30 个 URB → " + f.absolutePath
                else "抓包失败（摄像头未出流）"
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("抓原始 UVC 字节（诊断）") }
        }
        Button(
            onClick = {
                try { cam.stop(); cam.close() } catch (_: Exception) {}
                showUvc = false
                uvcOptions = emptyList()
                uvcSelected = null
                status = "摄像头已关闭"
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text("关闭摄像头") }
    }

    // ---------------- 眼镜 ----------------

    @Composable
    private fun GlassesTab() {
        Text("亮度", style = MaterialTheme.typography.titleSmall)
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("自动亮度")
                Note(if (autoBrightness) "眼镜按环境光自己调。拖动下面的滑块会转为手动" else "手动")
            }
            Switch(checked = autoBrightness, onCheckedChange = { setAutoBrightnessByUser(it) })
        }
    // 自动时滑块跟着眼镜的实际亮度走；正在拖就不跟
        var drag by androidx.compose.runtime.remember { mutableStateOf<Float?>(null) }
        androidx.compose.runtime.LaunchedEffect(autoBrightness, usbOpen) {
            while (autoBrightness && usbOpen) {
                val now = withContext(Dispatchers.IO) {
                    runCatching { usb.connection?.let { LcdControl.readStatus(it)?.luminance } }.getOrNull()
                }
                if (now != null && autoBrightness) brightness = now.coerceIn(100, 254)
                delay(2000)
            }
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
        ) {
            Slider(
                value = drag ?: brightness.toFloat(),
                onValueChange = { drag = it },
                onValueChangeFinished = {
                    drag?.let { changeBrightness(it.toInt()) }
                    drag = null
                },
                valueRange = 100f..254f,
                enabled = usbOpen,
                modifier = Modifier.weight(1f)
            )
            Text("%d%%".format((((drag ?: brightness.toFloat()) - 100f) / 154f * 100f).toInt()))
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("画面翻转 180°")
                Text(
                    if (flip180) "已翻转" else "正常方向，立即生效",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (flip180) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(checked = flip180, onCheckedChange = { applyFlip180(it) })
        }

        HorizontalDivider()
        Text("Fn 按键和传感器", style = MaterialTheme.typography.titleSmall)
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("读取按键和传感器")
                Note("关着时 Fn 键不起作用，HUD 也没有光照和水平")
            }
            Switch(
                checked = hidOn, enabled = usbOpen || hidOn,
                onCheckedChange = { if (it) startHidSensor() else stopHidSensor() }
            )
        }
        val acts = HidAction.GENERAL
        com.wzqvip.glxsscast.uvc.ChoiceRow("单击", acts.map { it.short }, acts.indexOf(hidClickAction)) {
            hidClickAction = acts[it]
            prefs.hidClickAction = acts[it].id
        }
        com.wzqvip.glxsscast.uvc.ChoiceRow("长按", acts.map { it.short }, acts.indexOf(hidLongAction)) {
            hidLongAction = acts[it]
            prefs.hidLongAction = acts[it].id
        }
        Note("放投过来的视频时，单击固定是暂停 / 继续。摄像头开着时，按「摄像头」页里的按键设置")
        if (hidOn) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
            ) {
                LevelBubble(attitude, HidSensor.GYRO_FSR_DPS[gyroFsr], Modifier.size(120.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        String.format(Locale.US, "俯仰 %+.0f°  横滚 %+.0f°", attitude.pitch, attitude.roll),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    OutlinedButton(onClick = { calibrateLevel() }) { Text("把现在设为水平") }
                }
            }
        }

        HorizontalDivider()
        Text("音量", style = MaterialTheme.typography.titleSmall)
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
        ) {
            Button(
                onClick = { volume = AudioEnh.stepVolume(this@MainActivity, -1) },
                modifier = Modifier.weight(1f)
            ) { Text("音量 −") }
            Text(volume.line(), modifier = Modifier.weight(1f))
            Button(
                onClick = { volume = AudioEnh.stepVolume(this@MainActivity, +1) },
                modifier = Modifier.weight(1f)
            ) { Text("音量 +") }
        }

        HorizontalDivider()
        Text("连接", style = MaterialTheme.typography.titleSmall)
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(onClick = { connectByUser() }, enabled = !usbOpen, modifier = Modifier.weight(1f)) { Text("连接眼镜") }
            Button(
                onClick = {
                    reconnectPaused = true
                    status = "已断开（自动重连暂停；插拔或点「连接眼镜」恢复）"
                // 先停投屏，再在后台停 UVC/HID 并关 USB：以前这里直接在主线程
                // usb.close()，HID/UVC 线程不停（HID 之后再也起不来），
                // 而且 close 要等正在发的 1 MB 帧（最长 5 s）→ 主线程卡顿。
                    try {
                        if (com.wzqvip.glxsscast.cast.CastService.running) stopCastService()
                    } catch (t: Throwable) {
                        Oplog.logf("CAST", "断开: stop cast 异常 %s", t.javaClass.simpleName)
                    }
                    cleanupUsbAsync(null, force = true)
                },
                modifier = Modifier.weight(1f)
            ) { Text("断开") }
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
        ) {
            Text("拔插自动重连", modifier = Modifier.weight(1f))
            Switch(
                checked = autoReconnect,
                onCheckedChange = {
                    autoReconnect = it
                    prefs.autoReconnect = it
                    status = if (it) "自动重连已开启" else "自动重连已关闭"
                }
            )
        }
    }

    // ---------------- 高级 ----------------

    @Composable
    private fun AdvancedTab() {
        Note("诊断和测试用，平时不用动。")
        Fold("扫码和 AI 实验") {
            com.wzqvip.glxsscast.ai.AiLabSection(
                usbOpen = usbOpen,
                openCamera = { showUvc = true },
                camera = { activeUvc },
                beforeAi = {
                    if (recorder.isRecording) runCatching { stopRecording() }
                    if (com.wzqvip.glxsscast.cast.CastService.running) stopCastService()
                    showUvc = false
                }
            )
        }
        Fold("眼镜状态和版本") {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { readStatusFields() },
                    enabled = usbOpen && !busy,
                    modifier = Modifier.weight(1f)
                ) { Text("读取状态") }


                Button(
                    onClick = { readProductInfo() },
                    enabled = usbOpen && !busy,
                    modifier = Modifier.weight(1f)
                ) { Text("读产品信息") }
            }

            Button(
                onClick = { openScreen() },
                enabled = usbOpen,
                modifier = Modifier.fillMaxWidth()
            ) { Text("开屏（switch=1 + 显示模式 2）") }
            Button(
                onClick = { readFirmwareVersion() },
                enabled = usbOpen && !busy,
                modifier = Modifier.fillMaxWidth()
            ) { Text("读取真实固件版本") }
            if (statusFields.isNotEmpty()) {
                Text(
                    statusFields,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
        Fold("固件") {
            Text(
                firmwareInfo,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )
            Button(
                onClick = { loadFirmwareManually() },
                modifier = Modifier.fillMaxWidth()
            ) { Text("加载固件（引导模式 03E7:2150）") }
            OutlinedButton(
                onClick = { rebuildFirmwareCache() },
                enabled = !firmwareBusy,
                modifier = Modifier.fillMaxWidth()
            ) { Text("重新解包内置固件（sha256 校验）") }

            Text(
                "固件卡死（UVC 无帧 / 投屏和色条都没画面，但 USB 还能查状态）时：\n" +
                    "① 先点摄像头卡片里的「复位眼镜」；没反应再拔插眼镜 USB → 设备会以 03E7:2150 出现；\n" +
                    "② App 会自动灌内置固件（约 2 秒），等它重新枚举成 2E09:0030；\n" +
                    "③ 再点「连接眼镜」，然后开摄像头 / 发色条。\n" +
                    "固件随 APK 分发、首次启动解包到应用私有目录，不需要 adb push。\n" +
                    "仓库与原理/证据: https://github.com/wzqvip/glxss3-GLXSSME-rebuild\n开发者 bilibili: 塔可Tacoin",
                style = MaterialTheme.typography.bodySmall
            )
        }
        Fold("测试图（会先停止投屏）") {
            Button(
                onClick = { sendAsync(LcdProtocol.bars()) },
                enabled = usbOpen && !busy,
                modifier = Modifier.fillMaxWidth()
            ) { Text("发送测试色条") }

            Button(
                onClick = { sendAsync(LcdProtocol.solid(0x18, 0x88, 0xFF)) },
                enabled = usbOpen && !busy,
                modifier = Modifier.fillMaxWidth()
            ) { Text("发送纯色 (蓝)") }

            Button(
                onClick = { sendAsync(LcdProtocol.solid(0, 0, 0)) },
                enabled = usbOpen && !busy,
                modifier = Modifier.fillMaxWidth()
            ) { Text("发送黑屏") }
        }
        Fold("传感器数据") {
            OutlinedButton(
                onClick = { cycleHidMode() },
                modifier = Modifier.fillMaxWidth()
            ) { Text("读法: ${hidMode.label}") }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(Modifier.weight(1f)) {
                    OutlinedButton(
                        onClick = { accFsrMenu = true },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("acc ±${HidSensor.ACC_FSR_G[accFsr]}g") }
                    DropdownMenu(
                        expanded = accFsrMenu,
                        onDismissRequest = { accFsrMenu = false }
                    ) {
                        HidSensor.ACC_FSR_G.forEachIndexed { i, g ->
                            DropdownMenuItem(
                                text = { Text("±${g}g" + if (i == accFsr) " ✓" else "") },
                                onClick = { selectAccFsr(i); accFsrMenu = false }
                            )
                        }
                    }
                }
                Box(Modifier.weight(1f)) {
                    OutlinedButton(
                        onClick = { gyroFsrMenu = true },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("gyro ±${HidSensor.GYRO_FSR_DPS[gyroFsr]}°/s") }
                    DropdownMenu(
                        expanded = gyroFsrMenu,
                        onDismissRequest = { gyroFsrMenu = false }
                    ) {
                        HidSensor.GYRO_FSR_DPS.forEachIndexed { i, d ->
                            DropdownMenuItem(
                                text = { Text("±${d}°/s" + if (i == gyroFsr) " ✓" else "") },
                                onClick = { selectGyroFsr(i); gyroFsrMenu = false }
                            )
                        }
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
            ) {
                Text(compassInfo, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { toggleCompassCal() }) {
                    Text(if (compassCollecting) "完成校准" else "校准罗盘")
                }
            }
            Text(
                hwFsrLine,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { estimateAccRange() },
                    enabled = !fsrEstimating,
                    modifier = Modifier.weight(1f)
                ) { Text(if (fsrEstimating) "采样中…" else "自动估计量程") }
            }
            Text(
                fsrEstimate,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )
            Text(
                String.format(
                    Locale.US, "|acc| = %.2f g  (raw %.0f)",
                    attitude.accMagG, attitude.accRawMag
                ),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )
            Text(
                String.format(
                    Locale.US, "acc = (%.2f, %.2f, %.2f) g",
                    attitude.acc.x, attitude.acc.y, attitude.acc.z
                ),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )
            Text(
                String.format(
                    Locale.US, "gyro = (%.0f, %.0f, %.0f) °/s",
                    attitude.gyro.x, attitude.gyro.y, attitude.gyro.z
                ),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )
            Text(
                hidInfo,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )
            if (hidHex.isNotEmpty()) {
                Text(
                    "raw: $hidHex",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
        Fold("声音测试") {
            Button(
                onClick = {
                    launchSafe {
                        val r = withContext(Dispatchers.IO) { Peripherals.micRms() }
                        status = if (r < 0) "麦克风不可用" else "麦克风 RMS = " + r
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("麦克风电平测试") }

            Button(
                onClick = {
                    launchSafe {
                        val ok = withContext(Dispatchers.IO) {
                            Peripherals.playTone(440.0, 1.0)
                        }
                        status = if (ok) "已播放 440Hz（应走眼镜扬声器）" else "播放失败"
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("播放测试音（眼镜扬声器）") }
            Button(
                onClick = { refreshAudioDevices() },
                modifier = Modifier.fillMaxWidth()
            ) { Text("刷新输入设备（USB 麦克风优先）") }
            if (micDevices.isNotEmpty()) {
                Text(
                    micDevices.joinToString("\n"),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
            } else {
                Text(
                    "未发现输入设备（或 RECORD_AUDIO 未授权）",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { runAudioProbe() },
                    modifier = Modifier.weight(1f)
                ) { Text("实测 1s（采样率/RMS）") }
                Button(
                    onClick = { runDuplexTest() },
                    modifier = Modifier.weight(1f)
                ) { Text("双向通话 2s") }
            }
            Text(
                audioInfo,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )
        }
        Fold("压力测试（投屏 + 摄像头 + 录像 30 秒）") {
            Button(
                onClick = { startStress() },
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (stressRunning) "中止压力测试" else "开始压力测试（30 秒）") }
            if (stressInfo.isNotEmpty()) {
                Text(
                    stressInfo,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
        Fold("日志和调试命令") {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
            ) {
                Text(
                    "允许 adb 调试命令（am start --es cmd …）",
                    modifier = Modifier.weight(1f)
                )
                Switch(
                    checked = debugIntents,
                    onCheckedChange = {
                        debugIntents = it
                        prefs.debugIntents = it
                        status = if (it) {
                            "已允许外部调试命令（其它 App 也能触发，用完请关掉）"
                        } else {
                            "已关闭外部调试命令"
                        }
                    }
                )
            }
            Text(
                crashInfo,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { openCrashSnapshot() },
                    modifier = Modifier.weight(1f)
                ) { Text("查看 crash_last.txt") }
                Button(
                    onClick = {
                        Oplog.dumpCrash("manual")
                        updateCrashInfo()
                        status = "已写入 crash_last.txt（最后 200 条）"
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("立即 dump") }
            }
        }
    }
}
