package com.wzqvip.glxsscast.dlna

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.wzqvip.glxsscast.settings.Prefs
import com.wzqvip.glxsscast.uvc.ChoiceRow
import kotlinx.coroutines.delay

/** 「视频 App 投屏（DLNA）」：总开关 + 正在播放的控制 */
@Composable
fun DlnaSection() {
    val ctx = LocalContext.current
    val ui = DlnaService.ui
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("视频 App 投屏（DLNA）", style = MaterialTheme.typography.titleSmall)
                Text(
                    if (!ui.running) "打开后，视频 App 的「投屏」列表里会出现「${DlnaService.NAME}」，可以就在这台手机上投"
                    else if (ui.address.isEmpty()) "没有局域网：请连 Wi-Fi 或打开热点"
                    else "${if (ui.title.isEmpty()) "等待投屏" else "正在投屏"} · ${ui.address} · 同一局域网的设备都能投过来",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(checked = ui.running, onCheckedChange = {
                Prefs.get(ctx).dlnaOn = it
                if (it) DlnaService.start(ctx) else DlnaService.stop(ctx)
            })
        }
        if (ui.running) {
            var fit by remember { mutableStateOf(VideoLcd.Fit.from(Prefs.get(ctx).dlnaFit)) }
            ChoiceRow("画面", VideoLcd.Fit.entries.map { it.label }, fit.ordinal) {
                fit = VideoLcd.Fit.from(it)
                Prefs.get(ctx).dlnaFit = it
                DlnaService.setFit(fit)
            }
            Text(
                when (fit) {
                    VideoLcd.Fit.CONTAIN -> "完整显示，比例不对的地方留黑边（16:9 上下各 20 像素）"
                    VideoLcd.Fit.COVER -> "铺满不变形，多出来的裁掉（16:9 左右各裁 5%）"
                    VideoLcd.Fit.STRETCH -> "铺满不裁切，画面会变形（16:9 竖向拉长 11%）"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (ui.title.isNotEmpty()) {
            Text("${ui.state} · ${ui.title}", style = MaterialTheme.typography.bodySmall, maxLines = 2)
            var drag by remember { mutableStateOf<Float?>(null) }
            if (ui.durMs > 0) Slider(
                value = (drag ?: (ui.posMs.toFloat() / ui.durMs)).coerceIn(0f, 1f),
                onValueChange = { drag = it },
                onValueChangeFinished = {
                    drag?.let { DlnaService.seekTo((it * ui.durMs).toLong()) }
                    drag = null
                }
            )
            Text(
                "${Upnp.time(drag?.let { (it * ui.durMs).toLong() } ?: ui.posMs)} / ${Upnp.time(ui.durMs)} · 可以息屏；启动 HID 后 Fn 单击 = 暂停 / 继续",
                style = MaterialTheme.typography.bodySmall
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { DlnaService.togglePlay() }, Modifier.weight(1f)) {
                    Text(if (ui.state == "已暂停") "继续" else "暂停")
                }
                OutlinedButton(onClick = { DlnaService.stopPlayback() }, Modifier.weight(1f)) { Text("停止") }
            }
        }
        if (ui.error.isNotEmpty()) Text("⚠ ${ui.error}", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}

/** 眼镜画面上的常驻小字：手机投屏和视频投屏共用。改了半秒内生效。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HudSection(onItems: (Int) -> Unit = {}) {
    val p = Prefs.get(LocalContext.current)
    var items by remember { mutableStateOf(p.hudItems) }
    var corner by remember { mutableStateOf(p.hudCorner) }
    var size by remember { mutableStateOf(p.hudSize) }
    var alpha by remember { mutableStateOf(p.hudAlpha) }
    // 通知栏也能开关 HUD，跟着刷新
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            items = p.hudItems
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("HUD（手机投屏和视频投屏共用）", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            VideoHud.ITEMS.forEach { (bit, name) ->
                FilterChip(items and bit != 0, onClick = { items = items xor bit; p.hudItems = items; onItems(items) }, label = { Text(name) })
            }
        }
        Text(
            "全不选 = 不显示。「剩余」只在放视频时有；选「光照」「水平」会自动打开眼镜传感器",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (items != 0) {
            ChoiceRow("位置", VideoHud.CORNERS, corner) { corner = it; p.hudCorner = it }
            ChoiceRow("字号", VideoHud.SIZES, size) { size = it; p.hudSize = it }
            ChoiceRow("亮度", listOf("淡", "中", "亮"), VideoHud.ALPHAS.indexOf(alpha)) {
                alpha = VideoHud.ALPHAS[it]
                p.hudAlpha = alpha
            }
        }
    }
}
