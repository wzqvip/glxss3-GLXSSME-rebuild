package com.wzqvip.glxsscast.usb

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.wzqvip.glxsscast.diag.Oplog
import java.util.concurrent.atomic.AtomicInteger

/**
 * GLXSS3 USB 连接与帧发送。
 *
 * 设备：VID 0x2E09 / PID 0x0030（正常模式，复合设备）
 * 选接口：优先 vendor-specific(0xFF) 且带 bulk OUT 的接口（if3）
 * 发送：1 MB 的帧**单次** bulk OUT（与原厂一致），失败/短写时只补齐**同一帧**的剩余字节，
 *       不重发已发内容；连续失败达 [FAIL_LIMIT] 次就收敛（交给上层停流 + 留 crash 现场）。
 *
 * **单 owner**（0.1.3 起）：LCD/UVC/HID 共用本对象的 [connection]。
 * UVC 的 `open(dev, null)` 已改成 `open(dev, usb.connection)`，同一设备不再有两个 fd
 * 各自 claim/操作（原厂也是单 fd）。claim 是「按 fd」的，单 fd 也消除了 UVC 抢走 HID
 * claim、关流后 0x17/0x16 变 -1 的问题。
 */
class UsbLink private constructor(private val ctx: Context) {

    companion object {
        const val VID = 0x2E09
        const val PID = 0x0030
        const val ACTION_PERMISSION = "com.wzqvip.glxsscast.USB_PERMISSION"
        private const val TAG = "UsbLink"
        /** 整帧发不出去时的分块上下限，见 [txChunk] */
        private const val MAX_SPLIT = 256 * 1024
        private const val CHUNK = 16 * 1024
        private const val GROW_AFTER_FRAMES = 60
        /** 快于这个时间的失败视为没发出任何数据 */
        private const val FAST_FAIL_MS = 500L
        private const val FRAME_TIMEOUT_MS = 5000

        /** 连续多少帧发送失败就认定链路/固件异常（上层停流 + crash 快照） */
        const val FAIL_LIMIT = 3

        /** 正常发帧每隔多久进一次 oplog */
        private const val TX_LOG_INTERVAL_MS = 1000L
        /** 超过这个耗时的帧单独记一条（正常约 30 ms） */
        private const val SLOW_FRAME_MS = 200

        // 进程内共享同一个连接（Activity 与 CastService 共用）
        @Volatile private var shared: UsbLink? = null
        fun get(context: Context): UsbLink =
            shared ?: synchronized(this) {
                shared ?: UsbLink(context.applicationContext).also {
                    shared = it
                    Oplog.init(context.applicationContext)
                }
            }
    }

    private val usb = ctx.getSystemService(Context.USB_SERVICE) as UsbManager

    @Volatile var device: UsbDevice? = null
        private set
    @Volatile private var conn: UsbDeviceConnection? = null
    private var intf: UsbInterface? = null
    private var hid: UsbInterface? = null
    private var epOut: UsbEndpoint? = null

    val isOpen: Boolean get() = conn != null && epOut != null

    /** 供控制命令 / UVC 复用 */
    val connection: UsbDeviceConnection? get() = conn

    // ---- 统计（UI / 实验脚本 / crash 现场用） ----
    private val frameSeq = AtomicInteger(0)
    @Volatile var framesSent: Long = 0; private set
    @Volatile var bytesSent: Long = 0; private set
    @Volatile var lastSendMs: Int = 0; private set
    @Volatile var failStreak: Int = 0; private set
    @Volatile var lastSendOk: Boolean = true; private set
    @Volatile var failTotal: Long = 0; private set

    /**
     * 每次 bulkTransfer 的大小。Linux 5.x 要为一次传输找一整块连续内存，手机开机久了内存零碎，
     * 1 MB 会直接失败（华为 PAL-AL00 实测），这时逐级缩到 256 K / 64 K / 16 K。都是 512 的倍数，
     * 固件看到的仍是同一帧。
     */
    @Volatile private var txChunk = Int.MAX_VALUE
    private var txChunkFrames = 0

    // LCD_TX 日志限流（见 sendFrame）
    @Volatile private var lastTxLogAt = 0L
    @Volatile private var txSinceLog = 0

    /** 找 GLXSS3（优先精确匹配 VID/PID）；USB 服务异常时返回 null，不抛 */
    fun findDevice(): UsbDevice? = try {
        val list = usb.deviceList.values
        list.firstOrNull { it.vendorId == VID && it.productId == PID }
            ?: list.firstOrNull { it.vendorId == VID && it.productId != com.wzqvip.glxsscast.diag.G26Probe.PID }
    } catch (t: Throwable) {
        Oplog.logf("CONN", "findDevice 失败 %s: %s", t.javaClass.simpleName, t.message)
        null
    }

    /**
     * 设备是否还在系统设备列表里。
     * 重枚举（03E7 → 2E09）/ 拔线之后，旧 [UsbDevice] 实例会失效，
     * 对它做 `openDevice`/`claimInterface` 在部分 ROM（华为）上会直接抛异常。
     */
    fun isDevicePresent(dev: UsbDevice? = device): Boolean {
        val d = dev ?: return false
        return try {
            usb.deviceList.values.any {
                it.deviceId == d.deviceId && it.vendorId == d.vendorId && it.productId == d.productId
            }
        } catch (t: Throwable) {
            Oplog.logf("CONN", "deviceList 读取失败 %s: %s", t.javaClass.simpleName, t.message)
            false
        }
    }

    fun hasPermission(dev: UsbDevice): Boolean = try {
        usb.hasPermission(dev)
    } catch (t: Throwable) {
        Oplog.logf("CONN", "hasPermission 失败 %s: %s", t.javaClass.simpleName, t.message)
        false
    }

    fun requestPermission(dev: UsbDevice) {
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(
            ctx, 0,
            Intent(ACTION_PERMISSION).setPackage(ctx.packageName),
            flags
        )
        usb.requestPermission(dev, pi)
    }

    /**
     * 打开设备并选好 bulk OUT 端点；需已获得权限。已打开同一设备时直接复用，不重开。
     *
     * **绝不抛异常**：设备在重枚举/拔线后旧实例失效时 `openDevice` 可能抛
     * `IllegalArgumentException`/`SecurityException`，以前会变成主线程协程崩溃（闪退）。
     */
    @Synchronized
    fun open(dev: UsbDevice): Boolean = try {
        openInternal(dev)
    } catch (t: Throwable) {
        Oplog.logf(
            "CONN", "open 异常 %s: %s", t.javaClass.simpleName, t.message
        )
        try {
            close()
        } catch (ignored: Throwable) {
        }
        false
    }

    private fun openInternal(dev: UsbDevice): Boolean {
        val cur = conn
        if (cur != null && device?.deviceId == dev.deviceId && epOut != null) {
            if (!isDevicePresent(dev)) {
                Oplog.logf("CONN", "open: 缓存的设备已不在 deviceList，丢弃旧连接")
                close()
                return false
            }
            Oplog.logf("CONN", "open: already open ${dev.deviceName}, reuse fd")
            ensureHid()
            return true
        }
        close()
        if (!isDevicePresent(dev)) {
            Oplog.logf("CONN", "open: 设备不在 deviceList（已拔出/重枚举）${dev.deviceName}")
            return false
        }
        if (!hasPermission(dev)) {
            Oplog.logf("CONN", "open: no permission ${dev.deviceName}")
            Log.w(TAG, "no permission")
            return false
        }
        val c = try {
            usb.openDevice(dev)
        } catch (t: Throwable) {
            Oplog.logf("CONN", "openDevice 异常 %s: %s", t.javaClass.simpleName, t.message)
            null
        } ?: run {
            Oplog.logf("CONN", "openDevice failed ${dev.deviceName}")
            Log.e(TAG, "openDevice failed")
            return false
        }
        // 1) 找 vendor-specific 接口的 bulk OUT
        var chosen: Triple<UsbInterface, UsbEndpoint, Int>? = null
        for (i in 0 until dev.interfaceCount) {
            val itf = dev.getInterface(i)
            for (e in 0 until itf.endpointCount) {
                val ep = itf.getEndpoint(e)
                val bulkOut = ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                    ep.direction == UsbConstants.USB_DIR_OUT
                if (!bulkOut) continue
                val score = if (itf.interfaceClass == 0xFF) 2 else 1
                if (chosen == null || score > chosen!!.third) {
                    chosen = Triple(itf, ep, score)
                }
            }
        }
        val (itf, ep, _) = chosen ?: run {
            Oplog.log("CONN", "open: no bulk OUT endpoint")
            Log.e(TAG, "no bulk OUT endpoint")
            c.close()
            return false
        }
        val claimed = UsbGate.io("claim:if${itf.id}") { c.claimInterface(itf, true) }
        Oplog.logf("CONN", "claim LCD if=%d alt=%d -> %b", itf.id, itf.alternateSetting, claimed)
        if (!claimed) {
            Log.e(TAG, "claimInterface failed")
            c.close()
            return false
        }
        // 2) 顺带摘掉内核 hid-generic 对 HID 接口(2) 的占用（原厂启动时同样 claim iface2）。
        claimHid(c, dev)
        conn = c
        intf = itf
        epOut = ep
        device = dev
        Oplog.logf(
            "CONN", "opened %s if=%d ep=0x%02x mps=%d", dev.deviceName, itf.id,
            ep.address, ep.maxPacketSize
        )
        Log.i(TAG, "opened if=${itf.id} ep=0x${ep.address.toString(16)} mps=${ep.maxPacketSize}")
        return true
    }

    private fun claimHid(c: UsbDeviceConnection, dev: UsbDevice): Boolean {
        return try {
            for (i in 0 until dev.interfaceCount) {
                val h = dev.getInterface(i)
                if (h.interfaceClass == UsbConstants.USB_CLASS_HID) {
                    val ok = try {
                        UsbGate.io("claim:hid") { c.claimInterface(h, true) }
                    } catch (t: Throwable) {
                        Oplog.logf("CONN", "claim HID 异常 %s: %s", t.javaClass.simpleName, t.message)
                        false
                    }
                    if (ok) hid = h
                    Oplog.logf("CONN", "claim HID if=%d -> %b", h.id, ok)
                    Log.i(TAG, "claim HID if=${h.id} -> $ok")
                    return ok
                }
            }
            false
        } catch (t: Throwable) {
            Oplog.logf("CONN", "claimHid 失败 %s: %s", t.javaClass.simpleName, t.message)
            false
        }
    }

    /**
     * 重新拿回 HID 接口(2) 的 claim（单 fd 之后一般只在旧行为/异常时用得上）。
     * HID 的 class 控制请求（0xA1/0x16、0xA1/0x17）只有在「本 fd 拥有该接口」时才成功。
     */
    fun ensureHid(): Boolean {
        val c = conn ?: return false
        val d = device ?: return false
        return claimHid(c, d)
    }

    /**
     * 发送一帧（已含 16 字节头）。
     *
     * 策略（0.1.3）：
     * 1. 与原厂一致，**单次** bulkTransfer 整帧；内核为它分配不出内存时改用小块（见 [txChunk]）；
     * 2. 短写（>0 但 <size）只补**同一帧**剩下的字节（保持帧边界，不重发已发部分）；
     * 3. 补不齐 / 直接失败 → 记 failStreak，连续 [FAIL_LIMIT] 次 dump 一次 crash 现场，
     *    不再无限重试（上层看到连续失败会停流，避免把固件继续打崩）。
     */
    fun sendFrame(frame: ByteArray): Boolean {
        val c = conn ?: return false
        val ep = epOut ?: return false
        val seq = frameSeq.incrementAndGet()
        var total = 0
        val t0 = SystemClock.elapsedRealtime()
        var n = 0
        while (total < frame.size) {
            val len = minOf(txChunk, frame.size - total)
            val t1 = SystemClock.elapsedRealtime()
            n = try {
                UsbGate.io("lcd_tx#$seq") { c.bulkTransfer(ep, frame, total, len, FRAME_TIMEOUT_MS) }
            } catch (t: Throwable) {
                Oplog.logf("LCD_TX", "seq=%d size=%d THREW %s", seq, frame.size, t.javaClass.simpleName)
                break
            }
            if (n > 0) {
                total += n
                continue
            }
            // 立即失败 = 一个字节都没发出去（多半是内核凑不出这么大的连续内存），换小块从原处接着发。
            // 等很久才失败则可能已经发了一部分，再发会错位，放弃这一帧
            if (txChunk <= CHUNK || SystemClock.elapsedRealtime() - t1 > FAST_FAIL_MS) break
            txChunk = if (txChunk > MAX_SPLIT) MAX_SPLIT else txChunk / 4
            txChunkFrames = 0
            Oplog.logf("LCD_TX", "seq=%d 发 %d B 立即失败，改为每次 %d B", seq, len, txChunk)
        }
        val dt = (SystemClock.elapsedRealtime() - t0).toInt()
        val ok = total == frame.size
        lastSendMs = dt
        lastSendOk = ok
        if (ok) {
            framesSent++
            bytesSent += total
            failStreak = 0
            // 内存零碎往往是一时的：隔一阵试大一级，小块（16 K）每帧要多花约 8 ms
            if (txChunk < MAX_SPLIT && ++txChunkFrames >= GROW_AFTER_FRAMES) {
                txChunk *= 4
                txChunkFrames = 0
            }
        } else {
            failTotal++
            failStreak++
        }
        // 限流：投屏 25 fps 时每帧一条会占满 600 条的环形日志（只剩 ~12 s 历史），
        // 崩溃快照里全是发帧记录。失败/慢帧每条都记；正常帧每秒最多一条（带期间帧数）。
        val now = SystemClock.elapsedRealtime()
        txSinceLog++
        if (!ok || dt >= SLOW_FRAME_MS || now - lastTxLogAt >= TX_LOG_INTERVAL_MS) {
            Oplog.logf(
                "LCD_TX", "seq=%d size=%d sent=%d rc=%s ms=%d streak=%d frames_since_log=%d",
                seq, frame.size, total, if (ok) "OK" else "FAIL", dt, failStreak, txSinceLog
            )
            lastTxLogAt = now
            txSinceLog = 0
        }
        if (!ok && failStreak == FAIL_LIMIT) {
            Oplog.dumpCrash("lcd_send_fail(consecutive=$failStreak,seq=$seq,rc_=${n})")
        }
        return ok
    }

    // ---- HID / 中断端点 ----
    fun openHidEndpoint(): UsbEndpoint? {
        val c = conn ?: return null
        val dev = device ?: return null
        return try {
            for (i in 0 until dev.interfaceCount) {
                val itf = dev.getInterface(i)
                if (itf.interfaceClass == UsbConstants.USB_CLASS_HID) {
                    for (e in 0 until itf.endpointCount) {
                        val ep = itf.getEndpoint(e)
                        if (ep.type == UsbConstants.USB_ENDPOINT_XFER_INT && ep.direction == UsbConstants.USB_DIR_IN) {
                            val ok = try {
                                UsbGate.io("claim:hid_ep") { c.claimInterface(itf, true) }
                            } catch (t: Throwable) {
                                Oplog.logf("HID", "claim 异常 %s", t.javaClass.simpleName)
                                false
                            }
                            if (ok) {
                                hid = itf
                                Oplog.logf("HID", "interrupt endpoint 0x%02x claimed=%b", ep.address, ok)
                                return ep
                            }
                        }
                    }
                }
            }
            null
        } catch (t: Throwable) {
            Oplog.logf("HID", "openHidEndpoint 失败 %s: %s", t.javaClass.simpleName, t.message)
            null
        }
    }

    /** 拿 HID IN 中断端点（不 claim，用于已 claim 的场景） */
    fun hidInterruptEndpoint(): UsbEndpoint? {
        val dev = device ?: return null
        return try {
            for (i in 0 until dev.interfaceCount) {
                val itf = dev.getInterface(i)
                if (itf.interfaceClass == UsbConstants.USB_CLASS_HID) {
                    for (e in 0 until itf.endpointCount) {
                        val ep = itf.getEndpoint(e)
                        if (ep.type == UsbConstants.USB_ENDPOINT_XFER_INT &&
                            ep.direction == UsbConstants.USB_DIR_IN
                        ) return ep
                    }
                }
            }
            null
        } catch (t: Throwable) {
            Oplog.logf("HID", "hidInterruptEndpoint 失败 %s: %s", t.javaClass.simpleName, t.message)
            null
        }
    }

    fun readInterrupt(ep: UsbEndpoint, buf: ByteArray, timeoutMs: Int): Int = try {
        conn?.bulkTransfer(ep, buf, buf.size, timeoutMs) ?: -1
    } catch (t: Throwable) {
        -1
    }

    /**
     * 当前连接是否就是 [stale] 那台（或已不在 deviceList）。没有连接时返回 true。
     * 规则见 [closeIfMatches]。
     */
    @Synchronized
    fun isStale(stale: UsbDevice?): Boolean {
        val cur = device ?: return true
        return if (stale != null) cur.deviceId == stale.deviceId else !isDevicePresent(cur)
    }

    /**
     * 拔线清理专用：只关闭「属于 [stale] 的那条连接」。
     *
     * 清理线程要先停 UVC/HID（最多几秒）才走到这里；这期间如果设备已被重新插上并
     * 打开了新连接（新的 deviceId），无条件 [close] 会把新连接一起关掉。
     * - [stale] 非 null：当前设备的 deviceId 与它相同才关；
     * - [stale] 为 null（广播没带设备）：当前设备已不在 deviceList 才关。
     *
     * @return 是否真的关闭了连接
     */
    @Synchronized
    fun closeIfMatches(stale: UsbDevice?): Boolean {
        val cur = device ?: run {
            close() // 没有设备但可能残留半开状态：照常收尾
            return true
        }
        if (!isStale(stale)) {
            Oplog.logf(
                "CONN", "closeIfMatches: 当前连接 %s(id=%d) 是新连接，保留（stale=%s）",
                cur.deviceName, cur.deviceId, stale?.deviceId?.toString() ?: "null"
            )
            return false
        }
        close()
        return true
    }

    /**
     * 安全关闭：所有 release/close 都吞异常并记日志。
     *
     * 以前 `releaseInterface` 在设备已拔出时会抛（主线程 BroadcastReceiver 里就是闪退），
     * 现在无论是 DETACH 广播还是后台清理线程调用，都只会静默收尾。
     */
    @Synchronized
    fun close() {
        val c = conn
        // 先清引用，避免 release 过程中别的线程再拿到这个 fd
        conn = null
        val itfToRelease = intf
        val hidToRelease = hid
        val dev = device
        intf = null
        hid = null
        epOut = null
        device = null
        if (c == null) return
        if (itfToRelease != null) {
            try {
                UsbGate.io("release:if${itfToRelease.id}") { c.releaseInterface(itfToRelease) }
            } catch (t: Throwable) {
                Oplog.logf(
                    "CONN", "release if%d 异常 %s: %s",
                    itfToRelease.id, t.javaClass.simpleName, t.message
                )
            }
        }
        if (hidToRelease != null) {
            try {
                UsbGate.io("release:hid") { c.releaseInterface(hidToRelease) }
            } catch (t: Throwable) {
                Oplog.logf("CONN", "release hid 异常 %s: %s", t.javaClass.simpleName, t.message)
            }
        }
        Oplog.log("CONN", "close fd (released iface ${itfToRelease?.id}, hid ${hidToRelease?.id})")
        try {
            c.close()
        } catch (t: Throwable) {
            Oplog.logf("CONN", "close(fd) 异常 %s: %s", t.javaClass.simpleName, t.message)
        }
        if (dev != null) {
            Oplog.logf("CONN", "closed device %s", dev.deviceName)
        }
    }
}
