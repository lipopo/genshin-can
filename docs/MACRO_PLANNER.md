# 宏观任务规划系统 (`MACRO_PLANNER`)

源码：`app/src/main/java/com/teyvat/companion/core/agent/MacroPlanner.kt`

## 1. 模块组成

| 组件 | 职责 |
|---|---|
| `GoalManager` | 解析中文/英文自然语言目标（如“在10分钟内优先处理未完成日常任务，并收集3份风车菊”）为结构化 `MacroGoalSpec`，严格区分时间预算与材料数量单位，默认 `maxResinSpend = 0` |
| `TaskGraph` | 多阶段任务有向无环图（DAG），支持依赖检查 `readyNodes()`、DFS 环检测 `hasCycle()`、状态流转与证据记录 |
| `ResourceManager` | 管理树脂预算、时间预算与成本约束 `canAfford(node)`，防止越界消耗 |
| `PriorityScheduler` | 综合收益效用（`rewardUtility`）、长期记忆中的技能历史成功率（`LongTermMemoryStore.skillSuccessRate`）、风险分数、时间成本与历史尝试次数动态选择下一就绪任务 |
| `MissionPlanner` | 确定性规划器优先落地：融合真实 `DailyNoteData`（检测未完成每日委托数 `totalTaskNum - finishedTaskNum`）与 `TeyvatNavigationPlanner`（多站点特产采集路线），生成 `导航 -> 搜索识别采集 -> 回执核验` 三段式依赖链 |
| `StructuredLlmPlannerPort` + `CapabilityValidator` | 可替换的大模型/VLM 规划接口；对模型输出执行严格白名单校验——**严禁生成项目未支持的技能 ID**、**严禁私自突破用户树脂消耗上限**、**严禁产出循环依赖图**，校验不通过自动回退到确定性规划器并记录拒绝原因 |
| `ReplanningManager` | 任务失败后结合 `FailureDiagnosis` 保留已完成进度与原始目标，用候补采集点或替代技能重构局部子图 |

## 2. 安全边界设计

- 大模型接口默认可选（`llmPort = null`），确保在完全离线、无 API Key、无外网环境下确定性规划器仍可独立完整运行。
- 所有任务完成状态均须通过 `OutcomeVerifier` 实证核验，绝不凭规划步数完成宣告胜利。
