package com.wzqvip.glxsscast.dlna

import com.wzqvip.glxsscast.diag.Oplog
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface

/**
 * SSDP 发现：回答 M-SEARCH，并定期广播自己。
 *
 * 同一台手机上的视频 App 也能搜到：它发到 239.255.255.250 的组播默认会回环给本机的组成员，
 * 我们再单播回它的端口。回复里的地址用局域网地址而不是 127.0.0.1（很多 App 会丢掉回环地址）。
 */
class SsdpServer(private val uuid: String, private val httpPort: Int) {
    companion object {
        private const val PORT = 1900
        private val GROUP: InetAddress = InetAddress.getByName("239.255.255.250")
        private const val REFRESH_MS = 10_000L
        /** 每几次刷新广播一次 alive（30 s，App 随时打开都能看到） */
        private const val ALIVE_EVERY = 3

        /** 能用来投屏的 IPv4 网卡（Wi-Fi、热点、有线）；移动数据和 VPN 不算 */
        fun lanInterfaces(): Map<NetworkInterface, Inet4Address> = buildMap {
            for (n in NetworkInterface.getNetworkInterfaces() ?: return@buildMap) {
                runCatching {
                    if (!n.isUp || n.isLoopback || n.isPointToPoint || !n.supportsMulticast()) return@runCatching
                    if (n.name.startsWith("rmnet") || n.name.startsWith("dummy")) return@runCatching
                    n.interfaceAddresses.map { it.address }.filterIsInstance<Inet4Address>().firstOrNull()?.let { put(n, it) }
                }
            }
        }
    }

    @Volatile private var running = false
    private var socket: MulticastSocket? = null
    private var joined: Map<NetworkInterface, Inet4Address> = emptyMap()
    @Volatile var searches = 0; private set

    /** 当前对外的地址，UI 显示用 */
    @Volatile var addresses: List<String> = emptyList(); private set

    fun start() {
        val s = MulticastSocket(null as java.net.SocketAddress?)
        s.reuseAddress = true
        s.bind(InetSocketAddress(PORT))
        socket = s
        running = true
        thread("ssdp-rx") { receive(s) }
        thread("ssdp-alive") { announce(s) }
    }

    fun stop() {
        running = false
        val s = socket ?: return
        socket = null
        // 主线程不能碰网络
        thread("ssdp-bye") {
            joined.forEach { (n, a) -> notifyAll(n, a, false) }
            s.close()
        }
    }

    private fun thread(name: String, block: () -> Unit) = Thread(block, name).apply { isDaemon = true }.start()

    private fun location(a: InetAddress) = "http://${a.hostAddress}:$httpPort/description.xml"

    private fun announce(s: MulticastSocket) {
        var tick = 0
        while (running) {
            val now = lanInterfaces()
            val changed = now != joined
            if (changed) {
                joined.keys.filter { it !in now }.forEach { runCatching { s.leaveGroup(InetSocketAddress(GROUP, PORT), it) } }
                now.keys.filter { it !in joined }.forEach { n ->
                    runCatching { s.joinGroup(InetSocketAddress(GROUP, PORT), n) }
                        .onFailure { Oplog.logf("DLNA", "join %s 失败 %s", n.name, it.message) }
                }
                joined = now
                addresses = now.values.mapNotNull { it.hostAddress }
                Oplog.logf("DLNA", "网卡 %s", now.entries.joinToString { "${it.key.name}=${it.value.hostAddress}" })
            }
            if (changed || tick % ALIVE_EVERY == 0) joined.forEach { (n, a) -> notifyAll(n, a, true) }
            tick++
            try {
                Thread.sleep(REFRESH_MS)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun notifyAll(n: NetworkInterface, a: Inet4Address, alive: Boolean) {
        try {
            MulticastSocket(InetSocketAddress(a, 0)).use { out ->
                out.networkInterface = n
                out.timeToLive = 4
                for (t in Upnp.targets(uuid)) {
                    val b = Upnp.notify(uuid, t, location(a), alive).toByteArray()
                    out.send(DatagramPacket(b, b.size, GROUP, PORT))
                }
            }
        } catch (t: Throwable) {
            Oplog.logf("DLNA", "广播失败 %s: %s", n.name, t.message)
        }
    }

    private fun receive(s: MulticastSocket) {
        val buf = ByteArray(4096)
        DatagramSocket().use { reply ->
            while (running) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    s.receive(p)
                    val targets = Upnp.matchSearch(String(p.data, 0, p.length), uuid)
                    if (targets.isEmpty()) continue
                    val local = localAddressFor(p.address) ?: continue
                    searches++
                    if (searches <= 20) Oplog.logf("DLNA", "搜索 from %s:%d → %s", p.address.hostAddress, p.port, local.hostAddress)
                    for (t in targets) {
                        val b = Upnp.searchResponse(uuid, t, location(local)).toByteArray()
                        reply.send(DatagramPacket(b, b.size, p.address, p.port))
                    }
                } catch (t: Throwable) {
                    if (!running) return
                    Oplog.logf("DLNA", "ssdp 异常 %s", t.message)
                    runCatching { Thread.sleep(200) }
                }
            }
        }
    }

    /** 和对方同网段的本机地址（对方就是本机时返回它自己） */
    private fun localAddressFor(peer: InetAddress): InetAddress? {
        val lan = joined
        lan.values.firstOrNull { it == peer }?.let { return it }
        for ((n, a) in lan) {
            val bits = n.interfaceAddresses.firstOrNull { it.address == a }?.networkPrefixLength?.toInt() ?: continue
            if (samePrefix(a.address, peer.address, bits)) return a
        }
        return lan.values.firstOrNull()
    }

    private fun samePrefix(a: ByteArray, b: ByteArray, bits: Int): Boolean {
        if (a.size != b.size) return false
        for (i in 0 until bits.coerceAtMost(a.size * 8)) {
            val m = 0x80 shr (i % 8)
            if ((a[i / 8].toInt() xor b[i / 8].toInt()) and m != 0) return false
        }
        return true
    }
}
