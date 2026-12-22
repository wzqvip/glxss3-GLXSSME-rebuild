package com.wzqvip.glxsscast.dlna

import java.util.Locale

/** UPnP / DLNA 的纯文本部分：设备描述、SCPD、SOAP 收发、时间格式。不碰 Android，可单元测试。 */
object Upnp {
    const val DEVICE_TYPE = "urn:schemas-upnp-org:device:MediaRenderer:1"
    const val SERVER = "Android UPnP/1.0 GLXSS3Cast/1.0"
    const val MAX_AGE = 1800

    /** 一个参数：名字、方向、关联状态变量 */
    class Arg(val name: String, val out: Boolean, val variable: String)
    class Service(val name: String, val actions: Map<String, List<Arg>>) {
        val type = "urn:schemas-upnp-org:service:$name:1"
        val id = "urn:upnp-org:serviceId:$name"
        val scpdPath = "/$name/scpd.xml"
        val controlPath = "/$name/control"
        val eventPath = "/$name/event"
    }

    /** "in:名=变量 out:名=变量" → 参数表 */
    private fun args(s: String): List<Arg> = s.split(' ').filter { it.isNotEmpty() }.map {
        val (dir, rest) = it.split(':', limit = 2)
        val (n, v) = rest.split('=', limit = 2)
        Arg(n, dir == "out", v)
    }

    private const val ID = "in:InstanceID=A_ARG_TYPE_InstanceID"

    val AV = Service(
        "AVTransport", linkedMapOf(
            "SetAVTransportURI" to args("$ID in:CurrentURI=AVTransportURI in:CurrentURIMetaData=AVTransportURIMetaData"),
            "SetNextAVTransportURI" to args("$ID in:NextURI=NextAVTransportURI in:NextURIMetaData=NextAVTransportURIMetaData"),
            "GetMediaInfo" to args(
                "$ID out:NrTracks=NumberOfTracks out:MediaDuration=CurrentMediaDuration out:CurrentURI=AVTransportURI " +
                    "out:CurrentURIMetaData=AVTransportURIMetaData out:NextURI=NextAVTransportURI " +
                    "out:NextURIMetaData=NextAVTransportURIMetaData out:PlayMedium=PlaybackStorageMedium " +
                    "out:RecordMedium=RecordStorageMedium out:WriteStatus=RecordMediumWriteStatus"
            ),
            "GetTransportInfo" to args("$ID out:CurrentTransportState=TransportState out:CurrentTransportStatus=TransportStatus out:CurrentSpeed=TransportPlaySpeed"),
            "GetPositionInfo" to args(
                "$ID out:Track=CurrentTrack out:TrackDuration=CurrentTrackDuration out:TrackMetaData=CurrentTrackMetaData " +
                    "out:TrackURI=CurrentTrackURI out:RelTime=RelativeTimePosition out:AbsTime=AbsoluteTimePosition " +
                    "out:RelCount=RelativeCounterPosition out:AbsCount=AbsoluteCounterPosition"
            ),
            "GetDeviceCapabilities" to args("$ID out:PlayMedia=PossiblePlaybackStorageMedia out:RecMedia=PossibleRecordStorageMedia out:RecQualityModes=PossibleRecordQualityModes"),
            "GetTransportSettings" to args("$ID out:PlayMode=CurrentPlayMode out:RecQualityMode=CurrentRecordQualityMode"),
            "GetCurrentTransportActions" to args("$ID out:Actions=CurrentTransportActions"),
            "Stop" to args(ID),
            "Play" to args("$ID in:Speed=TransportPlaySpeed"),
            "Pause" to args(ID),
            "Seek" to args("$ID in:Unit=A_ARG_TYPE_SeekMode in:Target=A_ARG_TYPE_SeekTarget"),
            "Next" to args(ID),
            "Previous" to args(ID),
        )
    )
    val RC = Service(
        "RenderingControl", linkedMapOf(
            "ListPresets" to args("$ID out:CurrentPresetNameList=PresetNameList"),
            "SelectPreset" to args("$ID in:PresetName=A_ARG_TYPE_PresetName"),
            "GetMute" to args("$ID in:Channel=A_ARG_TYPE_Channel out:CurrentMute=Mute"),
            "SetMute" to args("$ID in:Channel=A_ARG_TYPE_Channel in:DesiredMute=Mute"),
            "GetVolume" to args("$ID in:Channel=A_ARG_TYPE_Channel out:CurrentVolume=Volume"),
            "SetVolume" to args("$ID in:Channel=A_ARG_TYPE_Channel in:DesiredVolume=Volume"),
        )
    )
    val CM = Service(
        "ConnectionManager", linkedMapOf(
            "GetProtocolInfo" to args("out:Source=SourceProtocolInfo out:Sink=SinkProtocolInfo"),
            "GetCurrentConnectionIDs" to args("out:ConnectionIDs=CurrentConnectionIDs"),
            "GetCurrentConnectionInfo" to args(
                "in:ConnectionID=A_ARG_TYPE_ConnectionID out:RcsID=A_ARG_TYPE_RcsID out:AVTransportID=A_ARG_TYPE_AVTransportID " +
                    "out:ProtocolInfo=A_ARG_TYPE_ProtocolInfo out:PeerConnectionManager=A_ARG_TYPE_ConnectionManager " +
                    "out:PeerConnectionID=A_ARG_TYPE_ConnectionID out:Direction=A_ARG_TYPE_Direction out:Status=A_ARG_TYPE_ConnectionStatus"
            ),
        )
    )
    val SERVICES = listOf(AV, RC, CM)

    val SINK = listOf(
        "video/mp4", "video/mpeg", "video/x-flv", "video/x-matroska", "video/webm", "video/MP2T", "video/vnd.dlna.mpeg-tts",
        "application/x-mpegURL", "application/vnd.apple.mpegurl", "application/dash+xml", "video/*",
        "audio/mpeg", "audio/mp4", "audio/x-flac", "audio/*"
    ).joinToString(",") { "http-get:*:$it:*" }

    // ---------------------------------------------------------------- 描述

    fun description(name: String, uuid: String): String = buildString {
        append(XML).append("<root xmlns=\"urn:schemas-upnp-org:device-1-0\" xmlns:dlna=\"urn:schemas-dlna-org:device-1-0\">")
        append("<specVersion><major>1</major><minor>0</minor></specVersion><device>")
        append("<deviceType>$DEVICE_TYPE</deviceType><friendlyName>${esc(name)}</friendlyName>")
        append("<manufacturer>GLXSS3 Cast</manufacturer><manufacturerURL>https://github.com/wzqvip/glxss3-GLXSSME-rebuild</manufacturerURL>")
        append("<modelDescription>GLXSS3 AR glasses renderer</modelDescription><modelName>GLXSS3</modelName><modelNumber>1</modelNumber>")
        append("<UDN>uuid:$uuid</UDN><dlna:X_DLNADOC>DMR-1.50</dlna:X_DLNADOC><serviceList>")
        for (s in SERVICES) append(
            "<service><serviceType>${s.type}</serviceType><serviceId>${s.id}</serviceId><SCPDURL>${s.scpdPath}</SCPDURL>" +
                "<controlURL>${s.controlPath}</controlURL><eventSubURL>${s.eventPath}</eventSubURL></service>"
        )
        append("</serviceList></device></root>")
    }

    fun scpd(s: Service): String = buildString {
        append(XML).append("<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\"><specVersion><major>1</major><minor>0</minor></specVersion><actionList>")
        for ((n, a) in s.actions) {
            append("<action><name>$n</name><argumentList>")
            for (x in a) append(
                "<argument><name>${x.name}</name><direction>${if (x.out) "out" else "in"}</direction>" +
                    "<relatedStateVariable>${x.variable}</relatedStateVariable></argument>"
            )
            append("</argumentList></action>")
        }
        append("</actionList><serviceStateTable>")
        for (v in s.actions.values.flatten().map { it.variable }.distinct()) append(variable(v))
        if (s !== CM) append("<stateVariable sendEvents=\"yes\"><name>LastChange</name><dataType>string</dataType></stateVariable>")
        append("</serviceStateTable></scpd>")
    }

    private fun variable(v: String): String {
        val type = when (v) {
            "Mute" -> "boolean"
            "Volume" -> "ui2"
            "A_ARG_TYPE_InstanceID", "NumberOfTracks", "CurrentTrack" -> "ui4"
            "A_ARG_TYPE_ConnectionID", "A_ARG_TYPE_RcsID", "A_ARG_TYPE_AVTransportID",
            "RelativeCounterPosition", "AbsoluteCounterPosition" -> "i4"
            else -> "string"
        }
        val allowed = when (v) {
            "TransportState" -> listOf("STOPPED", "PLAYING", "PAUSED_PLAYBACK", "TRANSITIONING", "NO_MEDIA_PRESENT")
            "A_ARG_TYPE_SeekMode" -> listOf("REL_TIME", "ABS_TIME", "TRACK_NR")
            "A_ARG_TYPE_Channel" -> listOf("Master")
            else -> emptyList()
        }
        val events = if (v in setOf("SourceProtocolInfo", "SinkProtocolInfo", "CurrentConnectionIDs")) "yes" else "no"
        return "<stateVariable sendEvents=\"$events\"><name>$v</name><dataType>$type</dataType>" +
            (if (allowed.isEmpty()) "" else allowed.joinToString("", "<allowedValueList>", "</allowedValueList>") { "<allowedValue>$it</allowedValue>" }) +
            (if (v == "Volume") "<allowedValueRange><minimum>0</minimum><maximum>100</maximum><step>1</step></allowedValueRange>" else "") +
            "</stateVariable>"
    }

    // ---------------------------------------------------------------- SOAP

    /** `"urn:…:AVTransport:1#Play"` → `Play` */
    fun actionName(soapAction: String?): String? =
        soapAction?.trim()?.trim('"')?.substringAfter('#', "")?.takeIf { it.isNotEmpty() }

    /**
     * 取一个参数。故意不用 XML 解析器：有的视频 App 发来的地址里 `&` 没转义，
     * 严格解析会整条失败。
     */
    fun arg(body: String, name: String): String? {
        val m = Regex("<(?:\\w+:)?$name(?:\\s[^>]*)?>(.*?)</(?:\\w+:)?$name\\s*>", RegexOption.DOT_MATCHES_ALL).find(body)
            ?: return null
        val raw = m.groupValues[1].trim()
        return if (raw.startsWith("<![CDATA[")) raw.removePrefix("<![CDATA[").removeSuffix("]]>") else unesc(raw)
    }

    fun response(s: Service, action: String, out: Map<String, String>): String =
        envelope("<u:${action}Response xmlns:u=\"${s.type}\">" +
            out.entries.joinToString("") { "<${it.key}>${esc(it.value)}</${it.key}>" } + "</u:${action}Response>")

    fun fault(code: Int, desc: String): String = envelope(
        "<s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail>" +
            "<UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>$code</errorCode>" +
            "<errorDescription>${esc(desc)}</errorDescription></UPnPError></detail></s:Fault>"
    )

    private fun envelope(body: String) = XML +
        "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
        "<s:Body>$body</s:Body></s:Envelope>"

    /** 事件正文：LastChange 里再套一层转义过的 XML */
    fun lastChange(s: Service, vars: Map<String, String>): String {
        val ns = if (s === RC) "urn:schemas-upnp-org:metadata-1-0/RCS/" else "urn:schemas-upnp-org:metadata-1-0/AVT/"
        val inner = "<Event xmlns=\"$ns\"><InstanceID val=\"0\">" + vars.entries.joinToString("") {
            val ch = if (it.key == "Volume" || it.key == "Mute") " channel=\"Master\"" else ""
            "<${it.key}$ch val=\"${esc(it.value)}\"/>"
        } + "</InstanceID></Event>"
        return propertySet(mapOf("LastChange" to inner))
    }

    fun propertySet(vars: Map<String, String>): String = XML +
        "<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">" +
        vars.entries.joinToString("") { "<e:property><${it.key}>${esc(it.value)}</${it.key}></e:property>" } + "</e:propertyset>"

    // ---------------------------------------------------------------- 元数据 / 时间

    fun title(didl: String?): String = didl?.let { arg(it, "title") }.orEmpty()

    /** DIDL 里 `protocolInfo="http-get:*:video/mp4:*"` 的 MIME */
    fun mime(didl: String?): String? = didl
        ?.let { Regex("protocolInfo=[\"'][^:\"']*:[^:\"']*:([^:\"']+):").find(it)?.groupValues?.get(1) }

    /** 只接受网络地址：控制端在局域网里，不能让它读 `file:` / `content:` */
    fun playable(uri: String): Boolean =
        uri.startsWith("http://", true) || uri.startsWith("https://", true)

    fun time(ms: Long): String {
        val s = ms.coerceAtLeast(0) / 1000
        return String.format(Locale.US, "%02d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
    }

    /** `H+:MM:SS[.F+]`，也容忍 `MM:SS` 和纯秒数；不合法返回 null */
    fun parseTime(t: String): Long? {
        val p = t.trim().split(':')
        if (p.size > 3 || p.any { it.isEmpty() }) return null
        var sec = 0.0
        for (x in p) sec = sec * 60 + (x.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 } ?: return null)
        return Math.round(sec * 1000)
    }

    // ---------------------------------------------------------------- SSDP

    fun targets(uuid: String): List<String> =
        listOf("upnp:rootdevice", "uuid:$uuid", DEVICE_TYPE) + SERVICES.map { it.type }

    fun usn(uuid: String, target: String) = if (target == "uuid:$uuid") target else "uuid:$uuid::$target"

    /** M-SEARCH 报文 → 该回复哪些 target；不是搜索或搜的不是我们则为空 */
    fun matchSearch(packet: String, uuid: String): List<String> {
        if (!packet.startsWith("M-SEARCH", true)) return emptyList()
        val st = packet.lineSequence().firstOrNull { it.startsWith("ST:", true) }?.substring(3)?.trim() ?: return emptyList()
        return if (st.equals("ssdp:all", true)) targets(uuid) else targets(uuid).filter { it.equals(st, true) }
    }

    fun searchResponse(uuid: String, target: String, location: String) = "HTTP/1.1 200 OK\r\n" +
        "CACHE-CONTROL: max-age=$MAX_AGE\r\nEXT:\r\nLOCATION: $location\r\nSERVER: $SERVER\r\n" +
        "ST: $target\r\nUSN: ${usn(uuid, target)}\r\nCONTENT-LENGTH: 0\r\n\r\n"

    fun notify(uuid: String, target: String, location: String, alive: Boolean) = "NOTIFY * HTTP/1.1\r\n" +
        "HOST: 239.255.255.250:1900\r\n" +
        (if (alive) "CACHE-CONTROL: max-age=$MAX_AGE\r\nLOCATION: $location\r\nSERVER: $SERVER\r\n" else "") +
        "NT: $target\r\nNTS: ssdp:${if (alive) "alive" else "byebye"}\r\nUSN: ${usn(uuid, target)}\r\n\r\n"

    const val XML = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"

    fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    fun unesc(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
        .replace("&apos;", "'").replace("&#39;", "'").replace("&#38;", "&").replace("&amp;", "&")
}
