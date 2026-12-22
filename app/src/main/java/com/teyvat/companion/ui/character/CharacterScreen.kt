package com.teyvat.companion.ui.character

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.teyvat.companion.core.storage.MetadataStore
import com.teyvat.companion.data.api.ArtifactSnapshot
import com.teyvat.companion.data.api.StatEntry
import com.teyvat.companion.data.api.WeaponSnapshot
import com.teyvat.companion.data.db.CharacterEntity
import com.teyvat.companion.domain.ArtifactScorer
import com.teyvat.companion.ui.MainViewModel
import com.teyvat.companion.ui.model3d.Model3DLibraryDialog
import com.teyvat.companion.ui.model3d.Model3DViewerDialog
import com.teyvat.companion.ui.theme.FiveStarGold
import com.teyvat.companion.ui.theme.FourStarPurple
import com.teyvat.companion.ui.theme.elementColor
import com.teyvat.companion.ui.theme.gradeColor
import kotlinx.serialization.json.Json
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CharacterScreen(vm: MainViewModel) {
    val activeAccount by vm.activeAccount.collectAsState()
    val characters by vm.characters.collectAsState()
    val boundModels3D by vm.boundModels3D.collectAsState()
    val isBusy by vm.isBusy.collectAsState()
    val json = vm.container.json

    var selected by remember { mutableStateOf<CharacterEntity?>(null) }
    var viewing3DChar by remember { mutableStateOf<CharacterEntity?>(null) }
    var showModelLibrary by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Text(
                text = "角色与武器 (${characters.size})",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = activeAccount?.let { "${it.nickname} · UID ${it.uid}" } ?: "未绑定账号",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { vm.refreshEnkaShowcase() },
                    enabled = !isBusy,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("刷新展柜")
                }
                OutlinedButton(
                    onClick = { vm.syncMiyousheCharacters() },
                    enabled = !isBusy,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("同步全角色")
                }
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = { showModelLibrary = true },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.ViewInAr, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    if (boundModels3D.isEmpty()) "3D 模型库与获取指南"
                    else "3D 模型库 (已绑定 ${boundModels3D.size} 个角色)"
                )
            }
        }

        if (characters.isEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                ) {
                    Text(
                        text = "暂无角色数据。\n• 仅填 UID：点击「刷新展柜」拉取游戏内展柜角色面板与圣遗物。\n• 米游社登录：点击「同步全角色」拉取账号全部角色与当前武器。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        } else {
            items(characters, key = { "${it.uid}_${it.avatarId}" }) { ch ->
                CharacterRowCard(
                    character = ch,
                    has3DModel = boundModels3D.containsKey(ch.avatarId),
                    onClick = { selected = ch }
                )
            }
        }
    }

    selected?.let { ch ->
        ModalBottomSheet(onDismissRequest = { selected = null }) {
            CharacterDetailContent(
                ch = ch,
                json = json,
                has3DModel = boundModels3D.containsKey(ch.avatarId),
                onOpen3D = {
                    selected = null
                    viewing3DChar = ch
                }
            )
        }
    }

    viewing3DChar?.let { ch ->
        Model3DViewerDialog(
            initialCharacter = ch,
            vm = vm,
            onDismiss = { viewing3DChar = null }
        )
    }

    if (showModelLibrary) {
        Model3DLibraryDialog(
            vm = vm,
            onOpenViewer = { ch -> viewing3DChar = ch },
            onDismiss = { showModelLibrary = false }
        )
    }
}

@Composable
private fun CharacterRowCard(character: CharacterEntity, has3DModel: Boolean, onClick: () -> Unit) {
    val bgTint = if (character.rarity == 5) FiveStarGold else FourStarPurple
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(54.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(bgTint.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                if (character.iconUrl.isNotBlank()) {
                    AsyncImage(
                        model = character.iconUrl,
                        contentDescription = character.name,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop
                    )
                } else {
                    Icon(Icons.Default.Person, contentDescription = null, tint = bgTint)
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = character.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Lv.${character.level}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "${character.constellation}命",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold
                    )
                    if (character.element.isNotBlank()) {
                        Surface(
                            color = elementColor(character.element).copy(alpha = 0.14f),
                            shape = CircleShape
                        ) {
                            Text(
                                text = character.element,
                                color = elementColor(character.element),
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                            )
                        }
                    }
                }
                Text(
                    text = if (character.weaponName.isNotBlank()) {
                        "${character.weaponName} · Lv.${character.weaponLevel} · 精${character.weaponRefinement}"
                    } else "未装备武器信息",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (character.artifactGrade.isNotBlank()) {
                    Surface(
                        color = gradeColor(character.artifactGrade).copy(alpha = 0.15f),
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            text = "${character.artifactGrade} ${String.format(Locale.US, "%.0f", character.artifactScore)}",
                            color = gradeColor(character.artifactGrade),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (has3DModel) {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = "3D",
                                color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                            )
                        }
                    }
                    Text(
                        text = if (character.source == "ENKA") "展柜" else "米游社",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun CharacterDetailContent(
    ch: CharacterEntity,
    json: Json,
    has3DModel: Boolean,
    onOpen3D: () -> Unit
) {
    val weapon = remember(ch.weaponJson) {
        runCatching { json.decodeFromString<WeaponSnapshot>(ch.weaponJson) }.getOrNull()
    }
    val artifacts = remember(ch.artifactsJson) {
        runCatching { json.decodeFromString<List<ArtifactSnapshot>>(ch.artifactsJson) }.getOrDefault(emptyList())
    }
    val fightProps = remember(ch.fightPropsJson) {
        runCatching { json.decodeFromString<Map<String, Double>>(ch.fightPropsJson) }.getOrDefault(emptyMap())
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        contentPadding = PaddingValues(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = ch.name,
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text("Lv.${ch.level} · ${ch.constellation}命 · 好感${ch.fetter}", style = MaterialTheme.typography.bodyMedium)
                }
                Button(
                    onClick = onOpen3D,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Icon(Icons.Default.ViewInAr, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(if (has3DModel) "3D 模型" else "3D 检视")
                }
            }
            if (ch.artifactGrade.isNotBlank()) {
                Text(
                    text = "圣遗物综合评分：${String.format(Locale.US, "%.1f", ch.artifactScore)} (${ch.artifactGrade} · 双暴攻预设)",
                    style = MaterialTheme.typography.bodySmall,
                    color = gradeColor(ch.artifactGrade),
                    fontWeight = FontWeight.Medium
                )
            }
        }

        if (fightProps.isNotEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = if (ch.source == "ENKA") "核心战斗面板 (Enka 展柜)" else "核心战斗面板 (米游社详情)",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            PanelStat("生命上限", fightProps["2000"]?.toInt()?.toString() ?: "-")
                            PanelStat("攻击力", fightProps["2001"]?.toInt()?.toString() ?: "-")
                            PanelStat("防御力", fightProps["2002"]?.toInt()?.toString() ?: "-")
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            PanelStat("暴击率", pct(fightProps["20"]))
                            PanelStat("暴击伤害", pct(fightProps["22"]))
                            PanelStat("元素充能", pct(fightProps["23"]))
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            PanelStat("元素精通", fightProps["28"]?.toInt()?.toString() ?: "-")
                            PanelStat("治疗加成", pct(fightProps["26"]))
                            PanelStat("数据来源", "展柜快照")
                        }
                    }
                }
            }
        }

        if (weapon != null && weapon.itemId > 0) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("当前武器", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Text(
                            text = "${weapon.name} (${weapon.rarity}★) · Lv.${weapon.level} · 精炼 ${weapon.refinement}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (weapon.stats.isNotEmpty()) {
                            Text(
                                text = weapon.stats.joinToString("  |  ") { formatStat(it) },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        item {
            Text(
                text = "圣遗物 (${artifacts.size}/5)",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
        }

        items(artifacts) { art ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(
                            text = "${art.slotName} · ${art.name} +${art.level}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        if (art.substats.isNotEmpty()) {
                            val g = ArtifactScorer.gradeForPiece(art.score)
                            Text(
                                text = "$g ${String.format(Locale.US, "%.1f", art.score)}",
                                color = gradeColor(g),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    if (art.setName.isNotBlank() || art.mainPropName.isNotBlank()) {
                        Text(
                            text = listOfNotNull(
                                art.setName.takeIf { it.isNotBlank() },
                                if (art.mainPropName.isNotBlank()) {
                                    "主词条：${art.mainPropName} ${formatValue(art.mainPropId, art.mainValue)}"
                                } else null
                            ).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    if (art.substats.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))
                        Text(
                            text = art.substats.joinToString("  ·  ") { formatStat(it) },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PanelStat(label: String, value: String) {
    Column(modifier = Modifier.width(96.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
    }
}

private fun pct(value: Double?): String =
    value?.let { String.format(Locale.US, "%.1f%%", it * 100.0) } ?: "-"

private fun formatStat(s: StatEntry): String =
    "${s.name} ${if (s.isPercent) String.format(Locale.US, "%.1f%%", s.value) else String.format(Locale.US, "%.0f", s.value)}"

private fun formatValue(propId: String, value: Double): String =
    if (MetadataStore.isPercentProp(propId)) String.format(Locale.US, "%.1f%%", value)
    else String.format(Locale.US, "%.0f", value)
