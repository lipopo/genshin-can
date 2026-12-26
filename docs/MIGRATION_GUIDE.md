# 架构升级迁移与兼容性指南 (`MIGRATION_GUIDE`)

## 1. 向后兼容原则

本次升级严格遵守“不破坏已有功能、不删除成熟模块、保留原始模型权重与用户数据”原则：

- **保留的模型资产**：`app/src/main/assets/models/jev_traversal_policy.json`（Jev V8.0-RL）与 `jev_visual_traversability_cnn.json`（Tiny-CNN v4）字节级未改动，作为默认生产基线与安全回退路径。
- **保留的应用能力**：抽卡分析、角色展柜、圣遗物评分、深渊记录、实时便笺、伤害/兵棋推演 (`CombatEngine` / `WargameSimulator`)、3D 模型与语音、Shizuku 快捷工具与悬浮球入口全部保留且兼容。
- **保留的历史测试**：原有 `ShizukuAutomationTest` 等全部测试保持通过，新增 `AgentSystemTest` 与 `AgentEvaluationLabTest`。

## 2. 已有调用方的主要变化

| 模块 | 旧行为 | 新行为（升级后） |
|---|---|---|
| `JevRlReplayLogger.recordStep` | `a_{t+1}` 泄漏影响 `r_t`；无终态写入 | 严格基于 `(s_t, a_t, s_{t+1})` 归因；支持可选 `sessionId`/`specialistId`/`overriddenByRules` 参数（带默认值兼容旧调用）；`finally` 中应调用 `finishEpisode(...) + close()` |
| `TeyvatNavigationPlanner.planRoute` | 提高阈值仍可能跨图传送；部分网格用 `roundToInt` | 新增 `allowTeleport: Boolean`（默认兼容）；`NavigationPlan` 新增 `isFeasible` / `infeasibleReason` / `isFallbackPath` / `pathConfidence`；网格索引统一为 `floor` |
| `WorkflowBrainRouter.decideRoute` | 低血量 + 战斗 + 拾取可能选 `COLLECT_LOOT` | 全局 `combatEngaged && activeHpRatio < 0.30f` 优先返回 `SURVIVAL_EVADE` |
| `UiInteractionSpecialist` | `UNKNOWN` 状态盲按 `BTN_B` | `UNKNOWN` 状态保守 `gamepadReset()` 并等待重新分类 |
| `GuidedJevNavigator` & `runAutonomousJevTraversal` | 各自维护独立仲裁与并发状态 | 统一接入 `AgentControlHub.leaseManager`（全局排他控制权）与 `UnifiedNavigationCore` |

## 3. 新增入口

- **离线智能体决策实验室**：`AccountScreen`（「决策实验室」按钮）或 `ShizukuAutomationDialog` 顶部卡片，零 Shizuku 依赖即可离线运行全套评测。
- **离线训练流水线**：位于仓库根目录 `ml/`，详见 `ml/README.md` 与 `docs/MODEL_TRAINING.md`。
