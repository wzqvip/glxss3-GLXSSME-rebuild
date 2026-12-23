package com.wzqvip.glxsscast.ai

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.wzqvip.glxsscast.record.RecordSource
import com.wzqvip.glxsscast.uvc.ChoiceRow
import java.io.File

/**
 * @param usbOpen 普通固件已连接
 * @param openCamera 打开摄像头（已打开时无动作）
 * @param beforeAi 换固件前停掉投屏、录像和摄像头
 */
@Composable
fun AiLabSection(usbOpen: Boolean, openCamera: () -> Unit, camera: () -> com.wzqvip.glxsscast.uvc.UvcCamera?, beforeAi: () -> Unit) {
    val ctx = LocalContext.current
    val small = MaterialTheme.typography.bodySmall
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = { if (AiLab.scanning) AiLab.stopAll() else { openCamera(); AiLab.startScan(camera) } },
            enabled = AiLab.scanning || (usbOpen && !AiLab.aiOn),
            modifier = Modifier.weight(1f)
        ) { Text(if (AiLab.scanning) "停止扫码" else "扫码") }
        Button(
            onClick = { if (AiLab.aiOn) AiLab.stopAll() else { beforeAi(); AiLab.startAi(ctx) } },
            enabled = AiLab.aiOn || (usbOpen && !AiLab.scanning && AiLab.FW !in AiLab.missing(ctx)),
            modifier = Modifier.weight(1f)
        ) { Text(if (AiLab.aiOn) "退出 AI 固件" else "启动 AI 固件") }
    }
    if (AiLab.status.isNotEmpty()) Text(AiLab.status, style = MaterialTheme.typography.bodyMedium)
    if (AiLab.aiOn) {
        ChoiceRow("识别", if (HandTracker.supported) listOf("二维码", "物体", "骨骼", "手势") else listOf("二维码", "物体", "骨骼"), AiLab.mode) { AiLab.mode = it }
        if (AiLab.mode == AiLab.MODE_OBJECT) {
            TypePicker()
        }
        if (AiLab.mode == AiLab.MODE_POSE && !AiLab.zoom) {
            ChoiceRow("速度", listOf("快", "看得远"), if (AiLab.poseFar) 1 else 0) { AiLab.poseFar = it == 1 }
        }
        if (AiLab.mode == AiLab.MODE_HAND) {
            ChoiceRow("手数", listOf("一只（快）", "两只"), AiLab.handCount - 1) { AiLab.handCount = it + 1 }
        }
        if (AiLab.mode != AiLab.MODE_QR) {
            ChoiceRow("范围", listOf("全画面", "中间放大"), if (AiLab.zoom) 1 else 0) { AiLab.zoom = it == 1 }
        }
        ChoiceRow("眼镜", listOf("画面+标记", "只有标记", "关"), AiLab.screen) { AiLab.screen = it }
        AiLab.preview?.let {
            Image(it.asImageBitmap(), "眼镜摄像头画面", Modifier.fillMaxWidth().aspectRatio(16f / 9f))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TapeButton(RecordSource.AI_SCREEN, Modifier.weight(1f))
                TapeButton(RecordSource.AI_CAMERA, Modifier.weight(1f))
            }
            Text("录屏：摄像头画面加识别标记。录制摄像头：只有画面。可以同时录，都带声音，存到相册的「GLXSS3」。", style = small)
        }
    } else if (AiLab.leftover(ctx)) {
        OutlinedButton(onClick = { AiLab.restoreNormal(ctx) }, modifier = Modifier.fillMaxWidth()) { Text("恢复普通固件") }
    }
    if (AiTape.note.isNotEmpty()) Text(AiTape.note, style = small)
    if (AiLab.info.isNotEmpty()) Text(AiLab.info, style = small)
    for (t in AiLab.results) {
        val url = AiLab.link(t)
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            Text(t, Modifier.weight(1f), style = small, maxLines = 4)
            Button(onClick = {
                if (url != null) {
                    try {
                        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: ActivityNotFoundException) {
                        Toast.makeText(ctx, "没有能打开链接的应用", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                        .setPrimaryClip(ClipData.newPlainText("二维码", t))
                    Toast.makeText(ctx, "已复制", Toast.LENGTH_SHORT).show()
                }
            }) { Text(if (url != null) "打开" else "复制") }
        }
    }
    Text(
        "扫码：手机解码，不换固件。\nAI 固件：临时换成 G26 固件，二维码、物体、骨骼在眼镜里识别，手势由手机识别；结果可以显示在眼镜里；期间投屏、拍照和传感器不能用，退出后自动恢复。\n觉得标记跟不上：“眼镜”选“只有标记”，物体和骨骼识别会快一些。",
        style = small
    )

    var refresh by remember { mutableIntStateOf(0) }
    val miss = remember(refresh) { AiLab.missing(ctx) }
    if (miss.isNotEmpty()) {
        var target by remember { mutableStateOf("") }
        val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null || target.isEmpty()) return@rememberLauncherForActivityResult
            val ok = runCatching {
                val tmp = File(ctx.filesDir, "$target.tmp")
                ctx.contentResolver.openInputStream(uri)!!.use { i -> tmp.outputStream().use { i.copyTo(it) } }
                check(tmp.length() in 1000..(40L shl 20)) { "大小不对" }
                check(tmp.renameTo(File(ctx.filesDir, target)))
            }.isSuccess
            Toast.makeText(ctx, if (ok) "已导入" else "导入失败", Toast.LENGTH_SHORT).show()
            refresh++
        }
        Text("AI 固件要自备原厂文件（不随 App 分发）：G26 固件必需，QRScanner.bin 只用于二维码模式。", style = small)
        for (m in miss) OutlinedButton(
            onClick = { target = m; pick.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()
        ) { Text(if (m == AiLab.FW) "导入 G26 固件（.img）" else "导入 QRScanner.bin") }
    }
}

@Composable
private fun TapeButton(src: RecordSource, modifier: Modifier) {
    val ctx = LocalContext.current
    val s = AiTape.seconds[src]
    Button(onClick = { AiTape.toggle(ctx, src) }, enabled = AiTape.busy[src] != true, modifier = modifier) {
        Text(if (s != null) "■ 停止 %d:%02d".format(s / 60, s % 60) else "● ${src.label}")
    }
}

/** 物体种类：一键全部 / 只认人，或逐个勾选 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun TypePicker() {
    val t = AiLab.types
    var custom by remember { mutableStateOf(t != SsdDecoder.ALL && t != setOf(SsdDecoder.PERSON)) }
    ChoiceRow("种类", listOf("全部", "只认人", "自选"), if (custom) 2 else if (t == SsdDecoder.ALL) 0 else 1) {
        custom = it == 2
        if (it == 0) AiLab.types = SsdDecoder.ALL
        if (it == 1) AiLab.types = setOf(SsdDecoder.PERSON)
    }
    if (custom) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (k in SsdDecoder.ALL) {
            // 至少留一种
            FilterChip(k in t, onClick = { (if (k in t) t - k else t + k).let { if (it.isNotEmpty()) AiLab.types = it } }, label = { Text(SsdDecoder.NAMES[k]) })
        }
    }
}
