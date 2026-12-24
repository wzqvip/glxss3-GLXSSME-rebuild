package com.wzqvip.glxsscast.settings

import android.content.Context

/**
 * 全部持久化设置（SharedPreferences 文件 `prefs`）。
 *
 * 收录：
 *  - 画面模式 / 画面调整（zoom、offsetX、offsetY）—— 原有
 *  - 画面 180° 软件翻转（投屏 + 测试图）与 UVC 预览独立翻转
 *  - UVC 分辨率与像素格式（按 `格式名 + 宽 + 高` 记住，换档位时不依赖描述符 index）
 *  - 自动亮度开关
 *  - HID 监听开关
 *  - 自动重连开关
 *
 * 所有 setter 立即写入（apply），重启 App 后由 [MainActivity] / [CastService] 恢复。
 */
class Prefs private constructor(ctx: Context) {

    private val sp = ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    companion object {
        const val FILE = "prefs"

        // ---- SharedPreferences key ----
        private const val KEY_MODE = "mode"
        private const val KEY_ZOOM = "zoom"
        private const val KEY_OX = "ox"
        private const val KEY_OY = "oy"
        private const val KEY_FLIP180 = "flip180"
        private const val KEY_UVC_FLIP180 = "uvc_flip180"
        private const val KEY_UVC_FORMAT = "uvc_format"
        private const val KEY_UVC_W = "uvc_w"
        private const val KEY_UVC_H = "uvc_h"
        private const val KEY_UVC_AE = "uvc_ae"
        private const val KEY_UVC_AB = "uvc_antibanding"
        private const val KEY_UVC_PHOTO_W = "uvc_photo_w"
        private const val KEY_AUTO_BRIGHT = "auto_brightness"
        private const val KEY_HID = "hid_enabled"
        private const val KEY_HID_MODE = "hid_read"
        private const val KEY_HID_CLICK = "hid_click_action"
        private const val KEY_HID_LONG = "hid_long_action"
        private const val KEY_AUTO_RECONNECT = "auto_reconnect"
        private const val KEY_ACC_FSR = "acc_fsr"
        private const val KEY_GYRO_FSR = "gyro_fsr"
        private const val KEY_FSR_INIT = "fsr_initialized"
        // Android Auto 投屏：内容区识别 + HUD 叠加
        private const val KEY_AA_CONTENT = "aa_content"
        private const val KEY_DEBUG_INTENTS = "debug_intents"

        @Volatile private var inst: Prefs? = null
        fun get(ctx: Context): Prefs =
            inst ?: synchronized(this) {
                inst ?: Prefs(ctx).also { inst = it }
            }
    }

    // ---- 画面模式 / 调整 ----
    var fillMode: Int
        get() = sp.getInt(KEY_MODE, 1)
        set(v) { sp.edit().putInt(KEY_MODE, v).apply() }

    var zoom: Float
        get() = sp.getFloat(KEY_ZOOM, 1f).coerceIn(1f, 2f)
        set(v) { sp.edit().putFloat(KEY_ZOOM, v.coerceIn(1f, 2f)).apply() }

    var offsetX: Float
        get() = sp.getFloat(KEY_OX, 0f).coerceIn(-1f, 1f)
        set(v) { sp.edit().putFloat(KEY_OX, v.coerceIn(-1f, 1f)).apply() }

    var offsetY: Float
        get() = sp.getFloat(KEY_OY, 0f).coerceIn(-1f, 1f)
        set(v) { sp.edit().putFloat(KEY_OY, v.coerceIn(-1f, 1f)).apply() }

    /**
     * 画面 180° 软件翻转（投屏 + 测试色条共用）。
     *
     * 不用设备侧 roll：原厂 SDK 的 `setRoll` 实际是 0xA1/0x03（见 LcdControl），
     * 我们之前发 0x02 只是屏开关，实测无方向效果。
     */
    var flip180: Boolean
        get() = sp.getBoolean(KEY_FLIP180, false)
        set(v) { sp.edit().putBoolean(KEY_FLIP180, v).apply() }

    /** UVC 预览独立翻转（默认关，不影响投屏/测试图） */
    var uvcFlip180: Boolean
        get() = sp.getBoolean(KEY_UVC_FLIP180, false)
        set(v) { sp.edit().putBoolean(KEY_UVC_FLIP180, v).apply() }

    // ---- UVC 分辨率/格式选择（按名字+尺寸匹配） ----
    var uvcFormat: String
        get() = sp.getString(KEY_UVC_FORMAT, "") ?: ""
        set(v) { sp.edit().putString(KEY_UVC_FORMAT, v).apply() }

    var uvcWidth: Int
        get() = sp.getInt(KEY_UVC_W, 0)
        set(v) { sp.edit().putInt(KEY_UVC_W, v).apply() }

    var uvcHeight: Int
        get() = sp.getInt(KEY_UVC_H, 0)
        set(v) { sp.edit().putInt(KEY_UVC_H, v).apply() }

    /** 是否已经保存过 UVC 档位 */
    val hasUvcSelection: Boolean get() = uvcWidth > 0 && uvcHeight > 0 && uvcFormat.isNotEmpty()

    fun saveUvc(formatName: String, w: Int, h: Int) {
        sp.edit()
            .putString(KEY_UVC_FORMAT, formatName)
            .putInt(KEY_UVC_W, w)
            .putInt(KEY_UVC_H, h)
            .apply()
    }

    /** 测光（AeMode.id，默认中央重点，同原厂） */
    var uvcAe: Int
        get() = sp.getInt(KEY_UVC_AE, 1)
        set(v) { sp.edit().putInt(KEY_UVC_AE, v).apply() }

    /** DLNA 接收端开关：打开 App 时自动启动 */
    var dlnaOn: Boolean
        get() = sp.getBoolean("dlna_on", false)
        set(v) { sp.edit().putBoolean("dlna_on", v).apply() }

    /** DLNA 画面模式（VideoLcd.Fit 的序号）：0 适应，1 裁切，2 拉伸 */
    var dlnaFit: Int
        get() = sp.getInt("dlna_fit", 0)
        set(v) { sp.edit().putInt("dlna_fit", v).apply() }

    /** HUD 内容（VideoHud 的位掩码），默认只有时间；0 = 关 */
    var hudItems: Int
        get() = sp.getInt("dlna_hud_items", 1)
        set(v) {
            val old = hudItems
            sp.edit().putInt("dlna_hud_items", v).putInt("hud_items_last", if (v != 0) v else if (old != 0) old else 1).apply()
        }

    /** 一键开关 HUD，打开时恢复上次选的内容。返回是否已打开 */
    fun toggleHud(): Boolean {
        hudItems = if (hudItems != 0) 0 else sp.getInt("hud_items_last", 1)
        return hudItems != 0
    }

    /** HUD 位置：0 右上，1 左上，2 右下，3 左下 */
    var hudCorner: Int
        get() = sp.getInt("dlna_hud_corner", 0)
        set(v) { sp.edit().putInt("dlna_hud_corner", v).apply() }

    /** HUD 字号：0 小，1 中，2 大 */
    var hudSize: Int
        get() = sp.getInt("dlna_hud_size", 1)
        set(v) { sp.edit().putInt("dlna_hud_size", v).apply() }

    /** HUD 不透明度（%） */
    var hudAlpha: Int
        get() = sp.getInt("dlna_hud_alpha", 100)
        set(v) { sp.edit().putInt("dlna_hud_alpha", v).apply() }

    /** 停止投屏后保留授权，下次不再弹窗（CastService 待命，不用 root） */
    var castKeepConsent: Boolean
        get() = sp.getBoolean("cast_keep_consent", true)
        set(v) { sp.edit().putBoolean("cast_keep_consent", v).apply() }

    /** 普通投屏不弹系统确认（CastConsent） */
    var castSkipConfirm: Boolean
        get() = sp.getBoolean("cast_skip_confirm", false)
        set(v) { sp.edit().putBoolean("cast_skip_confirm", v).apply() }

    /** DLNA 设备标识：固定下来，视频 App 才会认得是同一台 */
    val dlnaUuid: String
        get() = sp.getString("dlna_uuid", null)
            ?: java.util.UUID.randomUUID().toString().also { sp.edit().putString("dlna_uuid", it).apply() }

    /** 防频闪（Antibanding.id，默认 50 Hz，同原厂） */
    var uvcAntibanding: Int
        get() = sp.getInt(KEY_UVC_AB, 1)
        set(v) { sp.edit().putInt(KEY_UVC_AB, v).apply() }

    /** 照片宽度：3264 = 800 万像素（默认，同原厂），4128 = 1300 万，0 = 直接存预览帧 */
    var uvcPhotoWidth: Int
        get() = sp.getInt(KEY_UVC_PHOTO_W, 3264)
        set(v) { sp.edit().putInt(KEY_UVC_PHOTO_W, v).apply() }

    // ---- 开关 ----
    var autoBrightness: Boolean
        get() = sp.getBoolean(KEY_AUTO_BRIGHT, true)
        set(v) { sp.edit().putBoolean(KEY_AUTO_BRIGHT, v).apply() }

    /** 手动亮度（100..254），自动亮度关着时用 */
    var brightness: Int
        get() = sp.getInt("brightness", 180).coerceIn(100, 254)
        set(v) { sp.edit().putInt("brightness", v).apply() }

    var hidEnabled: Boolean
        get() = sp.getBoolean(KEY_HID, false)
        set(v) { sp.edit().putBoolean(KEY_HID, v).apply() }

    /** HID 读法：interrupt（0x83，默认）/ poll（0xA1/0x16 备选） */
    var hidMode: String
        get() = sp.getString(KEY_HID_MODE, null) ?: "interrupt"
        set(v) { sp.edit().putString(KEY_HID_MODE, v).apply() }

    /** 罗盘校准（偏移 xyz + 缩放 xyz），见 usb.Compass */
    var compassCal: String?
        get() = sp.getString("compass_cal", null)
        set(v) { sp.edit().putString("compass_cal", v).apply() }

    /** 录像收声，见 record.MicPick */
    var micPick: String
        get() = sp.getString("mic_pick", null) ?: "mix"
        set(v) { sp.edit().putString("mic_pick", v).apply() }

    /** 照片写入 GPS 坐标 */
    var photoGps: Boolean
        get() = sp.getBoolean("photo_gps", true)
        set(v) { sp.edit().putBoolean("photo_gps", v).apply() }

    /** 摄像头开着时的 Fn 绑定 */
    var camClickAction: String
        get() = sp.getString("cam_click_action", null) ?: "snapshot"
        set(v) { sp.edit().putString("cam_click_action", v).apply() }

    var camLongAction: String
        get() = sp.getString("cam_long_action", null) ?: "record"
        set(v) { sp.edit().putString("cam_long_action", v).apply() }

    /** 单击绑定（默认拍照：UVC snapshot） */
    var hidClickAction: String
        get() = sp.getString(KEY_HID_CLICK, "snapshot") ?: "snapshot"
        set(v) { sp.edit().putString(KEY_HID_CLICK, v).apply() }

    /** 长按绑定（默认投屏开关） */
    var hidLongAction: String
        get() = sp.getString(KEY_HID_LONG, "cast") ?: "cast"
        set(v) { sp.edit().putString(KEY_HID_LONG, v).apply() }

    var autoReconnect: Boolean
        get() = sp.getBoolean(KEY_AUTO_RECONNECT, true)
        set(v) { sp.edit().putBoolean(KEY_AUTO_RECONNECT, v).apply() }

    // ---- 传感器量程（索引 0..3，与固件 0x06 的 acc_fsr / gyro_fsr 一致） ----
    /** 默认 ±4g：实测 1g 对应 raw≈8192（32768/8192 = 4） */
    var accFsr: Int
        get() = sp.getInt(KEY_ACC_FSR, 1).coerceIn(0, 3)
        set(v) { sp.edit().putInt(KEY_ACC_FSR, v.coerceIn(0, 3)).apply() }

    /** 默认 ±2000dps；连上眼镜后由 0x06 报的硬件值覆盖（首次） */
    var gyroFsr: Int
        get() = sp.getInt(KEY_GYRO_FSR, 3).coerceIn(0, 3)
        set(v) { sp.edit().putInt(KEY_GYRO_FSR, v.coerceIn(0, 3)).apply() }

    /** 是否已经按硬件 0x06 / 用户选择初始化过量程（初始化后不再被 0x06 覆盖） */
    var fsrInitialized: Boolean
        get() = sp.getBoolean(KEY_FSR_INIT, false)
        set(v) { sp.edit().putBoolean(KEY_FSR_INIT, v).apply() }

    // ---- Android Auto 投屏：内容区识别 + HUD 叠加 ----

    /**
     * 「AA 内容区识别」：从抓取帧里剥掉 letterbox 黑边再映射（默认开）。
     *
     * 关掉就退回旧行为（整幅映射）—— OpenHeadUnit 全屏时会把 AA 的左右各切掉 ~13%。
     */
    var aaContentDetect: Boolean
        get() = sp.getBoolean(KEY_AA_CONTENT, true)
        set(v) { sp.edit().putBoolean(KEY_AA_CONTENT, v).apply() }

    /**
     * 是否接受 `adb shell am start ... --es cmd <命令>` 这类调试命令。
     *
     * MainActivity 是 exported 的（桌面图标要用），任何 App 都能带着 `cmd` extra 启动它；
     * 默认关闭，只在需要做自动化实验时由用户在页面底部手动打开。
     */
    var debugIntents: Boolean
        get() = sp.getBoolean(KEY_DEBUG_INTENTS, false)
        set(v) { sp.edit().putBoolean(KEY_DEBUG_INTENTS, v).apply() }
}
