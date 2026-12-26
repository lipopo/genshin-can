# 三层记忆与失败反思机制 (`MEMORY_SYSTEM`)

源码：`app/src/main/java/com/teyvat/companion/core/agent/MemorySystem.kt`

## 1. 三层记忆架构

| 层级 | 实现类 | 存储周期 | 核心内容与能力 |
|---|---|---|---|
| 第一层：短期工作记忆 | `WorkingMemory` | 内存滑动窗口（90 帧） | 最近位置轨迹、执行动作、摇杆量、单步奖励、交互结果；实时计算局部回访密度 `computeRevisitDensity`（环路检测）与窗口净位移 `netDisplacement` |
| 第二层：任务情景记忆 | `EpisodicMemory` | 单任务生命周期 | 已执行步骤、已搜索区域网格集合、已知空采集点 `depletedNodeIds`、失败路段集合、按 `(mapId, layer, cell, dirBucket)` 统计的连续失败次数、以及支持嵌套抢占恢复的 `pauseStack`（`ArrayDeque<InterruptedSkillFrame>`） |
| 第三层：长期知识记忆 | `LongTermMemoryStore` | 本地 JSON 持久化 | 已完成任务、已验证资源区、有效/失败路线、常见障碍、各技能历史成功率与平均耗时（`SkillStatsRecord`） |

## 2. 长期记忆隔离与生命周期治理

每条 `LongTermMemoryEntry` 均强制携带：
- `source`（写入来源）与 `confidence`（可信度）
- `createdAtMs` 与 `ttlMs`（过期自动 `pruneExpired(nowMs)` 清理）
- `mapVersion`（大地图版本隔离）与 `accountId`（账号隔离，防止多账号记忆串扰）

## 3. 10 类根因失败反思 (`FailureReflection`)

当任务受阻或门禁拦截时，`FailureReflection.diagnose(...)` 结合 `WorldState` 严格诊断以下 10 类根因并输出可执行的 `ReflectionRemedy`：

1. `PRECONDITION_MISSING` → `REQUEST_HUMAN`（任务前置缺失）
2. `CHARACTER_MISMATCH` → `SWITCH_SKILL`（角色能力不匹配）
3. `UI_CLASSIFICATION_ERROR` → `REOBSERVE`（未知界面或置信度过低）
4. `ACTION_EXECUTION_FAILED` → `PAUSE_AND_RETRY`（ActionGate 拦截或执行失败）
5. `LOCALIZATION_ERROR` → `RELOCALIZE`（定位过期或低置信度）
6. `INSUFFICIENT_STAMINA` → `RECOVER_STAMINA`（体力不足以游泳/攀爬）
7. `RECEIPT_DELAYED` → `REOBSERVE`（交互后回执延迟到达）
8. `PATH_UNREACHABLE` → `REPLAN_ROUTE`（A* 直线兜底或局部死循环）
9. `TARGET_NOT_VISIBLE` → `SWITCH_SKILL`（区域内未发现未采集目标物）
10. `POLICY_DECISION_ERROR` → `SWITCH_SKILL`（微观策略未带来有效推进）
