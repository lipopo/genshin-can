package com.teyvat.companion.ui.simulator

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material.icons.filled.Whatshot
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.teyvat.companion.data.api.AbyssFloor
import com.teyvat.companion.data.db.AbyssRecordEntity
import com.teyvat.companion.data.db.CharacterEntity
import com.teyvat.companion.domain.CombatBuffs
import com.teyvat.companion.domain.CombatEngine
import com.teyvat.companion.domain.EnemySpec
import com.teyvat.companion.domain.ErStatus
import com.teyvat.companion.domain.ReactionType
import com.teyvat.companion.domain.ScalingStat
import com.teyvat.companion.domain.WargamePresets
import com.teyvat.companion.domain.WargameSimulator
import com.teyvat.companion.ui.MainViewModel
import com.teyvat.companion.ui.model3d.Model3DViewerDialog
import com.teyvat.companion.ui.theme.FiveStarGold
import com.teyvat.companion.ui.theme.FourStarPurple
import com.teyvat.companion.ui.theme.LuckyGreen
import com.teyvat.companion.ui.theme.UnluckyRed
import com.teyvat.companion.ui.theme.elementColor
import com.teyvat.companion.ui.theme.gradeColor
import kotlinx.serialization.json.Json
import java.util.Locale
import kotlin.math.roundToInt

private enum class LabMode(val label: String) {
    WARGAME("兵棋推演"),
    DAMAGE_OPT("伤害&词条"),
    ACCOUNT_AUDIT("数据体检")
}

@Composable
fun SimulatorScreen(vm: MainViewModel) {
    val activeAccount by vm.activeAccount.collectAsState()
    val characters by vm.characters.collectAsState()
    val abyssRecords by vm.abyssRecords.collectAsState()
    val gachaItems by vm.gachaItems.collectAsState()
    val json = vm.container.json

    var mode by remember { mutableStateOf(LabMode.WARGAME) }

    Column(modifier = Modifier.fillMaxSize()) {
        // Header + Mode Tabs
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(
                text = "战术推演实验室",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = activeAccount?.let { "${it.nickname} · 纯本地无后端离线计算引擎" }
                    ?: "纯本地无后端离线计算引擎",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LabMode.entries.forEach { m ->
                    FilterChip(
                        selected = mode == m,
                        onClick = { mode = m },
                        label = { Text(m.label) }
                    )
                }
            }
        }

        if (characters.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
                contentAlignment = Alignment.TopCenter
            ) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                    )
                ) {
                    Text(
                        text = "尚未同步角色数据。\n请先在「我的」页面点击「一键全部同步」（或在「角色」页刷新展柜/同步全角色），即可基于真实面板与圣遗物进行兵棋推演和伤害词条分析。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
            return
        }

        when (mode) {
            LabMode.WARGAME -> WargameTab(
                vm = vm,
                characters = characters,
                abyssRecords = abyssRecords,
                json = json,
                onNotify = { vm.notify(it) }
            )
            LabMode.DAMAGE_OPT -> DamageOptimizerTab(
                characters = characters,
                json = json
            )
            LabMode.ACCOUNT_AUDIT -> AccountAuditTab(
                characters = characters,
                abyssRecords = abyssRecords,
                gachaCount = gachaItems.size
            )
        }
    }
}

@Composable
private fun WargameTab(
    vm: MainViewModel,
    characters: List<CharacterEntity>,
    abyssRecords: List<AbyssRecordEntity>,
    json: Json,
    onNotify: (String) -> Unit
) {
    val sortedChars = remember(characters) {
        characters.sortedWith(
            compareByDescending<CharacterEntity> { it.level }
                .thenByDescending { it.artifactScore }
                .thenByDescending { it.rarity }
        )
    }

    var squadIds by remember(sortedChars) {
        mutableStateOf(sortedChars.take(4).map { it.avatarId })
    }
    var mainDpsIdx by remember { mutableIntStateOf(0) }
    var selectedPresetIdx by remember { mutableIntStateOf(0) }
    var pickingSlot by remember { mutableStateOf<Int?>(null) }
    var showTimeline by remember { mutableStateOf(false) }
    var showSquad3D by remember { mutableStateOf(false) }

    val squadEntities = remember(squadIds, characters) {
        val byId = characters.associateBy { it.avatarId }
        squadIds.mapNotNull { byId[it] }
    }
    val squadPanels = remember(squadEntities) {
        squadEntities.map { CombatEngine.extractPanel(it, json) }
    }
    val enemy: EnemySpec = WargamePresets.ALL[selectedPresetIdx.coerceIn(0, WargamePresets.ALL.lastIndex)]

    val report = remember(squadPanels, enemy, mainDpsIdx) {
        if (squadPanels.isEmpty()) null
        else WargameSimulator.simulate(
            squad = squadPanels,
            enemy = enemy,
            mainDpsIndex = mainDpsIdx.coerceIn(0, squadPanels.lastIndex)
        )
    }

    // Extract latest Abyss 12-3 (or highest floor) half teams for 1-tap import
    val abyssTeams = remember(abyssRecords) {
        extractLatestAbyssTeams(abyssRecords, json)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Squad Picker Card
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "出战小队 (点头像换人 · 点标签设主C)",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        if (squadEntities.isNotEmpty()) {
                            TextButton(
                                onClick = { showSquad3D = true },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Icon(Icons.Default.ViewInAr, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("3D 舞台", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        for (slot in 0 until 4) {
                            val ch = squadEntities.getOrNull(slot)
                            val isMain = slot == mainDpsIdx && ch != null
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .border(
                                        width = if (isMain) 2.dp else 1.dp,
                                        color = if (isMain) FiveStarGold else MaterialTheme.colorScheme.outlineVariant,
                                        shape = RoundedCornerShape(10.dp)
                                    )
                                    .clickable { pickingSlot = slot }
                                    .padding(vertical = 8.dp, horizontal = 4.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(44.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (ch != null) elementColor(ch.element).copy(alpha = 0.18f)
                                            else MaterialTheme.colorScheme.surfaceVariant
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (ch != null && ch.iconUrl.isNotBlank()) {
                                        AsyncImage(
                                            model = ch.iconUrl,
                                            contentDescription = ch.name,
                                            modifier = Modifier.fillMaxSize(),
                                            contentScale = ContentScale.Crop
                                        )
                                    } else {
                                        Icon(
                                            if (ch == null) Icons.Default.Add else Icons.Default.Person,
                                            contentDescription = null,
                                            modifier = Modifier.size(22.dp)
                                        )
                                    }
                                }
                                Text(
                                    text = ch?.name ?: "空位",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (ch != null) {
                                    Surface(
                                        color = if (isMain) FiveStarGold.copy(alpha = 0.2f)
                                        else MaterialTheme.colorScheme.surfaceVariant,
                                        shape = RoundedCornerShape(4.dp),
                                        modifier = Modifier.clickable { mainDpsIdx = slot }
                                    ) {
                                        Text(
                                            text = if (isMain) "★ 主C" else "设主C",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (isMain) FiveStarGold else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (abyssTeams.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            abyssTeams.forEach { (label, ids) ->
                                OutlinedButton(
                                    onClick = {
                                        val valid = ids.filter { id -> characters.any { it.avatarId == id } }
                                        if (valid.isNotEmpty()) {
                                            squadIds = valid
                                            mainDpsIdx = 0
                                            onNotify("已导入 $label (${valid.size}人)")
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Icon(Icons.Default.Whatshot, contentDescription = null, modifier = Modifier.size(14.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("导入$label", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Enemy / Chamber Preset Selector
        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("敌方棋盘与环境", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    WargamePresets.ALL.forEachIndexed { idx, preset ->
                        FilterChip(
                            selected = selectedPresetIdx == idx,
                            onClick = { selectedPresetIdx = idx },
                            label = { Text(preset.name) }
                        )
                    }
                }
                Text(
                    text = "Lv.${enemy.level} · 总血量 ${formatWan(enemy.maxHp * enemy.waves)} (${enemy.waves}波 × ${enemy.targetsPerWave}怪) · 抗性 ${(enemy.baseRes * 100).roundToInt()}% · 限时 ${enemy.timeLimitSec.toInt()}s",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (report != null) {
            // Verdict Card
            item {
                val verdictColor = when (report.starRating) {
                    3 -> LuckyGreen
                    2 -> FiveStarGold
                    else -> UnluckyRed
                }
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = if (report.cleared) "推演通关" else "超时未击杀",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = verdictColor
                                )
                                Surface(
                                    color = verdictColor.copy(alpha = 0.15f),
                                    shape = RoundedCornerShape(6.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        repeat(report.starRating.coerceAtLeast(0)) {
                                            Icon(Icons.Default.Star, contentDescription = null, tint = verdictColor, modifier = Modifier.size(13.dp))
                                        }
                                        Text(
                                            text = if (report.starRating == 3) " 满星达标" else " ${report.starRating}★",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = verdictColor,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                            Text(
                                text = report.clearTimeSec?.let { "耗时 ${String.format(Locale.US, "%.1f", it)}s" } ?: "> ${enemy.timeLimitSec.toInt()}s",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                        }

                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            SimMetric("全队 DPS", formatWan(report.teamDps) + "/s")
                            SimMetric("单轮 (${report.rotationDurationSec.toInt()}s)", formatWan(report.rotationDamage))
                            SimMetric("累计输出", formatWan(report.totalDamageDealt))
                        }

                        if (report.activeSynergies.isNotEmpty()) {
                            HorizontalDivider()
                            Text(
                                text = "生效协同：${report.activeSynergies.joinToString(" · ")}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }

            // Member Damage Share & ER Check Card
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("伤害占比 & 充能循环体检", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        report.memberBreakdown.forEach { m ->
                            val erColor = when (m.erStatus) {
                                ErStatus.OK -> LuckyGreen
                                ErStatus.TIGHT -> FiveStarGold
                                ErStatus.SHORT -> UnluckyRed
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text(m.name, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                                        Text(
                                            "${m.role.label} · ${m.activeSetTag}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Text(
                                        text = "${formatWan(m.totalDamage)} (${String.format(Locale.US, "%.1f", m.sharePercent)}%)",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                LinearProgressIndicator(
                                    progress = { (m.sharePercent / 100.0).toFloat().coerceIn(0f, 1f) },
                                    color = elementColor(m.element),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(3.dp))
                                )
                                Text(
                                    text = "充能 ${(m.currentEr * 100).roundToInt()}% / 建议 ${(m.requiredEr * 100).roundToInt()}% · ${m.erStatus.label}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = erColor
                                )
                            }
                        }
                    }
                }
            }

            // Tactical Diagnostics Card
            if (report.diagnostics.isNotEmpty()) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("兵棋战术诊断", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            report.diagnostics.forEach { tip ->
                                Text("• $tip", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }

            // Expandable Turn-by-Turn Wargame Timeline
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showTimeline = !showTimeline },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "逐秒推演战报时间轴 (${report.timeline.size} 步)",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Icon(
                                if (showTimeline) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = null
                            )
                        }
                        if (showTimeline) {
                            HorizontalDivider()
                            report.timeline.forEach { ev ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "t=${String.format(Locale.US, "%.1f", ev.timeSec)}s [W${ev.waveIndex}/${ev.totalWaves}] ${ev.actorName} · ${ev.actionLabel}",
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.Medium
                                        )
                                        val sub = buildString {
                                            if (ev.reactionLabel.isNotBlank()) append("触发 ${ev.reactionLabel} · ")
                                            append("波次剩余HP ${formatWan(ev.remainingWaveHp)}")
                                        }
                                        Text(
                                            text = sub,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Text(
                                        text = formatWan(ev.damage),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = elementColor(ev.actorElement),
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Character picker dialog
    pickingSlot?.let { slot ->
        CharacterPickerDialog(
            characters = sortedChars,
            selectedIds = squadIds.toSet(),
            onSelect = { chosen ->
                val mutable = squadIds.toMutableList()
                val existingIdx = mutable.indexOf(chosen.avatarId)
                if (existingIdx >= 0 && existingIdx != slot) {
                    // Swap positions if already in squad
                    if (slot < mutable.size) {
                        val tmp = mutable[slot]
                        mutable[slot] = chosen.avatarId
                        mutable[existingIdx] = tmp
                    }
                } else if (slot < mutable.size) {
                    mutable[slot] = chosen.avatarId
                } else {
                    mutable.add(chosen.avatarId)
                }
                squadIds = mutable
                pickingSlot = null
            },
            onDismiss = { pickingSlot = null }
        )
    }

    if (showSquad3D && squadEntities.isNotEmpty()) {
        val initial = squadEntities.getOrElse(mainDpsIdx.coerceIn(0, squadEntities.lastIndex)) { squadEntities.first() }
        Model3DViewerDialog(
            initialCharacter = initial,
            squadCharacters = squadEntities,
            vm = vm,
            onDismiss = { showSquad3D = false }
        )
    }
}

@Composable
private fun DamageOptimizerTab(
    characters: List<CharacterEntity>,
    json: Json
) {
    val sortedChars = remember(characters) {
        characters.sortedWith(
            compareByDescending<CharacterEntity> { it.artifactScore }
                .thenByDescending { it.level }
        )
    }
    var selectedCharId by remember(sortedChars) {
        mutableIntStateOf(sortedChars.first().avatarId)
    }
    val selectedChar = remember(selectedCharId, sortedChars) {
        sortedChars.firstOrNull { it.avatarId == selectedCharId } ?: sortedChars.first()
    }
    val panel = remember(selectedChar) { CombatEngine.extractPanel(selectedChar, json) }

    var scalingStat by remember(selectedChar.avatarId) {
        mutableStateOf(CombatEngine.inferScalingStat(selectedChar.name, panel))
    }
    var talentMult by remember { mutableStateOf(2.5) }
    var reaction by remember { mutableStateOf(ReactionType.NONE) }
    var resShred by remember { mutableStateOf(0.0) }
    var showPicker by remember { mutableStateOf(false) }

    val enemy = remember { EnemySpec(level = 100, baseRes = 0.10) }
    val buffs = remember(resShred) { CombatBuffs(resShred = resShred) }

    val breakdown = remember(panel, scalingStat, talentMult, reaction, buffs) {
        CombatEngine.computeHit(panel, scalingStat, talentMult, reaction, enemy, buffs)
    }
    val substatGains = remember(panel, scalingStat, talentMult, reaction, buffs) {
        CombatEngine.computeSubstatGains(panel, scalingStat, talentMult, reaction, enemy, buffs)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Character header
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showPicker = true },
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(elementColor(selectedChar.element).copy(alpha = 0.18f)),
                        contentAlignment = Alignment.Center
                    ) {
                        if (selectedChar.iconUrl.isNotBlank()) {
                            AsyncImage(
                                model = selectedChar.iconUrl,
                                contentDescription = selectedChar.name,
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Crop
                            )
                        } else {
                            Icon(Icons.Default.Person, contentDescription = null)
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${selectedChar.name} · Lv.${panel.level} (点击切换)",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "攻 ${panel.atk.roundToInt()} · 生 ${panel.hp.roundToInt()} · 暴 ${(panel.critRate * 100).roundToInt()}%/${(panel.critDmg * 100).roundToInt()}% · 精 ${panel.em.roundToInt()}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // Parameter selectors
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("缩放属性", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ScalingStat.entries.forEach { st ->
                            FilterChip(
                                selected = scalingStat == st,
                                onClick = { scalingStat = st },
                                label = { Text(st.label) }
                            )
                        }
                    }
                    Text("技能倍率 & 减抗", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(1.5 to "150%", 2.5 to "250%", 4.0 to "400%", 6.0 to "600%").forEach { (m, label) ->
                            FilterChip(
                                selected = talentMult == m,
                                onClick = { talentMult = m },
                                label = { Text(label) }
                            )
                        }
                        listOf(0.0 to "无减抗", 0.20 to "减20%抗", 0.40 to "风套-40%").forEach { (r, label) ->
                            FilterChip(
                                selected = resShred == r,
                                onClick = { resShred = r },
                                label = { Text(label) }
                            )
                        }
                    }
                    Text("元素反应", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(
                            ReactionType.NONE,
                            ReactionType.VAPORIZE_15,
                            ReactionType.VAPORIZE_20,
                            ReactionType.MELT_15,
                            ReactionType.MELT_20,
                            ReactionType.AGGRAVATE,
                            ReactionType.SPREAD,
                            ReactionType.HYPERBLOOM
                        ).forEach { rt ->
                            FilterChip(
                                selected = reaction == rt,
                                onClick = { reaction = rt },
                                label = { Text(rt.label) }
                            )
                        }
                    }
                }
            }
        }

        // Exact Damage Breakdown Card
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("精确伤害计算 (Lv.100 · 10%基础抗性)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        SimMetric("期望伤害", formatDamageInt(breakdown.expectedDamage))
                        SimMetric("暴击伤害", formatDamageInt(breakdown.critDamage))
                        SimMetric("非暴击", formatDamageInt(breakdown.nonCritDamage))
                    }
                    HorizontalDivider()
                    Text(
                        text = "乘区拆解：基础 ${formatDamageInt(breakdown.baseDamage + breakdown.additiveBonus)} × 增伤 ${fmt2(breakdown.dmgMultiplier)} × 期望双暴 ${fmt2(breakdown.expectedCritMultiplier)} × 反应 ${fmt2(breakdown.reactionMultiplier)} × 防御 ${fmt2(breakdown.defMultiplier)} × 抗性 ${fmt2(breakdown.resMultiplier)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // +1 Substat Marginal Gain Ranking
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("+1 标准五星副词条边际收益排行", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    val maxGain = substatGains.maxOfOrNull { it.gainPercent }?.coerceAtLeast(0.1) ?: 1.0
                    substatGains.forEachIndexed { idx, g ->
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "${idx + 1}. ${g.label} (${g.rollDesc})",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = if (idx == 0) FontWeight.Bold else FontWeight.Normal
                                )
                                Text(
                                    text = "+${String.format(Locale.US, "%.2f", g.gainPercent)}%",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = if (idx == 0) LuckyGreen else MaterialTheme.colorScheme.primary
                                )
                            }
                            LinearProgressIndicator(
                                progress = { (g.gainPercent / maxGain).toFloat().coerceIn(0f, 1f) },
                                color = if (idx == 0) LuckyGreen else MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(5.dp)
                                    .clip(RoundedCornerShape(3.dp))
                            )
                        }
                    }
                }
            }
        }
    }

    if (showPicker) {
        CharacterPickerDialog(
            characters = sortedChars,
            selectedIds = setOf(selectedCharId),
            onSelect = {
                selectedCharId = it.avatarId
                showPicker = false
            },
            onDismiss = { showPicker = false }
        )
    }
}

@Composable
private fun AccountAuditTab(
    characters: List<CharacterEntity>,
    abyssRecords: List<AbyssRecordEntity>,
    gachaCount: Int
) {
    val fiveStarCount = remember(characters) { characters.count { it.rarity == 5 } }
    val lv90Count = remember(characters) { characters.count { it.level >= 90 } }
    val bestAbyssStar = remember(abyssRecords) { abyssRecords.maxOfOrNull { it.totalStar } ?: 0 }
    val topArtifacts = remember(characters) {
        characters.filter { it.artifactScore > 0.0 }
            .sortedByDescending { it.artifactScore }
            .take(8)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("本地离线资产总览", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        SimMetric("总角色数", "${characters.size}")
                        SimMetric("五星角色", "$fiveStarCount")
                        SimMetric("满级(90)", "$lv90Count")
                        SimMetric("深渊最高", "${bestAbyssStar}★")
                    }
                    HorizontalDivider()
                    Text(
                        text = "本地归档：抽卡记录 $gachaCount 条 · 深渊历史 ${abyssRecords.size} 期 · 全量圣遗物本地评分已就绪",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        item {
            Text("圣遗物练度排行榜 Top ${topArtifacts.size}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
        }

        if (topArtifacts.isEmpty()) {
            item {
                Text(
                    text = "暂无圣遗物评分数据，请先在「我的」点击「一键全部同步」。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            items(topArtifacts, key = { it.avatarId }) { ch ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(
                                    (if (ch.rarity == 5) FiveStarGold else FourStarPurple).copy(alpha = 0.16f)
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            if (ch.iconUrl.isNotBlank()) {
                                AsyncImage(
                                    model = ch.iconUrl,
                                    contentDescription = ch.name,
                                    modifier = Modifier.fillMaxSize(),
                                    contentScale = ContentScale.Crop
                                )
                            } else {
                                Icon(Icons.Default.Person, contentDescription = null)
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text("${ch.name} · Lv.${ch.level} · ${ch.constellation}命", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = ch.weaponName.ifBlank { "未装备武器" },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Surface(
                            color = gradeColor(ch.artifactGrade).copy(alpha = 0.16f),
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = "${ch.artifactGrade} ${String.format(Locale.US, "%.1f", ch.artifactScore)}",
                                color = gradeColor(ch.artifactGrade),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CharacterPickerDialog(
    characters: List<CharacterEntity>,
    selectedIds: Set<Int>,
    onSelect: (CharacterEntity) -> Unit,
    onDismiss: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(characters, query) {
        val q = query.trim()
        if (q.isEmpty()) characters
        else characters.filter { it.name.contains(q, ignoreCase = true) || it.element.contains(q) }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择角色") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("搜索角色名或元素（如 火 / 水）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(filtered, key = { it.avatarId }) { ch ->
                        val isPicked = ch.avatarId in selectedIds
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(
                                    if (isPicked) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
                                    else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                                )
                                .clickable { onSelect(ch) }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(elementColor(ch.element).copy(alpha = 0.2f)),
                                contentAlignment = Alignment.Center
                            ) {
                                if (ch.iconUrl.isNotBlank()) {
                                    AsyncImage(
                                        model = ch.iconUrl,
                                        contentDescription = ch.name,
                                        modifier = Modifier.fillMaxSize(),
                                        contentScale = ContentScale.Crop
                                    )
                                } else {
                                    Icon(Icons.Default.Person, contentDescription = null, modifier = Modifier.size(18.dp))
                                }
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(ch.name, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "Lv.${ch.level} · ${ch.constellation}命 · ${ch.element}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (ch.artifactGrade.isNotBlank()) {
                                Text(
                                    text = "${ch.artifactGrade} ${ch.artifactScore.roundToInt()}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = gradeColor(ch.artifactGrade),
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
private fun SimMetric(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun extractLatestAbyssTeams(
    records: List<AbyssRecordEntity>,
    json: Json
): List<Pair<String, List<Int>>> {
    val latest = records.firstOrNull() ?: return emptyList()
    val floors = runCatching {
        json.decodeFromString<List<AbyssFloor>>(latest.floorsJson)
    }.getOrDefault(emptyList())
    val topFloor = floors.maxByOrNull { it.index } ?: return emptyList()
    val topLevel = topFloor.levels.maxByOrNull { it.index } ?: return emptyList()
    return topLevel.battles.mapNotNull { b ->
        val ids = b.avatars.map { it.id }.filter { it > 0 }
        if (ids.isEmpty()) null
        else {
            val half = if (b.index == 1) "上半" else "下半"
            "${topFloor.index}-${topLevel.index}$half" to ids
        }
    }
}

private fun formatWan(v: Double): String = when {
    v >= 10_000.0 -> String.format(Locale.US, "%.1f万", v / 10_000.0)
    else -> String.format(Locale.US, "%.0f", v)
}

private fun formatDamageInt(v: Double): String = String.format(Locale.US, "%,d", v.roundToInt())

private fun fmt2(v: Double): String = String.format(Locale.US, "%.2f", v)
