package com.teyvat.companion.ui.abyss

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.teyvat.companion.data.api.AbyssFloor
import com.teyvat.companion.data.repository.AbyssMvpSummary
import com.teyvat.companion.ui.MainViewModel
import com.teyvat.companion.ui.theme.FiveStarGold
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun AbyssScreen(vm: MainViewModel) {
    val records by vm.abyssRecords.collectAsState()
    val characters by vm.characters.collectAsState()
    val isBusy by vm.isBusy.collectAsState()
    val json = vm.container.json
    val metadata = vm.container.metadataStore
    val charNameMap = remember(characters) {
        characters.associate { it.avatarId to it.name }
    }

    var selectedScheduleId by remember(records) {
        mutableStateOf(records.firstOrNull()?.scheduleId)
    }
    val current = records.firstOrNull { it.scheduleId == selectedScheduleId } ?: records.firstOrNull()

    val floors = remember(current?.floorsJson) {
        current?.let {
            runCatching { json.decodeFromString<List<AbyssFloor>>(it.floorsJson) }.getOrDefault(emptyList())
        }.orEmpty().sortedByDescending { it.index }
    }
    val mvp = remember(current?.mvpStatsJson) {
        current?.let {
            runCatching { json.decodeFromString<AbyssMvpSummary>(it.mvpStatsJson) }.getOrNull()
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "深境螺旋配队归档",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "已本地留存 ${records.size} 期（突破官方仅 2 期限制）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Button(onClick = { vm.syncSpiralAbyss() }, enabled = !isBusy) {
                    Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("同步")
                }
            }
        }

        if (records.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    records.forEach { r ->
                        FilterChip(
                            selected = current?.scheduleId == r.scheduleId,
                            onClick = { selectedScheduleId = r.scheduleId },
                            label = { Text("第 ${r.scheduleId} 期 (${r.totalStar}★)") }
                        )
                    }
                }
            }
        }

        if (current == null) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                ) {
                    Text(
                        text = "暂无深渊战绩记录。在「我的」页面登录米游社后，点击「同步」即可自动保存当期与上期上下半真实出战配队。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        } else {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "周期：${formatDate(current.startTime)} ~ ${formatDate(current.endTime)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            AbyssMetric("最深抵达", current.maxFloor.ifBlank { "-" })
                            AbyssMetric("获得渊星", "${current.totalStar} ★")
                            AbyssMetric("战斗次数", "${current.totalBattleTimes}")
                            AbyssMetric("获胜次数", "${current.totalWinTimes}")
                        }
                        if (mvp != null && mvp.damageValue > 0) {
                            HorizontalDivider()
                            val mvpName = charNameMap[mvp.damageAvatarId]
                                ?.takeIf { it.isNotBlank() && !it.startsWith("角色#") }
                                ?: metadata.resolveCharacterName(mvp.damageAvatarId)
                            Text(
                                text = "最强一击：$mvpName · ${mvp.damageValue}",
                                style = MaterialTheme.typography.bodySmall,
                                color = FiveStarGold,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }

            items(floors, key = { it.index }) { floor ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "第 ${floor.index} 层",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "${floor.star} / ${floor.maxStar} ★",
                                style = MaterialTheme.typography.bodyMedium,
                                color = FiveStarGold,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        floor.levels.forEach { level ->
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = "第 ${level.index} 间 · ${level.star}/${level.maxStar}★",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                level.battles.forEach { battle ->
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Surface(
                                            color = MaterialTheme.colorScheme.surfaceVariant,
                                            shape = RoundedCornerShape(6.dp)
                                        ) {
                                            Text(
                                                text = if (battle.index == 1) "上半" else "下半",
                                                style = MaterialTheme.typography.labelSmall,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                                            )
                                        }
                                        battle.avatars.forEach { av ->
                                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                                AsyncImage(
                                                    model = av.icon,
                                                    contentDescription = null,
                                                    modifier = Modifier
                                                        .size(40.dp)
                                                        .clip(RoundedCornerShape(8.dp)),
                                                    contentScale = ContentScale.Crop
                                                )
                                                Text(
                                                    text = "Lv.${av.level}",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AbyssMetric(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun formatDate(unixSec: Long): String {
    if (unixSec <= 0L) return "-"
    return SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date(unixSec * 1000L))
}
