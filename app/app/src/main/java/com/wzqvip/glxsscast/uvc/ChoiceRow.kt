package com.wzqvip.glxsscast.uvc

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** 一行单选：左边标签，右边等宽按钮，[selected] 高亮（-1 = 都不选） */
@Composable
fun ChoiceRow(
    label: String,
    options: List<String>,
    selected: Int,
    enabled: Boolean = true,
    onSelect: (Int) -> Unit
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, Modifier.width(56.dp), style = MaterialTheme.typography.bodySmall)
        options.forEachIndexed { i, text ->
            OutlinedButton(
                onClick = { onSelect(i) },
                enabled = enabled,
                contentPadding = PaddingValues(horizontal = 4.dp),
                colors = if (i == selected) {
                    ButtonDefaults.outlinedButtonColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer
                    )
                } else {
                    ButtonDefaults.outlinedButtonColors()
                },
                modifier = Modifier.weight(1f)
            ) { Text(text, maxLines = 1, style = MaterialTheme.typography.labelMedium) }
        }
    }
}
