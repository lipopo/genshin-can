package com.teyvat.companion.ui.gacha

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.teyvat.companion.core.storage.MetadataStore
import com.teyvat.companion.domain.BannerSummary
import com.teyvat.companion.domain.FiveStarPull
import com.teyvat.companion.domain.GachaAnalyzer
import com.teyvat.companion.ui.MainViewModel
import com.teyvat.companion.ui.theme.FiveStarGold
import com.teyvat.companion.ui.theme.LuckyGreen
import com.teyvat.companion.ui.theme.UnluckyRed
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
fun GachaScreen(vm: MainViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val activeAccount by vm.activeAccount.collectAsState()
    val summaries by vm.bannerSummaries.collectAsState()
    val selectedBanner by vm.selectedBanner.collectAsState()
    val shizukuStatus by vm.shizukuStatus.collectAsState()
    val isBusy by vm.isBusy.collectAsState()

    var showUrlDialog by remember { mutableStateOf(false) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val jsonText = vm.buildUigfExport()
                if (jsonText == null) {
                    vm.notify("没有可导出的账号数据")
                    return@launch
                }
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(jsonText.toByteArray(Charsets.UTF_8))
                    } ?: error("无法打开目标文件")
                }.onSuccess {
                    vm.notify("UIGF v4 备份导出成功")
                }.onFailure {
                    vm.notify("导出失败：${it.message}")
                }
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                        ?: error("无法读取文件")
                }.onSuccess { raw ->
                    vm.importUigfJson(raw)
                }.onFailure {
                    vm.notify("读取文件失败：${it.message}")
                }
            }
        }
    }

    val currentSummary = summaries[selectedBanner] ?: GachaAnalyzer.analyzeBanner(selectedBanner, emptyList())

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text(
                text = "抽卡记录分析",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )
            if (activeAccount != null) {
                Text(
                    text = "${activeAccount!!.nickname} · UID ${activeAccount!!.uid}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Primary Actions
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { vm.syncGachaViaStoken() },
                    enabled = !isBusy,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("一键同步")
                }
                OutlinedButton(
                    onClick = { showUrlDialog = true },
                    enabled = !isBusy,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.Link, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("粘贴链接")
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        val uid = activeAccount?.uid ?: "genshin"
                        exportLauncher.launch("UIGF_v4_$uid.json")
                    },
                    enabled = activeAccount != null && !isBusy,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.FileDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("导出 UIGF", style = MaterialTheme.typography.labelLarge)
                }
                OutlinedButton(
                    onClick = { importLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
                    enabled = !isBusy,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.FileUpload, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("导入 UIGF", style = MaterialTheme.typography.labelLarge)
                }
            }
        }

        // Banner Filter Chips
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                GachaAnalyzer.TRACKED_BANNERS.forEach { banner ->
                    val count = summaries[banner]?.totalPulls ?: 0
                    FilterChip(
                        selected = selectedBanner == banner,
                        onClick = { vm.selectBanner(banner) },
                        label = { Text("${MetadataStore.bannerName(banner)} ($count)") }
                    )
                }
            }
        }

        // Summary Pity Card
        item {
            PitySummaryCard(currentSummary)
        }

        // 5-Star History Header
        item {
            Text(
                text = "五星出货记录 (${currentSummary.fiveStarCount})",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        if (currentSummary.fiveStarHistory.isEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                ) {
                    Text(
                        text = if (activeAccount == null) {
                            "请先在「我的」页面扫码登录米游社，或点击上方「粘贴链接」直接导入抽卡记录。"
                        } else {
                            "当前卡池暂无五星记录，点击「一键同步」拉取最新抽卡数据。"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        } else {
            items(currentSummary.fiveStarHistory, key = { it.id }) { pull ->
                FiveStarRow(pull)
            }
        }
    }

    if (showUrlDialog) {
        PasteGachaUrlDialog(
            shizukuReady = shizukuStatus.isReady,
            onDismiss = { showUrlDialog = false },
            onExtractViaShizuku = {
                showUrlDialog = false
                vm.extractAndSyncGachaViaShizuku()
            },
            onSubmit = { url ->
                showUrlDialog = false
                vm.syncGachaViaUrl(url)
            }
        )
    }
}

@Composable
private fun PitySummaryCard(summary: BannerSummary) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = summary.bannerName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                if (summary.isNextGuaranteed) {
                    Surface(
                        color = FiveStarGold.copy(alpha = 0.16f),
                        shape = RoundedCornerShape(99.dp)
                    ) {
                        Text(
                            text = "大保底",
                            color = FiveStarGold,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "当前垫抽：${summary.currentFiveStarPity} / ${summary.hardPity}",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "4★ 垫抽：${summary.currentFourStarPity}/10",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                val progress = (summary.currentFiveStarPity.toFloat() / summary.hardPity.toFloat())
                    .coerceIn(0f, 1f)
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = FiveStarGold
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                StatCell("总抽数", "${summary.totalPulls}")
                StatCell("平均出金", if (summary.fiveStarCount > 0) String.format(Locale.US, "%.1f", summary.averageFiveStarPulls) else "-")
                StatCell(
                    "小保底不歪",
                    summary.win5050Rate?.let { String.format(Locale.US, "%.0f%%", it * 100.0) } ?: "-"
                )
                StatCell("四星数量", "${summary.fourStarCount}")
            }
        }
    }
}

@Composable
private fun StatCell(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(text = value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun FiveStarRow(pull: FiveStarPull) {
    val luckColor = when {
        pull.pullCount <= 45 -> LuckyGreen
        pull.pullCount >= 74 -> UnluckyRed
        else -> FiveStarGold
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(FiveStarGold.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.Star, contentDescription = null, tint = FiveStarGold)
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = pull.name,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (pull.isStandardLoss) {
                        TagChip("歪", UnluckyRed)
                    } else if (pull.isGuaranteed) {
                        TagChip("保底", MaterialTheme.colorScheme.primary)
                    }
                }
                Text(
                    text = pull.time,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                text = "${pull.pullCount} 抽",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = luckColor
            )
        }
    }
}

@Composable
private fun TagChip(text: String, color: Color) {
    Surface(
        color = color.copy(alpha = 0.14f),
        shape = RoundedCornerShape(6.dp)
    ) {
        Text(
            text = text,
            color = color,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

@Composable
private fun PasteGachaUrlDialog(
    shizukuReady: Boolean,
    onDismiss: () -> Unit,
    onExtractViaShizuku: () -> Unit,
    onSubmit: (String) -> Unit
) {
    var input by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("粘贴抽卡记录链接") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "支持国服与国际服包含 authkey 的祈愿链接（也可直接粘贴抓包/脚本输出的整段文本）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(
                    onClick = onExtractViaShizuku,
                    enabled = shizukuReady,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.Bolt, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        if (shizukuReady) "Shizuku 一键提取原神本地抽卡链接"
                        else "Shizuku 一键提取（请先在「我的」授权 Shizuku）"
                    )
                }
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = { Text("https://.../getGachaLog?...authkey=...") },
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(onClick = { onSubmit(input) }, enabled = input.isNotBlank()) {
                Text("开始导入")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
