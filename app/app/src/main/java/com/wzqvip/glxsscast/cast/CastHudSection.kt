package com.wzqvip.glxsscast.cast

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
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
import kotlinx.coroutines.delay

/**
 * 「AA 画面 → 眼镜」的显示设置：内容区识别。
 *
 * 与 [AaCastSection]（怎么设 OpenHeadUnit、息屏、抓帧取证）互补：
 * 这里只管**画面怎么映射**，写 [CastService] 的静态字段，下一帧就生效。
 */
@Composable
fun CastHudSection(onStatus: (String) -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { Prefs.get(ctx) }

    var contentDetect by remember { mutableStateOf(prefs.aaContentDetect) }
    var contentDesc by remember { mutableStateOf(CastService.contentDesc) }
    var running by remember { mutableStateOf(CastService.running) }
    var fps by remember { mutableStateOf(CastService.fps) }
    var mode by remember { mutableStateOf(CastService.fillMode) }

    // 首帧把 UI 状态同步到运行时（服务没起来时也保持一致）
    LaunchedEffect(Unit) {
        CastService.aaContent = contentDetect
        while (true) {
            contentDesc = CastService.contentDesc
            running = CastService.running
            fps = CastService.fps
            mode = CastService.fillMode
            delay(1000)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("AA 画面 → 眼镜：映射", style = MaterialTheme.typography.titleSmall)

        Text(
            if (!running) {
                "投屏未运行 · 内容区识别: " + (if (contentDetect) "开" else "关")
            } else {
                "画面模式 ${CastService.modeName(mode)} · 抓取 ${CastService.captureDesc.ifEmpty { "?" }}" +
                    " · AA 内容区 ${contentDesc.ifEmpty { "全屏" }} · %.1f fps".format(fps)
            },
            style = MaterialTheme.typography.bodySmall
        )

        // ---- 内容区识别 ----
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("识别 AA 内容区（剥黑边）", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "默认开。OpenHeadUnit 全屏时 AA 是 16:9、左右各 210 px 黑边；" +
                        "剥掉后「适应」→ 640×360（上下各 20 px），「裁剪」只切 5%（旧版切 13%）。",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Switch(
                checked = contentDetect,
                onCheckedChange = {
                    contentDetect = it
                    CastService.aaContent = it
                    prefs.aaContentDetect = it
                    onStatus(if (it) "AA 内容区识别: 开" else "AA 内容区识别: 关（旧版整幅映射）")
                }
            )
        }
    }
}
