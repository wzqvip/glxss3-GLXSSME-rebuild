package com.wzqvip.glxsscast.uvc

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbRequest
import android.util.Log
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.TimeoutException

/**
 * 异步 bulk IN：同时挂 [depth] 个 [UsbRequest]，一个完成就立刻重新挂上。
 *
 * 同步 `bulkTransfer` 一次只有 1 个 16 KiB URB 在途，两次调用之间端点上没有 URB，
 * 设备侧 FIFO 等主机 → 720p（每帧 ~84 个 chunk）只能跑到 ~14 fps，读线程还吃 ~45% CPU。
 * 原厂 libuvc/libusb 是一次挂 ~29 个 URB；这里同样思路。
 *
 * 同一个端点上的 URB 按提交顺序完成，[read] 也按这个顺序交出数据；
 * 如果 `requestWait` 返回的不是队首（理论上不会），记一次乱序并照样按完成顺序交出。
 *
 * 注意：`requestWait` 是**整个连接**级别的；本 App 只有这里用 UsbRequest（LCD/HID 用同步传输）。
 */
class AsyncBulkIn(
    private val conn: UsbDeviceConnection,
    ep: UsbEndpoint,
    private val depth: Int,
    private val size: Int
) {
    private val reqs = ArrayList<UsbRequest>(depth)
    private val inflight = ArrayDeque<UsbRequest>(depth)
    @Volatile var outOfOrder = 0L; private set
    val ok: Boolean get() = reqs.isNotEmpty()

    init {
        for (i in 0 until depth) {
            val r = UsbRequest()
            if (!r.initialize(conn, ep)) {
                r.close()
                break
            }
            val bb = ByteBuffer.allocateDirect(size)
            r.clientData = bb
            reqs.add(r)
        }
        for (r in reqs) {
            if (submit(r)) inflight.addLast(r)
        }
        if (inflight.isEmpty()) close()
    }

    private fun submit(r: UsbRequest): Boolean {
        val bb = r.clientData as ByteBuffer
        bb.clear()
        return try {
            r.queue(bb)
        } catch (t: Throwable) {
            Log.w("AsyncBulkIn", "queue failed", t)
            false
        }
    }

    /**
     * 取下一块数据拷进 [dst]，返回字节数；超时 / 出错返回 -1（与同步 bulkTransfer 语义一致：
     * 超时会耗满 [timeoutMs]，设备断开则立即返回）。
     */
    fun read(dst: ByteArray, timeoutMs: Long): Int {
        if (inflight.isEmpty()) return -1
        val r = try {
            conn.requestWait(timeoutMs)
        } catch (_: TimeoutException) {
            return -1
        } catch (t: Throwable) {
            return -1
        } ?: return -1
        if (inflight.peekFirst() !== r) outOfOrder++
        inflight.remove(r)
        val bb = r.clientData as? ByteBuffer ?: return -1
        val n = bb.position()
        bb.flip()
        bb.get(dst, 0, minOf(n, dst.size))
        if (submit(r)) inflight.addLast(r)
        return n
    }

    fun close() {
        for (r in reqs) {
            try {
                r.cancel()
            } catch (_: Throwable) {
            }
        }
        // 取消后的请求要等它们回来再 close，否则可能 use-after-free
        var left = inflight.size
        while (left > 0) {
            val r = try {
                conn.requestWait(50)
            } catch (_: Throwable) {
                null
            } ?: break
            inflight.remove(r)
            left--
        }
        for (r in reqs) {
            try {
                r.close()
            } catch (_: Throwable) {
            }
        }
        reqs.clear()
        inflight.clear()
    }
}
