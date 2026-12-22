package com.wzqvip.glxsscast.dlna

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.wzqvip.glxsscast.cast.CastService
import com.wzqvip.glxsscast.diag.Oplog
import com.wzqvip.glxsscast.lcd.LcdControl
import com.wzqvip.glxsscast.lcd.LcdProtocol
import com.wzqvip.glxsscast.settings.Prefs
import com.wzqvip.glxsscast.usb.UsbLink
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * DLNA 接收端（MediaRenderer）：视频 App 点「投屏」→ 把地址发过来 → 这里解码并送到眼镜。
 *
 * 视频 App 可以就在这台手机上。放的不是屏幕内容，所以能真息屏、能切到别的 App。
 * 没在播放时只监听网络，不占用眼镜。播放器只在主线程上访问。
 */
@OptIn(UnstableApi::class)
class DlnaService : Service(), UpnpHttpServer.Handler {

    data class Ui(
        val running: Boolean = false,
        val address: String = "",
        val title: String = "",
        val state: String = "",
        val posMs: Long = 0,
        val durMs: Long = 0,
        val error: String = ""
    )

    companion object {
        const val NAME = "GLXSS3 眼镜"
        private const val ACTION_STOP = "com.wzqvip.glxsscast.DLNA_STOP"
        private const val ACTION_TOGGLE = "com.wzqvip.glxsscast.DLNA_TOGGLE"
        private const val CHANNEL = "dlna"
        private const val NOTIF_ID = 1101
        private const val TICK_MS = 500L
        /** 拖进度 / 播放后进度条显示多久 */
        private const val OSD_MS = 3000L
        /** 暂停后多久允许 CPU 睡眠（之后遥控可能要先亮屏才有反应） */
        private const val PAUSE_WAKE_MS = 10 * 60_000L

        var ui by mutableStateOf(Ui()); private set

        /** 正在占用眼镜显示（摄像头 HUD 等要让开） */
        @Volatile var showing = false; private set
        @Volatile private var instance: DlnaService? = null

        fun start(c: Context) = ContextCompat.startForegroundService(c, Intent(c, DlnaService::class.java))
        fun stop(c: Context) {
            c.stopService(Intent(c, DlnaService::class.java))
        }

        /** Fn 键 / 页面按钮（主线程）：没有在放的视频时返回 false */
        fun togglePlay(): Boolean = instance?.toggle() ?: false
        fun seekTo(ms: Long) = instance?.seek(ms)
        fun stopPlayback() = instance?.halt()
        fun setFit(f: VideoLcd.Fit) = instance?.lcd?.setFit(f)
        fun dump(f: java.io.File) = instance?.lcd?.dump(f)
        fun stats(): String = instance?.let { "decoded=${it.lcd.decoded} sent=${it.lcd.sent} ${ui.state} ${ui.posMs}/${ui.durMs}" } ?: "off"
    }

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { Thread(it, "dlna-io").apply { isDaemon = true } }
    private lateinit var usb: UsbLink
    private lateinit var lcd: VideoLcd
    private lateinit var player: ExoPlayer
    private lateinit var http: UpnpHttpServer
    private lateinit var ssdp: SsdpServer
    private lateinit var session: MediaSession
    private lateinit var audio: AudioManager
    private lateinit var wake: PowerManager.WakeLock
    private var multicast: WifiManager.MulticastLock? = null
    private var created = false

    // ---- 当前媒体（主线程）----
    private var uri = ""
    private var meta = ""
    private var title = ""
    private var stopped = true
    private var triedHls = false
    private var muted = false
    private var error = ""
    private var osdUntil = 0L
    private var lastEvent: Any? = null
    private val clock = SimpleDateFormat("HH:mm", Locale.getDefault())
    private var statAt = 0L
    private var statSent = 0L
    private var statLate = 0L
    private var statDecoded = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Oplog.init(this)
        usb = UsbLink.get(this)
        LcdProtocol.flip180 = Prefs.get(this).flip180
        audio = getSystemService(AudioManager::class.java)
        session = MediaSession(this, "dlna").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { runCatching { play() } }
                override fun onPause() = pause()
                override fun onStop() = halt()
                override fun onSeekTo(pos: Long) = seek(pos)
            }, main)
        }
        try {
            goForeground()
        } catch (t: Throwable) {
            Oplog.logf("DLNA", "前台服务失败 %s: %s", t.javaClass.simpleName, t.message)
            ui = Ui(error = "启动失败：${t.message}")
            stopSelf()
            return
        }
        try {
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "glxss:dlna").apply { setReferenceCounted(false) }
            multicast = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createMulticastLock("glxss-dlna").apply { setReferenceCounted(false); acquire() }
            lcd = VideoLcd(usb) { main.post { onUsbLost() } }
            lcd.setFit(VideoLcd.Fit.from(Prefs.get(this).dlnaFit))
            player = buildPlayer()
            created = true
            val uuid = Prefs.get(this).dlnaUuid
            http = UpnpHttpServer(NAME, uuid, this).also { it.start() }
            ssdp = SsdpServer(uuid, http.port).also { it.start() }
            instance = this
            ui = Ui(running = true)
            main.post(tick)
            Oplog.logf("DLNA", "启动 port=%d uuid=%s", http.port, uuid)
        } catch (t: Throwable) {
            Oplog.logf("DLNA", "启动失败 %s: %s", t.javaClass.simpleName, t.message)
            // 系统里关掉了本 App 的「允许使用网络」时，建 socket 直接被拒
            ui = Ui(
                error = if (t is java.net.SocketException) "网络不可用：请到系统设置 → 应用 → 本 App → 移动数据和 WLAN，打开「允许使用网络」"
                else "启动失败：${t.message}"
            )
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> if (stopped) stopSelf() else halt()
            ACTION_TOGGLE -> toggle()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        instance = null
        main.removeCallbacksAndMessages(null)
        if (::ssdp.isInitialized) ssdp.stop()
        if (::http.isInitialized) http.stop()
        if (created) {
            releaseGlasses()
            player.release()
            lcd.release()
        }
        session.release()
        runCatching { multicast?.release() }
        if (::wake.isInitialized) runCatching { wake.release() }
        io.shutdown()
        ui = Ui(error = ui.error)
        Oplog.log("DLNA", "停止")
        super.onDestroy()
    }

    // ================================================================ 播放器

    private fun buildPlayer(): ExoPlayer {
        val net = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setUserAgent("Mozilla/5.0 (Linux; Android ${Build.VERSION.RELEASE}) GLXSS3Cast")
        // 有的系统把软件解码器排在硬件前面；LG G850N 的软件 H.264 解码 B 站低码率视频会输出全 0（整屏绿）
        val hardwareFirst = MediaCodecSelector { mime, secure, tunneling ->
            MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling).let { all ->
                if (MimeTypes.isVideo(mime)) all.sortedByDescending { it.hardwareAccelerated } else all
            }
        }
        val renderers = DefaultRenderersFactory(this).setEnableDecoderFallback(true).setMediaCodecSelector(hardwareFirst)
        return ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(net))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true
            )
            // 拔掉眼镜 = 声卡没了：暂停，别突然从手机喇叭放出来
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build().apply {
                // 眼镜只有 640×400，多码率流不用拉 1080p
                trackSelectionParameters = trackSelectionParameters.buildUpon().setMaxVideoSize(1280, 720).build()
                setVideoSurface(lcd.surface)
                setVideoFrameMetadataListener { ptsUs, releaseNs, _, _ -> lcd.onFrameReleased(ptsUs, releaseNs) }
                addAnalyticsListener(object : AnalyticsListener {
                    override fun onVideoDecoderInitialized(t: AnalyticsListener.EventTime, name: String, at: Long, ms: Long) =
                        Oplog.logf("DLNA", "视频解码器 %s", name)
                    override fun onVideoCodecError(t: AnalyticsListener.EventTime, e: Exception) =
                        Oplog.logf("DLNA", "视频解码器出错 %s", e.message)
                })
                addListener(object : Player.Listener {
                    override fun onVideoSizeChanged(v: VideoSize) {
                        if (v.width > 0 && v.height > 0) {
                            lcd.setVideoSize(v.width, v.height, v.pixelWidthHeightRatio)
                            Oplog.logf("DLNA", "视频 %dx%d", v.width, v.height)
                        }
                    }
                    override fun onEvents(p: Player, e: Player.Events) = refresh()
                    override fun onPlaybackStateChanged(s: Int) {
                        if (s == Player.STATE_ENDED && !stopped) finish("放完了")
                    }
                    override fun onPlayerError(e: PlaybackException) = onError(e)
                })
            }
    }

    private fun load(newUri: String, metadata: String, mime: String?) {
        uri = newUri
        meta = metadata
        title = Upnp.title(metadata).ifBlank { Uri.parse(newUri).lastPathSegment ?: "视频" }
        error = ""
        triedHls = false
        prepare(mime)
    }

    private fun prepare(mime: String?, startMs: Long = 0) {
        val type = when {
            mime == null -> null
            mime.contains("mpegurl", true) -> MimeTypes.APPLICATION_M3U8
            mime.contains("dash+xml", true) -> MimeTypes.APPLICATION_MPD
            else -> null
        }
        if (type == MimeTypes.APPLICATION_M3U8) triedHls = true
        player.setMediaItem(MediaItem.Builder().setUri(uri).setMimeType(type).build(), startMs)
        player.prepare()
    }

    private fun onError(e: PlaybackException) {
        Oplog.logf("DLNA", "播放失败 %s: %s / %s", e.errorCodeName, e.message, e.cause?.message)
        // 地址没有 .m3u8 后缀、也没写 MIME 的 HLS：当成 HLS 再试一次
        val unknownFormat = e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
            e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
        if (unknownFormat && !triedHls) {
            prepare(MimeTypes.APPLICATION_M3U8)
            return
        }
        finish("")
        error = "播放失败：${e.errorCodeName.removePrefix("ERROR_CODE_")}"
        refresh()
    }

    private fun play() {
        if (uri.isEmpty()) throw UpnpHttpServer.UpnpError(701, "Transition not available")
        if (!ensureUsb()) {
            error = "眼镜未连接"
            refresh()
            throw UpnpHttpServer.UpnpError(501, "Glasses not connected")
        }
        error = ""
        if (player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED) {
            player.seekTo(0)
            player.prepare()
        }
        stopped = false
        claimGlasses()
        player.play()
        osd()
        refresh()
    }

    private fun pause() {
        player.pause()
        osd()
        refresh()
    }

    private fun seek(ms: Long) {
        val d = player.duration
        player.seekTo(if (d != C.TIME_UNSET) ms.coerceIn(0, d) else ms.coerceAtLeast(0))
        osd()
        refresh()
    }

    private fun toggle(): Boolean {
        if (stopped) return false
        if (player.playWhenReady) pause() else runCatching { play() }
        return true
    }

    /** 控制端的 Stop / 通知上的停止 */
    private fun halt() = finish("")

    private fun finish(note: String) {
        if (note.isNotEmpty()) Oplog.logf("DLNA", "%s %s", note, title)
        stopped = true
        player.playWhenReady = false
        player.stop()
        releaseGlasses()
        refresh()
    }

    private fun onUsbLost() {
        if (stopped) return
        error = "眼镜断开，已暂停"
        pause()
    }

    // ================================================================ 眼镜

    private fun ensureUsb(): Boolean = usb.isOpen || try {
        usb.findDevice()?.let { usb.hasPermission(it) && usb.open(it) } ?: false
    } catch (t: Throwable) {
        Oplog.logf("DLNA", "打开 USB 失败 %s", t.message)
        false
    }

    private fun claimGlasses() {
        if (!showing) {
            showing = true
            if (CastService.running) {
                runCatching { startService(Intent(this, CastService::class.java).setAction(CastService.ACTION_STOP)) }
                // 投屏收尾会在另一个线程把显示模式改成 1，等它改完再切一次
                main.postDelayed({ if (showing) io.execute { displayMode(2) } }, 800)
            }
        }
        io.execute { displayMode(2) }
        lcd.setEnabled(true)
    }

    private fun displayMode(mode: Int) {
        val c = usb.connection ?: return
        try {
            if (mode == 2) LcdControl.setScreenOn(c, true)
            LcdControl.setDisplayMode(c, mode)
        } catch (t: Throwable) {
            Oplog.logf("DLNA", "显示模式 %d 异常 %s", mode, t.message)
        }
    }

    private fun releaseGlasses() {
        if (!showing) return
        lcd.setEnabled(false)
        lcd.setOverlay(null)
        io.execute {
            // 先清屏再交还；CastService 已经接管就不动
            if (!CastService.running) {
                runCatching { usb.sendFrame(LcdProtocol.frame(ByteArray(LcdProtocol.PAYLOAD_SIZE) { if (it % 4 == 3) -1 else 0 })) }
                displayMode(1)
            }
            showing = false
        }
    }

    private fun osd() {
        osdUntil = SystemClock.elapsedRealtime() + OSD_MS
    }

    // ================================================================ 状态

    private fun transportState(): String = when {
        uri.isEmpty() -> "NO_MEDIA_PRESENT"
        stopped -> "STOPPED"
        player.playWhenReady && player.playbackState == Player.STATE_BUFFERING -> "TRANSITIONING"
        player.playWhenReady -> "PLAYING"
        else -> "PAUSED_PLAYBACK"
    }

    private fun duration(): Long = player.duration.takeIf { it != C.TIME_UNSET } ?: 0

    private val tick = object : Runnable {
        override fun run() {
            // 用户另外开了手机投屏：让给它
            if (showing && !stopped && CastService.running && SystemClock.elapsedRealtime() > osdUntil) finish("让给手机投屏")
            refresh()
            val now = SystemClock.elapsedRealtime()
            if (!stopped && now - statAt >= 10_000) {
                val s = (now - statAt) / 1000f
                if (statAt > 0 && s < 30) Oplog.logf(
                    "DLNA", "%s pos=%s 解码 %.1f fps 上屏 %.1f fps 丢 %d %s", transportState(), Upnp.time(player.currentPosition),
                    (lcd.decoded - statDecoded) / s, (lcd.sent - statSent) / s, lcd.late - statLate,
                    lcd.cadence.take() ?: ""
                )
                statAt = now
                statSent = lcd.sent
                statLate = lcd.late
                statDecoded = lcd.decoded
            }
            main.postDelayed(this, TICK_MS)
        }
    }

    /** 把播放器状态同步到：页面、眼镜进度条、锁屏控制、DLNA 事件 */
    private fun refresh() {
        val st = transportState()
        val pos = player.currentPosition.coerceAtLeast(0)
        val dur = duration()
        val label = when (st) {
            "PLAYING" -> "播放中"
            "TRANSITIONING" -> "缓冲中"
            "PAUSED_PLAYBACK" -> "已暂停"
            else -> ""
        }
        ui = Ui(true, ssdp.addresses.firstOrNull()?.let { "$it:${http.port}" } ?: "", if (stopped) "" else title, label, pos, dur, error)
        if (!stopped) {
            val show = st != "PLAYING" || SystemClock.elapsedRealtime() < osdUntil
            // 进度按秒取整：同一秒内容不变就不重画
            val bar = if (show) VideoLcd.Bar(title, label, pos / 1000 * 1000, dur) else null
            val hud = hud(pos, dur)
            lcd.setOverlay(if (bar != null || hud != null) VideoLcd.Overlay(bar, hud) else null)
        }
        val key = listOf(st, uri, title, dur)
        if (key == lastEvent) return
        lastEvent = key
        if (!stopped && !player.playWhenReady) wake.acquire(PAUSE_WAKE_MS) else runCatching { wake.release() }
        updateSession(st, pos, dur)
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification()) }
        http.publish(Upnp.AV, avVars(st, dur))
        Oplog.logf("DLNA", "状态 %s pos=%s dur=%s", st, Upnp.time(pos), Upnp.time(dur))
    }

    /** 每次都读设置，页面上改了半秒内生效 */
    private fun hud(pos: Long, dur: Long): VideoHud? {
        val p = Prefs.get(this)
        val items = p.dlnaHudItems
        if (items == 0) return null
        val bat = if (items and (VideoHud.BATTERY or VideoHud.VOLTAGE) == 0) null
        else registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val text = VideoHud.text(
            items, clock.format(Date()), if (dur > 0) (dur - pos) else null,
            bat?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1, bat?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        )
        return if (text.isEmpty()) null else VideoHud(text, p.dlnaHudCorner, p.dlnaHudSize, p.dlnaHudAlpha)
    }

    private fun avVars(st: String, dur: Long) = linkedMapOf(
        "TransportState" to st, "TransportStatus" to if (error.isEmpty()) "OK" else "ERROR_OCCURRED",
        "AVTransportURI" to uri, "AVTransportURIMetaData" to meta, "CurrentTrackURI" to uri,
        "CurrentTrackDuration" to Upnp.time(dur), "CurrentMediaDuration" to Upnp.time(dur)
    )

    private fun updateSession(st: String, pos: Long, dur: Long) {
        session.isActive = !stopped
        session.setMetadata(
            MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "投到 $NAME")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, if (dur > 0) dur else -1).build()
        )
        val s = when (st) {
            "PLAYING" -> PlaybackState.STATE_PLAYING
            "TRANSITIONING" -> PlaybackState.STATE_BUFFERING
            "PAUSED_PLAYBACK" -> PlaybackState.STATE_PAUSED
            else -> PlaybackState.STATE_STOPPED
        }
        session.setPlaybackState(
            PlaybackState.Builder().setState(s, pos, if (s == PlaybackState.STATE_PLAYING) 1f else 0f).setActions(
                PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_STOP
            ).build()
        )
    }

    // ================================================================ DLNA 动作（HTTP 线程 → 主线程）

    private fun <T> onMain(block: () -> T): T {
        val done = CountDownLatch(1)
        var r: Result<T>? = null
        main.post {
            r = runCatching(block)
            done.countDown()
        }
        if (!done.await(5, TimeUnit.SECONDS)) throw UpnpHttpServer.UpnpError(501, "Action Failed")
        return r!!.getOrElse { if (it is UpnpHttpServer.UpnpError) throw it else throw UpnpHttpServer.UpnpError(501, it.message ?: "Action Failed") }
    }

    override fun state(service: Upnp.Service): Map<String, String> = when (service) {
        Upnp.AV -> onMain { avVars(transportState(), duration()) }
        Upnp.RC -> mapOf("Volume" to volume().toString(), "Mute" to if (muted) "1" else "0")
        else -> mapOf("SinkProtocolInfo" to Upnp.SINK, "SourceProtocolInfo" to "", "CurrentConnectionIDs" to "0")
    }

    private fun volume(): Int {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        return (audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / max).roundToInt()
    }

    override fun invoke(service: Upnp.Service, action: String, body: String): Map<String, String> {
        fun arg(n: String) = Upnp.arg(body, n) ?: throw UpnpHttpServer.UpnpError(402, "Invalid Args")
        return when (action) {
            "SetAVTransportURI" -> {
                val u = arg("CurrentURI")
                val m = Upnp.arg(body, "CurrentURIMetaData").orEmpty()
                if (!Upnp.playable(u)) throw UpnpHttpServer.UpnpError(716, "Resource not found")
                Oplog.logf("DLNA", "收到视频 host=%s mime=%s", Uri.parse(u).host, Upnp.mime(m))
                onMain { load(u, m, Upnp.mime(m)); refresh() }
                emptyMap()
            }
            "Play" -> { onMain { play() }; emptyMap() }
            "Pause" -> { onMain { if (!stopped) pause() }; emptyMap() }
            "Stop" -> { onMain { halt() }; emptyMap() }
            "Seek" -> {
                when (arg("Unit")) {
                    "REL_TIME", "ABS_TIME" -> {
                        val ms = Upnp.parseTime(arg("Target")) ?: throw UpnpHttpServer.UpnpError(711, "Illegal seek target")
                        onMain { seek(ms) }
                    }
                    "TRACK_NR" -> Unit
                    else -> throw UpnpHttpServer.UpnpError(710, "Seek mode not supported")
                }
                emptyMap()
            }
            "SetNextAVTransportURI", "Next", "Previous", "SelectPreset" -> emptyMap()
            "GetTransportInfo" -> onMain {
                mapOf(
                    "CurrentTransportState" to transportState(),
                    "CurrentTransportStatus" to if (error.isEmpty()) "OK" else "ERROR_OCCURRED", "CurrentSpeed" to "1"
                )
            }
            "GetPositionInfo" -> onMain {
                val p = Upnp.time(if (uri.isEmpty()) 0 else player.currentPosition)
                mapOf(
                    "Track" to if (uri.isEmpty()) "0" else "1", "TrackDuration" to Upnp.time(duration()), "TrackMetaData" to meta,
                    "TrackURI" to uri, "RelTime" to p, "AbsTime" to p, "RelCount" to "2147483647", "AbsCount" to "2147483647"
                )
            }
            "GetMediaInfo" -> onMain {
                mapOf(
                    "NrTracks" to if (uri.isEmpty()) "0" else "1", "MediaDuration" to Upnp.time(duration()), "CurrentURI" to uri,
                    "CurrentURIMetaData" to meta, "PlayMedium" to "NETWORK", "RecordMedium" to "NOT_IMPLEMENTED", "WriteStatus" to "NOT_IMPLEMENTED"
                )
            }
            "GetDeviceCapabilities" -> mapOf("PlayMedia" to "NETWORK", "RecMedia" to "NOT_IMPLEMENTED", "RecQualityModes" to "NOT_IMPLEMENTED")
            "GetTransportSettings" -> mapOf("PlayMode" to "NORMAL", "RecQualityMode" to "NOT_IMPLEMENTED")
            "GetCurrentTransportActions" -> mapOf("Actions" to "Play,Pause,Stop,Seek")
            "GetVolume" -> mapOf("CurrentVolume" to volume().toString())
            "SetVolume" -> {
                val v = arg("DesiredVolume").toIntOrNull()?.coerceIn(0, 100) ?: throw UpnpHttpServer.UpnpError(402, "Invalid Args")
                val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, (v * max / 100f).roundToInt(), 0)
                http.publish(Upnp.RC, state(Upnp.RC))
                emptyMap()
            }
            "GetMute" -> mapOf("CurrentMute" to if (muted) "1" else "0")
            "SetMute" -> {
                muted = arg("DesiredMute").lowercase() in setOf("1", "true", "yes")
                onMain { player.volume = if (muted) 0f else 1f }
                http.publish(Upnp.RC, state(Upnp.RC))
                emptyMap()
            }
            "ListPresets" -> mapOf("CurrentPresetNameList" to "FactoryDefaults")
            "GetProtocolInfo" -> mapOf("Source" to "", "Sink" to Upnp.SINK)
            "GetCurrentConnectionIDs" -> mapOf("ConnectionIDs" to "0")
            "GetCurrentConnectionInfo" -> mapOf(
                "RcsID" to "0", "AVTransportID" to "0", "PeerConnectionID" to "-1", "Direction" to "Input", "Status" to "OK"
            )
            else -> throw UpnpHttpServer.UpnpError(401, "Invalid Action")
        }
    }

    // ================================================================ 通知

    private fun goForeground() {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "DLNA 投屏接收", NotificationManager.IMPORTANCE_LOW))
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, notification())
        }
    }

    private fun notification(): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        fun action(icon: Int, text: String, a: String, rc: Int) = Notification.Action.Builder(
            Icon.createWithResource(this, icon), text,
            PendingIntent.getService(this, rc, Intent(this, DlnaService::class.java).setAction(a), flags)
        ).build()
        val b = Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_media_play).setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 3001, Intent().setClassName(packageName, "com.wzqvip.glxsscast.MainActivity")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), flags
                )
            )
        if (stopped) {
            return b.setContentTitle("可以投屏到眼镜").setContentText("在视频 App 里点「投屏」，选「$NAME」")
                .addAction(action(android.R.drawable.ic_menu_close_clear_cancel, "关闭接收", ACTION_STOP, 3002)).build()
        }
        val playing = player.playWhenReady
        return b.setContentTitle(title).setContentText("投到 $NAME")
            .addAction(
                if (playing) action(android.R.drawable.ic_media_pause, "暂停", ACTION_TOGGLE, 3003)
                else action(android.R.drawable.ic_media_play, "播放", ACTION_TOGGLE, 3003)
            )
            .addAction(action(android.R.drawable.ic_menu_close_clear_cancel, "停止", ACTION_STOP, 3002))
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1))
            .build()
    }
}
