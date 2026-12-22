package com.wzqvip.glxsscast.dlna

import com.wzqvip.glxsscast.diag.Oplog
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** DLNA 控制用的小 HTTP 服务：设备描述、SCPD、SOAP 控制、事件订阅。每个连接只处理一个请求。 */
class UpnpHttpServer(
    private val name: String,
    private val uuid: String,
    private val handler: Handler
) {
    class UpnpError(val code: Int, message: String) : Exception(message)

    interface Handler {
        /** 执行一个动作，返回输出参数；失败抛 [UpnpError] */
        fun invoke(service: Upnp.Service, action: String, body: String): Map<String, String>
        /** 订阅时要立刻推一次的当前状态 */
        fun state(service: Upnp.Service): Map<String, String>
    }

    companion object {
        /**
         * 固定端口：重开后控制端缓存的地址仍然有效；被占用时随机。
         * 要低于 32768：再往上是系统给出站连接随机分配的范围，会被别的 App 撞上。
         */
        private const val PREFERRED_PORT = 18494
        private const val MAX_BODY = 256 * 1024
        private const val MAX_LINE = 8 * 1024
        private const val MAX_HEADERS = 100
        private const val MAX_SUBS = 32
        private const val SUB_SECONDS = 1800L
    }

    private class Sub(val service: Upnp.Service, val url: String, @Volatile var expires: Long, var seq: Long = 0)

    private var server: ServerSocket? = null
    private val pool = ThreadPoolExecutor(0, 16, 30, TimeUnit.SECONDS, SynchronousQueue()) { r ->
        Thread(r, "dlna-http").apply { isDaemon = true }
    }
    private val events = Executors.newSingleThreadExecutor { r -> Thread(r, "dlna-event").apply { isDaemon = true } }
    private val subs = ConcurrentHashMap<String, Sub>()
    val port: Int get() = server?.localPort ?: 0

    fun start() {
        val s = ServerSocket()
        s.reuseAddress = true
        try {
            s.bind(InetSocketAddress(PREFERRED_PORT))
        } catch (_: java.io.IOException) {
            s.bind(InetSocketAddress(0))
        }
        server = s
        Thread({
            while (!s.isClosed) {
                val c = try {
                    s.accept()
                } catch (_: Throwable) {
                    break
                }
                try {
                    pool.execute { serve(c) }
                } catch (_: RejectedExecutionException) {
                    runCatching { c.close() }
                }
            }
        }, "dlna-accept").apply { isDaemon = true }.start()
    }

    fun stop() {
        runCatching { server?.close() }
        subs.clear()
        pool.shutdown()
        events.shutdown()
    }

    // ---------------------------------------------------------------- 请求

    private class Request(val method: String, val path: String, val headers: Map<String, String>, val body: String)

    private fun serve(c: Socket) {
        c.use {
            try {
                c.soTimeout = 10_000
                val req = read(BufferedInputStream(c.getInputStream()), c) ?: return
                route(req, c)
            } catch (t: Throwable) {
                if (t !is java.io.IOException) Oplog.logf("DLNA", "http 异常 %s: %s", t.javaClass.simpleName, t.message)
            }
        }
    }

    private fun line(i: InputStream): String? {
        val b = java.io.ByteArrayOutputStream()
        while (true) {
            val x = i.read()
            if (x < 0) return if (b.size() == 0) null else b.toString("UTF-8")
            if (x == '\n'.code) return b.toString("UTF-8").trimEnd('\r')
            if (b.size() >= MAX_LINE) throw java.io.IOException("line too long")
            b.write(x)
        }
    }

    private fun read(i: InputStream, c: Socket): Request? {
        val first = line(i)?.split(' ') ?: return null
        if (first.size < 2) return null
        val h = HashMap<String, String>()
        while (true) {
            val l = line(i) ?: break
            if (l.isEmpty()) break
            if (h.size >= MAX_HEADERS) throw java.io.IOException("too many headers")
            val k = l.indexOf(':')
            if (k > 0) h[l.substring(0, k).trim().lowercase()] = l.substring(k + 1).trim()
        }
        if (h["expect"].equals("100-continue", true)) {
            c.getOutputStream().apply { write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()); flush() }
        }
        val body = if (h["transfer-encoding"].equals("chunked", true)) chunked(i) else {
            val n = h["content-length"]?.toIntOrNull() ?: 0
            if (n !in 0..MAX_BODY) throw java.io.IOException("body too large")
            exactly(i, n)
        }
        // 有的控制端发绝对 URI
        val path = first[1].let { if (it.startsWith("http", true)) URI(it).rawPath else it }.substringBefore('?')
        return Request(first[0].uppercase(), path, h, String(body, Charsets.UTF_8))
    }

    private fun exactly(i: InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var o = 0
        while (o < n) {
            val r = i.read(b, o, n - o)
            if (r < 0) throw java.io.EOFException()
            o += r
        }
        return b
    }

    private fun chunked(i: InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        while (true) {
            val n = line(i)?.substringBefore(';')?.trim()?.toIntOrNull(16) ?: throw java.io.IOException("bad chunk")
            if (n == 0) return out.toByteArray()
            if (n < 0 || out.size() + n > MAX_BODY) throw java.io.IOException("body too large")
            out.write(exactly(i, n))
            line(i)
        }
    }

    private fun reply(c: Socket, code: Int, msg: String, body: String = "", extra: Map<String, String> = emptyMap(), head: Boolean = false) {
        val b = body.toByteArray()
        val sb = StringBuilder("HTTP/1.1 $code $msg\r\nSERVER: ${Upnp.SERVER}\r\nCONTENT-LENGTH: ${b.size}\r\nCONNECTION: close\r\n")
        if (b.isNotEmpty()) sb.append("CONTENT-TYPE: text/xml; charset=\"utf-8\"\r\nEXT:\r\n")
        extra.forEach { (k, v) -> sb.append("$k: $v\r\n") }
        c.getOutputStream().apply {
            write(sb.append("\r\n").toString().toByteArray())
            if (!head) write(b)
            flush()
        }
    }

    private fun route(r: Request, c: Socket) {
        when (r.method) {
            "GET", "HEAD" -> {
                val head = r.method == "HEAD"
                val svc = Upnp.SERVICES.firstOrNull { it.scpdPath == r.path }
                when {
                    r.path == "/description.xml" || r.path == "/" -> {
                        Oplog.logf("DLNA", "描述 ← %s ua=%s", c.inetAddress.hostAddress, r.headers["user-agent"])
                        reply(c, 200, "OK", Upnp.description(name, uuid), head = head)
                    }
                    svc != null -> reply(c, 200, "OK", Upnp.scpd(svc), head = head)
                    else -> reply(c, 404, "Not Found")
                }
            }
            "POST" -> control(r, c)
            "SUBSCRIBE" -> subscribe(r, c)
            "UNSUBSCRIBE" -> {
                val known = r.headers["sid"]?.let { subs.remove(it) } != null
                if (known) reply(c, 200, "OK") else reply(c, 412, "Precondition Failed")
            }
            else -> reply(c, 405, "Method Not Allowed")
        }
    }

    private fun control(r: Request, c: Socket) {
        val svc = Upnp.SERVICES.firstOrNull { it.controlPath == r.path } ?: return reply(c, 404, "Not Found")
        val action = Upnp.actionName(r.headers["soapaction"])
        try {
            val def = svc.actions[action] ?: throw UpnpError(401, "Invalid Action")
            val out = handler.invoke(svc, action!!, r.body)
            // 按 SCPD 声明的顺序输出，缺的补空
            val ordered = def.filter { it.out }.associate { it.name to (out[it.name] ?: "") }
            if (!action.startsWith("Get")) Oplog.logf("DLNA", "%s ← %s", action, c.inetAddress.hostAddress)
            reply(c, 200, "OK", Upnp.response(svc, action, ordered))
        } catch (e: UpnpError) {
            Oplog.logf("DLNA", "%s 拒绝 %d %s", action, e.code, e.message)
            reply(c, 500, "Internal Server Error", Upnp.fault(e.code, e.message ?: ""))
        }
    }

    // ---------------------------------------------------------------- 事件

    private fun subscribe(r: Request, c: Socket) {
        val svc = Upnp.SERVICES.firstOrNull { it.eventPath == r.path } ?: return reply(c, 404, "Not Found")
        val until = System.currentTimeMillis() + SUB_SECONDS * 1000
        r.headers["sid"]?.let { sid ->
            val s = subs[sid] ?: return reply(c, 412, "Precondition Failed")
            s.expires = until
            return reply(c, 200, "OK", extra = mapOf("SID" to sid, "TIMEOUT" to "Second-$SUB_SECONDS"))
        }
        val url = r.headers["callback"]?.substringAfter('<', "")?.substringBefore('>').orEmpty()
        if (!callbackAllowed(url, c.inetAddress)) return reply(c, 412, "Precondition Failed")
        prune()
        if (subs.size >= MAX_SUBS) return reply(c, 503, "Service Unavailable")
        val sid = "uuid:" + UUID.randomUUID()
        val sub = Sub(svc, url, until)
        subs[sid] = sub
        reply(c, 200, "OK", extra = mapOf("SID" to sid, "TIMEOUT" to "Second-$SUB_SECONDS"))
        push(sid, sub, handler.state(svc))
    }

    /** 回调地址必须是订阅者自己，否则任何人都能让我们往别处发请求（CallStranger, CVE-2020-12695） */
    private fun callbackAllowed(url: String, peer: InetAddress): Boolean = try {
        val u = URI(url)
        u.scheme.equals("http", true) && u.host != null && u.host.matches(Regex("[0-9.]+")) &&
            InetAddress.getByName(u.host) == peer
    } catch (_: Throwable) {
        false
    }

    private fun prune() {
        val now = System.currentTimeMillis()
        subs.entries.removeAll { it.value.expires < now }
    }

    fun publish(service: Upnp.Service, vars: Map<String, String>) {
        prune()
        subs.forEach { (sid, s) -> if (s.service === service) push(sid, s, vars) }
    }

    private fun push(sid: String, s: Sub, vars: Map<String, String>) {
        try {
            events.execute { send(sid, s, vars) }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun send(sid: String, s: Sub, vars: Map<String, String>) {
        val body = (if (s.service === Upnp.CM) Upnp.propertySet(vars) else Upnp.lastChange(s.service, vars)).toByteArray()
        try {
            // HttpURLConnection 不支持 NOTIFY，直接写 socket
            val u = URI(s.url)
            Socket().use { k ->
                k.connect(InetSocketAddress(u.host, if (u.port > 0) u.port else 80), 2000)
                k.soTimeout = 2000
                val path = (u.rawPath.orEmpty().ifEmpty { "/" }) + (u.rawQuery?.let { "?$it" } ?: "")
                k.getOutputStream().apply {
                    write(("NOTIFY $path HTTP/1.1\r\nHOST: ${u.rawAuthority}\r\nCONTENT-TYPE: text/xml; charset=\"utf-8\"\r\n" +
                        "NT: upnp:event\r\nNTS: upnp:propchange\r\nSID: $sid\r\nSEQ: ${s.seq++}\r\n" +
                        "CONTENT-LENGTH: ${body.size}\r\nCONNECTION: close\r\n\r\n").toByteArray())
                    write(body)
                    flush()
                }
                k.getInputStream().read()
            }
        } catch (t: Throwable) {
            // 对方已经关了：别让一个死订阅每次拖 2 秒
            if (t is java.net.ConnectException) subs.remove(sid)
        }
    }
}
