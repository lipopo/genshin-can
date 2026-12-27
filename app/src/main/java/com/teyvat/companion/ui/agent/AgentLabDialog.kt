package com.teyvat.companion.ui.agent

import androidx.compose.foundation.Canvas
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
import androidx.compose.material.icons.automirrored.filled.CompareArrows
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.teyvat.companion.core.agent.AgentLabController
import com.teyvat.companion.core.agent.AgentLabUiState
import com.teyvat.companion.core.agent.EvaluationReport
import com.teyvat.companion.core.agent.LabEnvironmentMode
import com.teyvat.companion.core.agent.LabScenarioPreset
import com.teyvat.companion.core.agent.MissionOutcome
import com.teyvat.companion.core.agent.NavigationPolicyVariant
import com.teyvat.companion.core.shizuku.JevTraversalPolicy
import com.teyvat.companion.core.shizuku.NavPoint
import com.teyvat.companion.core.shizuku.TeyvatNavigationPlanner
import com.teyvat.companion.ui.theme.CelestialGold
import com.teyvat.companion.ui.theme.LuckyGreen
import com.teyvat.companion.ui.theme.UnluckyRed
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Interactive Offline Agent Decision Laboratory (`智能体决策实验室`, Section X).
 * Displays 100% live model inference, WorldState, ActionGate, OutcomeVerifier, Memory,
 * 2D spatial map trajectory, latency profiling, offline replay auditing, and 6-variant A/B benchmarks.
 */
@Composable
fun AgentLabDialog(
    policyProvider: () -> JevTraversalPolicy,
    navPlannerProvider: () -> TeyvatNavigationPlanner? = { null },
    onDismiss: () -> Unit
) {
    val controller = remember { AgentLabController(policyProvider, navPlannerProvider) }
    val state by controller.uiState.collectAsState()
    val clipboard = LocalClipboardManager.current

    DisposableEffect(Unit) {
        onDispose { controller.pause() }
    }

    Dialog(
        onDismissRequest = {
            controller.pause()
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 3.dp) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Default.Science, contentDescription = null, tint = CelestialGold)
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = "智能体决策实验室 (Offline Lab)",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = "纯离线仿真/回放/Mock评测 · 模型 ${state.policyVersionLabel} · 零实机账号操作",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        IconButton(onClick = {
                            controller.pause()
                            onDismiss()
                        }) {
                            Icon(Icons.Default.Close, contentDescription = "关闭")
                        }
                    }
                }
            }
        ) { innerPadding ->
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentPadding = PaddingValues(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // 1. Controls, Mode, Scenario, Variant, Seed, Anomaly Injection
                item {
                    LabControlDeckCard(
                        state = state,
                        onSelectMode = { controller.selectMode(it) },
                        onSelectScenario = { controller.selectScenario(it) },
                        onSelectVariant = { controller.selectVariant(it) },
                        onChangeSeed = { controller.setSeed(it) },
                        onStep = { controller.stepOnce() },
                        onTogglePlay = { if (state.isPlaying) controller.pause() else controller.play() },
                        onRunFull = { controller.runFullEpisodeNow() },
                        onReset = { controller.reset() },
                        onRunAb = { controller.runAbBenchmark() },
                        onRunReplay = { controller.runSelfReplayAudit() },
                        onExport = {
                            val json = controller.exportReportJson()
                            clipboard.setText(AnnotatedString(json))
                        },
                        onToggleAnomaly = { updater -> controller.updateAnomalies(updater) }
                    )
                }

                // 2. Macro Goal, Subtask, Active Skill, Decision Layer, WorldState & Confidence
                item {
                    LabMissionAndWorldCard(state)
                }

                // 2.5 Live MacroPlanner TaskGraph DAG Status
                if (state.macroDagNodes.isNotEmpty()) {
                    item {
                        LabCard(title = "宏观任务图 DAG 实时推进状态 (${state.macroDagNodes.count { it.status == com.teyvat.companion.core.agent.MacroTaskStatus.COMPLETED }}/${state.macroDagNodes.size})") {
                            state.macroDagNodes.forEach { node ->
                                val badge = when (node.status) {
                                    com.teyvat.companion.core.agent.MacroTaskStatus.COMPLETED -> "✓ 已完成"
                                    com.teyvat.companion.core.agent.MacroTaskStatus.RUNNING -> "▶ 执行中"
                                    com.teyvat.companion.core.agent.MacroTaskStatus.FAILED -> "✕ 失败"
                                    com.teyvat.companion.core.agent.MacroTaskStatus.SKIPPED -> "↷ 已重规划跳过"
                                    com.teyvat.companion.core.agent.MacroTaskStatus.BLOCKED -> "⊘ 阻塞"
                                    else -> "○ 待就绪"
                                }
                                val col = when (node.status) {
                                    com.teyvat.companion.core.agent.MacroTaskStatus.COMPLETED -> LuckyGreen
                                    com.teyvat.companion.core.agent.MacroTaskStatus.RUNNING -> CelestialGold
                                    com.teyvat.companion.core.agent.MacroTaskStatus.FAILED,
                                    com.teyvat.companion.core.agent.MacroTaskStatus.BLOCKED -> UnluckyRed
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                }
                                Text(
                                    text = "$badge · ${node.title}" + if (node.evidenceNote.isNotBlank()) " [${node.evidenceNote}]" else "",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = col
                                )
                            }
                        }
                    }
                }

                // 3. 2D Spatial Map: Planned Path, Live Trajectory, Obstacles, Target & Distractor Nodes
                item {
                    LabSpatialMapCard(state)
                }

                // 4. Visual Prediction + Raw Jev V8 Output vs Arbitrated/Gated Action + Reward Breakdown
                item {
                    LabPolicyAndRewardCard(state)
                }

                // 5. Verification Evidence, Failure Reflection, Memory & Pause Stack
                item {
                    LabEvidenceAndMemoryCard(state)
                }

                // 6. Real Latency Profiler (P50 / P95 / P99 / Hz / Heap MB)
                item {
                    LabPerformanceCard(state)
                }

                // 7. A/B 6-Variant Objective Comparison Table
                if (state.abComparison.isNotEmpty()) {
                    item {
                        LabAbComparisonCard(state.abComparison)
                    }
                }

                // 8. Offline Replay Audit Card
                state.replayAudit?.let { audit ->
                    item {
                        LabCard(title = "离线轨迹回放审计 (Replay Environment)") {
                            Text(
                                text = "来源: ${audit.sourceLabel} | 校验: ${if (audit.validation.isValid) "通过 ✓" else "存在异常"} | 有效帧: ${audit.evaluatedFrames}",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = String.format(
                                    Locale.US,
                                    "模式一致率: %.1f%% | Rx MAE: %.3f | Ly MAE: %.3f | 平均V(s): %.2f | 推理P50: %.1fµs",
                                    audit.modeAgreementRate * 100f, audit.rxMae, audit.lyMae,
                                    audit.meanStateValue, audit.inferenceP50Us
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "注意：${audit.counterfactualNotice}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                // 9. Exported JSON Preview
                if (state.exportedJson.isNotBlank()) {
                    item {
                        LabCard(title = "已导出评测报告 JSON（已复制到剪贴板）") {
                            Text(
                                text = state.exportedJson.take(900),
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }

                // 10. Real-Time Decision Timeline
                item {
                    Text(
                        text = "决策时间线（最新 ${state.recentTraces.size} 步）",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                }
                items(state.recentTraces, key = { it.step }) { t ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "#${t.step} · ${t.activeSkill.zhLabel} · ${t.targetStage.zhLabel}",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = String.format(Locale.US, "R=%+.2f (∑%.1f) · %dµs", t.stepReward, t.cumulativeReward, t.endToEndUs),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = if (t.stepReward >= 0f) LuckyGreen else UnluckyRed
                                )
                            }
                            Text(
                                text = "${t.decisionLayer} | (${t.position.x.roundToInt()},${t.position.y.roundToInt()}) conf=${String.format(Locale.US, "%.2f", t.positionConfidence)} | " +
                                    "exec(rx=${String.format(Locale.US, "%+.2f", t.executedAction.rx)},ly=${String.format(Locale.US, "%+.2f", t.executedAction.ly)},mask=${t.executedAction.buttonsMask})" +
                                    if (!t.gateAllowed) " [拦截:${t.gateRejectionReason}]" else "",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace
                            )
                            if (t.evidenceNote.isNotBlank()) {
                                Text(
                                    text = t.evidenceNote,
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

@Composable
private fun LabControlDeckCard(
    state: AgentLabUiState,
    onSelectMode: (LabEnvironmentMode) -> Unit,
    onSelectScenario: (LabScenarioPreset) -> Unit,
    onSelectVariant: (NavigationPolicyVariant) -> Unit,
    onChangeSeed: (Long) -> Unit,
    onStep: () -> Unit,
    onTogglePlay: () -> Unit,
    onRunFull: () -> Unit,
    onReset: () -> Unit,
    onRunAb: () -> Unit,
    onRunReplay: () -> Unit,
    onExport: () -> Unit,
    onToggleAnomaly: ((com.teyvat.companion.core.agent.AnomalyInjectionConfig) -> com.teyvat.companion.core.agent.AnomalyInjectionConfig) -> Unit
) {
    LabCard(title = "实验控制面板 · 场景 / 模型 / 种子 / 异常注入") {
        // Environment Mode
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            LabEnvironmentMode.entries.forEach { m ->
                FilterChip(
                    selected = state.mode == m,
                    onClick = { onSelectMode(m) },
                    label = { Text(m.zhLabel, style = MaterialTheme.typography.labelSmall) }
                )
            }
        }
        Spacer(Modifier.height(6.dp))

        // Scenario selector
        Text("测试场景：", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            LabScenarioPreset.entries.forEach { p ->
                FilterChip(
                    selected = state.preset == p,
                    onClick = { onSelectScenario(p) },
                    label = { Text(p.titleZh, style = MaterialTheme.typography.labelSmall) }
                )
            }
        }
        Spacer(Modifier.height(6.dp))

        // Policy Variant selector
        Text("决策策略/模型版本：", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            NavigationPolicyVariant.entries.forEach { v ->
                FilterChip(
                    selected = state.variant == v,
                    onClick = { onSelectVariant(v) },
                    label = { Text(v.labelZh, style = MaterialTheme.typography.labelSmall) }
                )
            }
        }
        Spacer(Modifier.height(6.dp))

        // Seed & Anomaly Injection switches
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Seed=${state.seed}", style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace)
            listOf(42L, 77L, 101L, 2026L).forEach { s ->
                FilterChip(
                    selected = state.seed == s,
                    onClick = { onChangeSeed(s) },
                    label = { Text("#$s", style = MaterialTheme.typography.labelSmall) }
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Text("异常注入开关：", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val a = state.anomalies
            FilterChip(selected = a.adjacentTargetPair, onClick = { onToggleAnomaly { it.copy(adjacentTargetPair = !it.adjacentTargetPair) } }, label = { Text("相邻双目标") })
            FilterChip(selected = a.depletedEmptyNode, onClick = { onToggleAnomaly { it.copy(depletedEmptyNode = !it.depletedEmptyNode) } }, label = { Text("空采集点") })
            FilterChip(selected = a.nonTargetDistractor, onClick = { onToggleAnomaly { it.copy(nonTargetDistractor = !it.nonTargetDistractor) } }, label = { Text("非目标干扰") })
            FilterChip(selected = a.combatInterruption, onClick = { onToggleAnomaly { it.copy(combatInterruption = !it.combatInterruption) } }, label = { Text("战斗中断") })
            FilterChip(selected = a.navigationObstacle, onClick = { onToggleAnomaly { it.copy(navigationObstacle = !it.navigationObstacle) } }, label = { Text("导航受阻") })
            FilterChip(selected = a.delayedReceipt, onClick = { onToggleAnomaly { it.copy(delayedReceipt = !it.delayedReceipt) } }, label = { Text("回执延迟") })
            FilterChip(selected = a.duplicateReceipt, onClick = { onToggleAnomaly { it.copy(duplicateReceipt = !it.duplicateReceipt) } }, label = { Text("重复回执") })
            FilterChip(selected = a.localizationLoss, onClick = { onToggleAnomaly { it.copy(localizationLoss = !it.localizationLoss) } }, label = { Text("定位丢失") })
            FilterChip(selected = a.unknownUiPopup, onClick = { onToggleAnomaly { it.copy(unknownUiPopup = !it.unknownUiPopup) } }, label = { Text("未知弹窗") })
            FilterChip(selected = a.captureFailure, onClick = { onToggleAnomaly { it.copy(captureFailure = !it.captureFailure) } }, label = { Text("采帧失败") })
        }

        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(onClick = onStep, modifier = Modifier.weight(1f)) {
                Icon(Icons.Default.SkipNext, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("单步")
            }
            Button(onClick = onTogglePlay, modifier = Modifier.weight(1f)) {
                Icon(if (state.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(if (state.isPlaying) "暂停" else "运行")
            }
            OutlinedButton(onClick = onRunFull, modifier = Modifier.weight(1f)) {
                Icon(Icons.Default.FastForward, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("整局")
            }
            OutlinedButton(onClick = onReset) {
                Icon(Icons.Default.RestartAlt, contentDescription = "重置", modifier = Modifier.size(16.dp))
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(onClick = onRunAb, modifier = Modifier.weight(1f)) {
                Icon(Icons.AutoMirrored.Filled.CompareArrows, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("6模型A/B对比", style = MaterialTheme.typography.labelSmall)
            }
            OutlinedButton(onClick = onRunReplay, modifier = Modifier.weight(1f)) {
                Icon(Icons.Default.History, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("回放审计", style = MaterialTheme.typography.labelSmall)
            }
            OutlinedButton(onClick = onExport) {
                Icon(Icons.Default.Share, contentDescription = "导出", modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("导出", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun LabMissionAndWorldCard(state: AgentLabUiState) {
    val w = state.worldState
    val t = state.latestTrace
    val outcomeColor = when (state.outcome) {
        MissionOutcome.SUCCESS -> LuckyGreen
        MissionOutcome.RUNNING -> CelestialGold
        else -> UnluckyRed
    }
    LabCard(title = "1-7. 总体目标 · 决策层级 · 世界状态与置信度") {
        Text("总体目标：${w.mission.longTermGoal}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("当前子任务：${w.mission.currentSubTask}", style = MaterialTheme.typography.bodySmall)
            Text(state.outcome.zhLabel, style = MaterialTheme.typography.labelMedium, color = outcomeColor, fontWeight = FontWeight.Bold)
        }
        Text(
            text = "活跃技能：${t?.activeSkill?.zhLabel ?: "待启动"} | 决策层级：${t?.decisionLayer ?: "初始化"}",
            style = MaterialTheme.typography.bodySmall
        )
        Text(
            text = String.format(
                Locale.US,
                "环境：%s | HP=%.0f%% | 体力=%.0f%% | 位置=(%.1f, %.1f) 置信度=%.2f (%s)",
                w.environment.screenState.value.labelZh,
                w.player.hpRatio.value * 100f,
                w.player.staminaRatio.value * 100f,
                w.spatial.position.value.x,
                w.spatial.position.value.y,
                w.spatial.position.confidence,
                w.spatial.position.status.name
            ),
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace
        )
        if (t != null) {
            Text(
                text = String.format(
                    Locale.US,
                    "目标坐标=(%.1f, %.1f) | 距目标=%.1fu | 剩余步数预算=%d | 活跃异常=%s",
                    t.targetPos.x, t.targetPos.y, t.position.distanceTo(t.targetPos),
                    w.mission.remainingStepsBudget,
                    if (t.activeAnomalies.isEmpty()) "无" else t.activeAnomalies.joinToString(" / ")
                ),
                style = MaterialTheme.typography.labelSmall,
                color = if (t.activeAnomalies.isNotEmpty()) UnluckyRed else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun LabSpatialMapCard(state: AgentLabUiState) {
    LabCard(title = "8. 规划路径与实际轨迹（2D 空间俯视图）") {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(190.dp)
                .background(Color(0xFF101824), RoundedCornerShape(10.dp))
                .padding(8.dp)
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val allPts = buildList {
                    addAll(state.trajectory)
                    addAll(state.plannedWaypoints)
                    state.nodes.forEach { add(it.position) }
                    state.obstacles.forEach { add(it.center) }
                }
                if (allPts.isEmpty()) return@Canvas

                val minX = (allPts.minOf { it.x } - 12f)
                val maxX = (allPts.maxOf { it.x } + 12f)
                val minY = (allPts.minOf { it.y } - 12f)
                val maxY = (allPts.maxOf { it.y } + 12f)
                val spanX = max(10f, maxX - minX)
                val spanY = max(10f, maxY - minY)

                fun mapPt(p: NavPoint): Offset = Offset(
                    x = ((p.x - minX) / spanX) * size.width,
                    y = ((p.y - minY) / spanY) * size.height
                )

                val scalePx = min(size.width / spanX, size.height / spanY)

                // Draw obstacles (gray/red = wall, blue = water)
                for (obs in state.obstacles) {
                    drawCircle(
                        color = if (obs.isWater) Color(0x663B82F6) else Color(0x88EF4444),
                        radius = max(8f, obs.radius * scalePx),
                        center = mapPt(obs.center)
                    )
                }

                // Draw planned path (dashed amber)
                if (state.plannedWaypoints.isNotEmpty() && state.trajectory.isNotEmpty()) {
                    val pathPts = listOf(state.trajectory.last()) + state.plannedWaypoints
                    for (i in 0 until pathPts.lastIndex) {
                        drawLine(
                            color = Color(0xFFFBBF24),
                            start = mapPt(pathPts[i]),
                            end = mapPt(pathPts[i + 1]),
                            strokeWidth = 3f,
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f)
                        )
                    }
                }

                // Draw actual trajectory (solid emerald)
                for (i in 0 until state.trajectory.lastIndex) {
                    drawLine(
                        color = Color(0xFF34D399),
                        start = mapPt(state.trajectory[i]),
                        end = mapPt(state.trajectory[i + 1]),
                        strokeWidth = 3.5f
                    )
                }

                // Draw world nodes (green = valid target, gray = empty/harvested, purple = distractor)
                for (n in state.nodes) {
                    val col = when {
                        n.harvested -> Color(0xFF6B7280)
                        n.depleted -> Color(0xFF9CA3AF)
                        n.category == "DISTRACTOR" -> Color(0xFFC084FC)
                        else -> Color(0xFF22C55E)
                    }
                    val c = mapPt(n.position)
                    drawCircle(color = col, radius = 8f, center = c)
                    drawCircle(color = Color.White, radius = 8f, center = c, style = Stroke(width = 1.5f))
                }

                // Draw current agent position
                state.trajectory.lastOrNull()?.let { cur ->
                    val c = mapPt(cur)
                    drawCircle(color = Color(0xFF38BDF8), radius = 9f, center = c)
                    drawCircle(color = Color.White, radius = 9f, center = c, style = Stroke(width = 2.5f))
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = "图例：蓝点=当前位置 · 绿实线=实际轨迹 · 黄虚线=规划路径 · 红圈=障碍墙 · 蓝圈=水域 · 绿点=有效目标 · 灰点=空点/已采 · 紫点=非目标干扰物",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun LabPolicyAndRewardCard(state: AgentLabUiState) {
    val t = state.latestTrace
    LabCard(title = "9-12. 视觉预测 · Jev原始输出 vs 规则修正动作 · 奖励拆分") {
        if (t == null) {
            Text("点击「单步」或「运行」启动实时推理与模拟闭环。", style = MaterialTheme.typography.bodySmall)
        } else {
            Text(
                text = String.format(
                    Locale.US,
                    "视觉模型(12D): deadWall=%.2f | walkable=%.2f | open(L/C/R)=%.2f/%.2f/%.2f | water=%.2f",
                    t.visualPred.deadWallRisk, t.visualPred.groundWalkable,
                    t.visualPred.leftOpenness, t.visualPred.centerOpenness, t.visualPred.rightOpenness,
                    t.visualPred.waterAheadRisk
                ),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace
            )
            Text(
                text = String.format(
                    Locale.US,
                    "Jev原始输出: [%s] rx=%+.2f ly=%+.2f mask=%d conf=%.2f V(s)=%.2f",
                    t.rawProposal.modeLabel, t.rawProposal.rx, t.rawProposal.ly, t.rawProposal.buttonsMask,
                    t.rawProposal.confidence, t.rawPolicyDecision?.stateValue ?: 0f
                ),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace
            )
            Text(
                text = String.format(
                    Locale.US,
                    "仲裁/闸门动作: [%s] rx=%+.2f ly=%+.2f mask=%d | 规则覆盖=%s | Gate=%s",
                    t.executedAction.modeLabel, t.executedAction.rx, t.executedAction.ly, t.executedAction.buttonsMask,
                    if (t.overriddenByRules) "是" else "否",
                    if (t.gateAllowed) "放行✓" else "拦截(${t.gateRejectionReason})"
                ),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = if (t.gateAllowed) MaterialTheme.colorScheme.onSurface else UnluckyRed
            )
            val rb = t.rewardBreakdown
            Text(
                text = String.format(
                    Locale.US,
                    "当前奖励=%+.2f | 累计回报=%.2f (推进%+.2f 地形%+.2f 生存%+.2f 危险%+.2f 抖动%+.2f 环路%+.2f)",
                    t.stepReward, t.cumulativeReward,
                    rb.progressReward, rb.terrainReward, rb.survivalReward,
                    rb.hazardPenalty, rb.smoothnessPenalty, rb.loopPenalty
                ),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = if (t.stepReward >= 0f) LuckyGreen else UnluckyRed
            )
        }
    }
}

@Composable
private fun LabEvidenceAndMemoryCard(state: AgentLabUiState) {
    val t = state.latestTrace
    LabCard(title = "13-15. 任务完成证据 · 失败反思 · 记忆与暂停栈") {
        Text(
            text = "已核验目标增量：${state.worldState.mission.verifiedCount} / ${state.worldState.mission.requiredCount} | 暂停栈深度：${state.pauseStack.size}",
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold
        )
        if (t?.latestFailure != null) {
            Text(
                text = "最近失败诊断：${t.latestFailure}",
                style = MaterialTheme.typography.labelSmall,
                color = UnluckyRed
            )
        }
        if (state.pauseStack.isNotEmpty()) {
            Text(
                text = "暂停栈：${state.pauseStack.joinToString(" → ") { "${it.skillId}(${it.savedStage.zhLabel})" }}",
                style = MaterialTheme.typography.labelSmall,
                color = CelestialGold
            )
        }
        if (state.evidenceLog.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text("验证证据链：", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
            state.evidenceLog.takeLast(6).forEach { ev ->
                Text("• $ev", style = MaterialTheme.typography.labelSmall, color = LuckyGreen)
            }
        }
        if (state.memorySummary.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text("工作记忆（最近轨迹）：", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
            state.memorySummary.takeLast(4).forEach { m ->
                Text("  $m", style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
            }
        }
    }
}

@Composable
private fun LabPerformanceCard(state: AgentLabUiState) {
    val perf = state.liveReport?.performance
    LabCard(title = "16. 真实性能分析（P50 / P95 / P99 · 内存 · 决策频率）") {
        if (perf == null || perf.totalMeasuredSteps == 0) {
            Text("运行至少 1 步后显示真实纳秒级耗时统计。", style = MaterialTheme.typography.bodySmall)
        } else {
            Text(
                text = String.format(
                    Locale.US,
                    "端到端决策频率: %.1f Hz | JVM 堆内存: %.1f / %.0f MB | 样本数: %d 步",
                    perf.effectiveDecisionHz, perf.heapUsedMb, perf.heapMaxMb, perf.totalMeasuredSteps
                ),
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(4.dp))
            perf.stages.values.forEach { st ->
                Text(
                    text = String.format(
                        Locale.US,
                        "%-12s P50=%6.1fµs | P95=%6.1fµs | P99=%6.1fµs | Mean=%6.1fµs",
                        st.stageName, st.p50Us, st.p95Us, st.p99Us, st.meanUs
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
    }
}

@Composable
private fun LabAbComparisonCard(reports: List<EvaluationReport>) {
    LabCard(title = "18. 新旧模型与消融对照（同场景/同种子/同预算）") {
        reports.forEachIndexed { idx, r ->
            if (idx > 0) HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(r.variant.labelZh, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                Text(
                    text = "${r.outcome.zhLabel} (${r.verifiedCount}/${r.requiredCount})",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (r.missionCompleted) LuckyGreen else UnluckyRed
                )
            }
            Text(
                text = String.format(
                    Locale.US,
                    "步数=%d | 回报=%.1f | 碰撞率=%.1f%% | 抖动=%.3f | 覆盖率=%.0f%% | 虚假完成=%d | E2E P50=%.0fµs",
                    r.stepsExecuted, r.episodeReturn, r.collisionRate * 100f,
                    r.steeringJitterMean, r.policyOverrideRate * 100f, r.falseCompletions,
                    r.performance.stages["EndToEnd"]?.p50Us ?: 0.0
                ),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}

@Composable
private fun LabCard(
    title: String,
    content: @Composable () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f))
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            content()
        }
    }
}
