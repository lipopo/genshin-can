# TeyvatCompanion 分层具身智能体决策架构 (`AGENT_ARCHITECTURE`)

## 1. 总体分层架构

TeyvatCompanion 将原单层循环的 Jev V8.0-RL 导航脚本升级为模块化解耦、可独立单测与离线仿真的**混合分层决策系统（Hybrid Hierarchical Embodied Agent）**，借鉴了 Lumine / Lumine 2（端到端实时动作与高层规划解耦）、HiSTEVE（分层技能控制）、Voyager（技能库与失败反思）、GameWorld / VideoGameBench（离线评测基准）的核心工程范式，并针对 Android 端算力与低延迟约束进行了轻量化落地。

```mermaid
flowchart TD
    User["自然语言 / 结构化目标"] --> Macro["MacroPlanner 宏观规划<br/>GoalManager · TaskGraph · PriorityScheduler · CapabilityValidator"]
    Macro --> WS["WorldStateStore 世界状态中枢<br/>不可变快照 + StateFlow + 置信度/TTL"]
    Perc["Perception 感知层<br/>64D FeatureExtractor · Tiny-CNN v4 · ScreenClassifier · MinimapLocalizer"] --> WS
    Mem["MemorySystem 三层记忆<br/>Working · Episodic · LongTerm + FailureReflection"] <--> WS
    WS --> Skill["SkillManager 中观技能调度<br/>11 个可组合技能 · 风险抢占 · 暂停恢复栈"]
    Skill --> Micro["UnifiedNavigationCore 微观策略<br/>Jev V8.0-RL (64D) · Pure Pursuit · PD阻尼 · ActionArbiter"]
    Micro --> Gate["ActionGate 安全闸门<br/>ControlLease · 前台 · 过期观测 · 置信度 · UNKNOWN拦截"]
    Gate --> Exec["执行器 (Offline Mock / UHID Virtual Gamepad)"]
    Exec --> Verifier["OutcomeVerifier 结果验证<br/>7阶段目标核验 · 幂等去重 · 延迟回执"]
    Verifier --> WS
    Verifier --> RL["JevRlReplayLogger 经验学习<br/>严格 (s_t, a_t, r_t, s_{t+1}, term, trunc)"]
    Eval["EvaluationLab 离线测试空间<br/>Synthetic · Replay · Mock · A/B Benchmark · Profiler"] -.离线闭环验证.-> Macro
```

## 2. 核心包与模块映射

| 架构层级 | 源码路径 | 核心职责 |
|---|---|---|
| 统一契约与控制权 | `core/agent/AgentContracts.kt` | `MissionOutcome`(9态)、`ObservedValue<T>`、`ControlLeaseManager`、`AgentControlHub`、`UnifiedEventBus` |
| 安全边界 | `core/agent/ActionGate.kt` | 租约校验、前台校验、观测过期拦截、低置信度拦截、`UNKNOWN` UI 拒动、资源消耗授权 |
| 世界状态 | `core/agent/WorldState.kt` | `PlayerState`、`SpatialState`、`EnvironmentState`、`MissionState`、`ResourceState`、`MemorySummaryState`、`WorldStateStore` |
| 三层记忆与反思 | `core/agent/MemorySystem.kt` | `WorkingMemory`、`EpisodicMemory`、`LongTermMemoryStore`、`FailureReflection`（10类根因诊断） |
| 结果证据核验 | `core/agent/OutcomeVerifier.kt` | 7阶段目标获取管线、相邻同源节点区分、空点/干扰物排除、回执幂等去重与延迟等待 |
| 统一导航核心 | `core/agent/UnifiedNavigationCore.kt` | 统一 `AgentWorkflowBrain` / `GuidedJevNavigator` / `runAutonomousJevTraversal` 决策仲裁与 6 种 A/B 策略变体 |
| 中观技能系统 | `core/agent/SkillSystem.kt` | `AgentSkill` 15 项生命周期契约、11 个具象技能、`SkillManager` 抢占与暂停栈恢复 |
| 宏观任务规划 | `core/agent/MacroPlanner.kt` | `GoalManager`、`TaskGraph` DAG、`ResourceManager`、`PriorityScheduler`、`MissionPlanner`、`CapabilityValidator`、`ReplanningManager` |
| 离线评测实验室 | `core/agent/EvaluationLab.kt` + `AgentLabController.kt` | Synthetic 2.5D 仿真、Replay 轨迹审计、Mock 执行器、真实纳秒 `PerformanceProfiler`、6 策略 A/B 基准 |
| 可视化实验台 | `ui/agent/AgentLabDialog.kt` | Jetpack Compose 19 项实时遥测面板、2D 路径/轨迹画布、异常注入与单步调试 |
| 离线训练工程 | `ml/` | 独立 Python / PyTorch 离线清洗校验、奖励复算、Python↔Kotlin 数值一致性校验、Jev V9 时序训练与 Tiny-CNN V5 训练 |

## 3. P0 缺陷修复总览

1. **三套导航循环收敛**：`AgentWorkflowBrain`、`GuidedJevNavigator` 与 `ShizukuAutomationRepository.runAutonomousJevTraversal` 统一接入 `AgentControlHub.leaseManager`（全局排他控制权）与 `UnifiedNavigationCore`（统一仲裁）。
2. **RL 奖励时间归因修复**：`JevRlReplayLogger.computeTransitionReward` 严格基于 `(s_t, a_t, s_{t+1})` 计算，杜绝未来动作 `a_{t+1}` 污染历史奖励，补齐 `finishEpisode` 终态写入与跨会话拼接防护。
3. **严格 9 态任务终止**：彻底废弃“步数耗尽或靠近坐标即成功”，仅凭 `OutcomeVerifier` 实证增量判定 `SUCCESS`。
4. **全局低血量生存优先级**：`WorkflowBrainRouter` 在所有任务模式下（含 `SWITCH_TO_GAMEPAD` 等）将“战斗中 HP < 30%”置为最高生存优先级 `SURVIVAL_EVADE`，彻底压过 `COLLECT_LOOT`；战斗结束拾取严格受 `autoLootEnabled` 开关约束。
5. **到达区域与目标完成解耦**：建立 `REACH_REGION -> SEARCH_TARGET -> IDENTIFY_TARGET -> APPROACH_TARGET -> INTERACT -> VERIFY_RESULT -> COMPLETE` 7 阶段管线。
6. **地图坐标与网格统一**：`TeyvatNavigationPlanner`、`GuidedJevNavigator` 与 `TeyvatTerrainCostGrid` 统一采用 `floor(x / cellSize)`，保持 `NavPoint(mapId, layer, z)` 不丢失，明确 `allowTeleport=false` 跨子图不可行标记与 A* 直线兜底低置信度标识。
7. **感知异常与安全门禁**：`UiInteractionSpecialist` 对 `UNKNOWN` 停止盲按 `BTN_B`；采帧失败立即 `gamepadReset()`；所有动作强制经过 `ActionGate`。
