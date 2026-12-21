package com.wzqvip.glxsscast.uvc

import android.hardware.usb.UsbDeviceConnection
import com.wzqvip.glxsscast.diag.Oplog
import com.wzqvip.glxsscast.usb.UsbGate

/** 测光模式（原厂 CameraAeData.ae_mode） */
enum class AeMode(val id: Int, val label: String) {
    AVERAGE(0, "平均"), CENTER(1, "中央重点"), SPOT(2, "点测光");
    companion object { fun from(id: Int) = entries.firstOrNull { it.id == id } ?: CENTER }
}

/** 防频闪（原厂 setAntibanding 的取值） */
enum class Antibanding(val id: Int, val label: String) {
    HZ50(1, "50 Hz"), HZ60(2, "60 Hz"), OFF(4, "关");
    companion object { fun from(id: Int) = entries.firstOrNull { it.id == id } ?: HZ50 }
}

/**
 * 摄像头扩展单元控制（反汇编自原厂 `libUVCCamera.so`）：
 *
 * ```
 * 测光   0xcb40  0x21/0x01 wValue=0x0303 wLen=10  u16 LE ×5 = mode, left, top, right, bottom
 * 防频闪 0xce88  0x21/0x01 wValue=0x0808 wLen=1   1=50Hz 2=60Hz 4=关
 * ```
 *
 * wIndex = 扩展单元 4 << 8（和其它已抓到包的 XU 0x0d0d / 0x0606 相同）。
 */
object CameraXu {
    private const val WINDEX = 0x0400
    private const val TIMEOUT = 1000

    fun setAe(c: UsbDeviceConnection, mode: AeMode): Boolean {
        val v = intArrayOf(mode.id, 50, 50, 100, 100)  // 区域值照抄原厂 App
        val b = ByteArray(10)
        v.forEachIndexed { k, x -> b[2 * k] = x.toByte(); b[2 * k + 1] = (x shr 8).toByte() }
        return set(c, "ae", 0x0303, b)
    }

    fun setAntibanding(c: UsbDeviceConnection, a: Antibanding): Boolean =
        set(c, "antibanding", 0x0808, byteArrayOf(a.id.toByte()))

    private fun set(c: UsbDeviceConnection, tag: String, sel: Int, data: ByteArray): Boolean {
        val n = UsbGate.io("xu:$tag") { c.controlTransfer(0x21, 0x01, sel, WINDEX, data, data.size, TIMEOUT) }
        // 不回读：GET_CUR 能返回，但内容是没初始化的缓冲区（实测 ae2aabaa…），没有参考价值
        Oplog.logf("UVC", "xu %s set=%s rc=%d", tag, data.joinToString("") { "%02x".format(it) }, n)
        return n == data.size
    }
}
