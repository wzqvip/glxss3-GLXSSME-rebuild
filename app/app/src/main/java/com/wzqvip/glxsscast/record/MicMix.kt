package com.wzqvip.glxsscast.record

/** 录像收声：眼镜左声道是后麦克风，右声道是前麦克风 */
enum class MicPick(val id: String, val label: String) {
    MIX("mix", "默认"), FRONT("front", "前麦"), REAR("rear", "后麦"), STEREO("stereo", "双声道");

    companion object { fun from(id: String?) = entries.firstOrNull { it.id == id } ?: MIX }
}

/** 从 16 bit 小端交错双声道里取一个声道，原地压缩；返回新长度（字节） */
fun pickChannel(pcm: ByteArray, len: Int, right: Boolean): Int {
    var o = 0
    var i = if (right) 2 else 0
    while (i + 1 < len) {
        pcm[o++] = pcm[i]
        pcm[o++] = pcm[i + 1]
        i += 4
    }
    return o
}
