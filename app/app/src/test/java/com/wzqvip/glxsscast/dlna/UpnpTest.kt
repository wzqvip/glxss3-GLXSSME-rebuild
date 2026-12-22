package com.wzqvip.glxsscast.dlna

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import javax.xml.parsers.DocumentBuilderFactory

class UpnpTest {
    private fun parse(xml: String) =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml.byteInputStream())

    @Test fun descriptionsAreWellFormed() {
        val d = parse(Upnp.description("眼镜 <A&B>", "u-1"))
        assertEquals("眼镜 <A&B>", d.getElementsByTagName("friendlyName").item(0).textContent)
        for (s in Upnp.SERVICES) {
            val x = parse(Upnp.scpd(s))
            val names = x.getElementsByTagName("stateVariable")
            assertTrue(names.length > 0)
        }
    }

    @Test fun argToleratesUnescapedAmpersandAndPrefix() {
        val b = "<u:SetAVTransportURI><InstanceID>0</InstanceID><CurrentURI>http://a/b.mp4?x=1&y=2&amp;z=3</CurrentURI>" +
            "<CurrentURIMetaData>&lt;DIDL-Lite&gt;&lt;dc:title&gt;甲 &amp;amp; 乙&lt;/dc:title&gt;" +
            "&lt;res protocolInfo=&quot;http-get:*:video/mp4:*&quot;&gt;&lt;/res&gt;</CurrentURIMetaData></u:SetAVTransportURI>"
        assertEquals("http://a/b.mp4?x=1&y=2&z=3", Upnp.arg(b, "CurrentURI"))
        val meta = Upnp.arg(b, "CurrentURIMetaData")
        assertEquals("甲 & 乙", Upnp.title(meta))
        assertEquals("video/mp4", Upnp.mime(meta))
        assertNull(Upnp.arg(b, "Target"))
        assertEquals("http://a/?q=1&b", Upnp.arg("<CurrentURI><![CDATA[http://a/?q=1&b]]></CurrentURI>", "CurrentURI"))
    }

    @Test fun timeRoundTrip() {
        assertEquals("01:02:03", Upnp.time(3_723_900))
        assertEquals(3_723_000L, Upnp.parseTime("1:02:03"))
        assertEquals(3_723_500L, Upnp.parseTime("01:02:03.500"))
        assertEquals(65_000L, Upnp.parseTime("65"))
        for (bad in listOf("", "a:b:c", "1:2:3:4", "-1", "NaN", "::")) assertNull(bad, Upnp.parseTime(bad))
    }

    @Test fun searchMatching() {
        fun q(st: String) = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nst: $st\r\n\r\n"
        assertEquals(6, Upnp.matchSearch(q("ssdp:all"), "u").size)
        assertEquals(listOf(Upnp.DEVICE_TYPE), Upnp.matchSearch(q(Upnp.DEVICE_TYPE), "u"))
        assertEquals(listOf(Upnp.AV.type), Upnp.matchSearch(q(Upnp.AV.type), "u"))
        assertTrue(Upnp.matchSearch(q("urn:dial-multiscreen-org:service:dial:1"), "u").isEmpty())
        assertTrue(Upnp.matchSearch(Upnp.notify("x", "upnp:rootdevice", "l", true), "u").isEmpty())
    }

    @Test fun fitScale() {
        val screen = 1.6f
        fun check(f: VideoLcd.Fit, video: Float, x: Float, y: Float) {
            val (sx, sy) = f.scale(video, screen)
            assertEquals(x, sx, 1e-4f)
            assertEquals(y, sy, 1e-4f)
        }
        check(VideoLcd.Fit.CONTAIN, 16f / 9, 1f, 0.9f)
        check(VideoLcd.Fit.COVER, 16f / 9, 1.1111f, 1f)
        check(VideoLcd.Fit.CONTAIN, 0.8f, 0.5f, 1f)
        check(VideoLcd.Fit.COVER, 0.8f, 1f, 2f)
        check(VideoLcd.Fit.STRETCH, 3f, 1f, 1f)
    }

    @Test fun uncropRestoresFullPicture() {
        // 360 行放在 368 行的缓冲里，上下颠倒：系统给的是 1..359 行
        val a = LcdMath.uncrop(-358f / 368, 359f / 368, 360)
        assertEquals(-360f / 368, a.scale, 1e-5f)
        assertEquals(360f / 368, a.offset, 1e-5f)
        assertEquals(1f / 368, a.margin, 1e-6f)
        // 没有裁剪、或看不懂的矩阵：不动
        assertEquals(1f, LcdMath.uncrop(1f, 0f, 640).scale, 0f)
        assertEquals(0.5f, LcdMath.uncrop(0.5f, 0.1f, 331).scale, 0f)
    }

    /** 把一段片源喂给 FramePacer；放出时刻带 ±8 ms 抖动，返回上屏间隔（ms） */
    private fun pace(fps: Double, n: Int = 300): List<Double> {
        val p = FramePacer()
        val r = java.util.Random(1)
        val due = (0 until n).mapNotNull { i ->
            val pts = Math.round(i * 1e6 / fps)
            p.due(pts, 5_000_000_000L + pts * 1000 + ((r.nextDouble() - 0.5) * 16e6).toLong())
        }
        return due.zipWithNext { a, b -> (b - a) / 1e6 }.drop(60)
    }

    @Test fun pacerIsEvenAndHalvesHighFrameRates() {
        for ((fps, step) in listOf(24.0 to 41.667, 25.0 to 40.0, 29.97 to 33.367, 30.0 to 33.333, 50.0 to 40.0, 59.94 to 33.367, 60.0 to 33.333)) {
            val gaps = pace(fps)
            assertTrue("$fps", gaps.isNotEmpty())
            for (g in gaps) assertEquals("$fps", step, g, 0.6)
        }
    }

    @Test fun pacerResyncsAfterSeek() {
        val p = FramePacer()
        p.due(0, 1_000_000_000L)
        p.due(33_333, 1_033_333_000L)
        assertEquals(2_000_000_000L, p.due(90_000_000, 2_000_000_000L))
        assertEquals(3_000_000_000L, p.due(5_000_000, 3_000_000_000L))
    }

    @Test fun hudText() {
        val all = VideoHud.CLOCK or VideoHud.REMAIN or VideoHud.BATTERY or VideoHud.VOLTAGE
        assertEquals("3.97V  7%  -1:05  22:20", VideoHud.text(all, "22:20", 65_000, 7, 3973))
        assertEquals("-1:00:00  22:20", VideoHud.text(3, "22:20", 3_600_000, 7, 3973))
        assertEquals("22:20", VideoHud.text(all, "22:20", null, -1, 0))
        assertEquals("", VideoHud.text(0, "22:20", 1, 1, 1))
        val sensors = VideoHud.CLOCK or VideoHud.LUX or VideoHud.LEVEL
        assertEquals("↕+3° ↔-12°  80lx  22:20", VideoHud.text(sensors, "22:20", null, 7, 3973, 80, 2.6f, -12.2f))
        // 传感器没数据：不占位
        assertEquals("22:20", VideoHud.text(sensors, "22:20", null, 7, 3973))
    }

    @Test fun onlyNetworkUris() {
        assertTrue(Upnp.playable("HTTP://x/a"))
        assertFalse(Upnp.playable("file:///data/data/x"))
        assertFalse(Upnp.playable("content://media/1"))
    }

    private fun withServer(block: (UpnpHttpServer) -> Unit) {
        val s = UpnpHttpServer("t", "u", object : UpnpHttpServer.Handler {
            override fun invoke(service: Upnp.Service, action: String, body: String): Map<String, String> {
                if (action == "Seek") throw UpnpHttpServer.UpnpError(711, "Illegal seek target")
                return mapOf("CurrentVolume" to "42")
            }
            override fun state(service: Upnp.Service) = mapOf("TransportState" to "PLAYING")
        })
        s.start()
        try { block(s) } finally { s.stop() }
    }

    private fun soap(port: Int, svc: Upnp.Service, action: String): Pair<Int, String> {
        val c = URL("http://127.0.0.1:$port${svc.controlPath}").openConnection() as HttpURLConnection
        c.doOutput = true
        c.setChunkedStreamingMode(16)
        c.setRequestProperty("SOAPAction", "\"${svc.type}#$action\"")
        c.outputStream.use { it.write("<x><InstanceID>0</InstanceID></x>".toByteArray()) }
        val code = c.responseCode
        return code to (if (code < 400) c.inputStream else c.errorStream).readBytes().decodeToString()
    }

    @Test fun httpControlAndFaults() = withServer { s ->
        val (ok, body) = soap(s.port, Upnp.RC, "GetVolume")
        assertEquals(200, ok)
        assertEquals("42", Upnp.arg(body, "CurrentVolume"))
        val (bad, fault) = soap(s.port, Upnp.AV, "Seek")
        assertEquals(500, bad)
        assertEquals("711", Upnp.arg(fault, "errorCode"))
        assertEquals("401", Upnp.arg(soap(s.port, Upnp.AV, "Nope").second, "errorCode"))
    }

    @Test fun subscribeSendsInitialEventButOnlyToSubscriber() = withServer { s ->
        fun sub(cb: String): String = Socket("127.0.0.1", s.port).use { k ->
            k.getOutputStream().write("SUBSCRIBE ${Upnp.AV.eventPath} HTTP/1.1\r\nCALLBACK: <$cb>\r\nNT: upnp:event\r\n\r\n".toByteArray())
            k.getInputStream().readBytes().decodeToString()
        }
        java.net.ServerSocket(0).use { cb ->
            cb.soTimeout = 3000
            assertTrue(sub("http://127.0.0.1:${cb.localPort}/e").startsWith("HTTP/1.1 200"))
            cb.accept().use { k ->
                val b = ByteArray(4096)
                val n = k.getInputStream().read(b)
                assertTrue(String(b, 0, n).startsWith("NOTIFY /e HTTP/1.1"))
                k.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
            }
        }
        assertTrue(sub("http://192.0.2.1/e").startsWith("HTTP/1.1 412"))
    }
}
