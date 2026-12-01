package com.bugchecking.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import kotlin.math.roundToInt

internal object DeveloperFeatureGate {
    val lifeJourneyEnabled: Boolean
        get() = BuildConfig.SHOW_DEVELOPER_FEATURES
}

internal fun formatLifeJourneyDeveloperAnnotation(accuracyMeters: Float?, confidence: Int): String {
    val accuracy = accuracyMeters?.takeIf { it.isFinite() && it >= 0f }
        ?.let { "定位精度 ±${it.roundToInt()}米" }
        ?: "定位精度未知"
    return "开发批注 · $accuracy · 推断置信度 ${confidence.coerceIn(0, 100)}%"
}

@Composable
internal fun LifeJourneyDeveloperSettingsSection(
    onDeleteToday: () -> Unit,
    onDeleteAll: () -> Unit,
) {
    if (!DeveloperFeatureGate.lifeJourneyEnabled) return
    var deleteTodayConfirm by remember { mutableStateOf(false) }
    var deleteAllConfirm by remember { mutableStateOf(false) }

    Text("开发者功能", style = MaterialTheme.typography.titleMedium)
    Card(
        shape = PassportTokens.shapes.cardShape,
        colors = CardDefaults.cardColors(
            containerColor = primaryPageCardColor(),
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(
                horizontal = PassportTokens.content.cardHorizontalPadding,
                vertical = PassportTokens.content.cardVerticalPadding,
            ),
            horizontalArrangement = Arrangement.spacedBy(PassportSpacing.xs),
        ) {
            OutlinedButton(
                onClick = { deleteTodayConfirm = true },
                shape = PassportTokens.shapes.buttonShape,
                modifier = Modifier.weight(1f),
            ) { Text("清除今天的自动轨迹") }
            TextButton(
                onClick = { deleteAllConfirm = true },
                shape = PassportTokens.shapes.buttonShape,
                modifier = Modifier.weight(1f),
            ) { Text("清除全部自动轨迹") }
        }
    }

    if (deleteTodayConfirm) AlertDialog(
        onDismissRequest = { deleteTodayConfirm = false },
        title = { Text("清除今天的自动轨迹？") },
        text = { Text("会删除今天的自动采样、分段、停留修正、摘要和已缓存健康关联。AI Passport 与手动打卡不受影响，已有外部备份也不会删除。") },
        confirmButton = {
            TextButton(onClick = { deleteTodayConfirm = false; onDeleteToday() }) { Text("删除") }
        },
        dismissButton = { TextButton(onClick = { deleteTodayConfirm = false }) { Text("取消") } },
    )
    if (deleteAllConfirm) AlertDialog(
        onDismissRequest = { deleteAllConfirm = false },
        title = { Text("清除全部自动轨迹？") },
        text = { Text("会清除全部生活轨迹数据并暂停自动记录，但保留当前模式与系统权限。AI Passport、手动打卡和已有外部备份不受影响。") },
        confirmButton = {
            TextButton(onClick = { deleteAllConfirm = false; onDeleteAll() }) { Text("全部删除") }
        },
        dismissButton = { TextButton(onClick = { deleteAllConfirm = false }) { Text("取消") } },
    )
}
