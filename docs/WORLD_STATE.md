# 统一世界状态系统 (`WORLD_STATE`)

源码：`app/src/main/java/com/teyvat/companion/core/agent/WorldState.kt` 与 `AgentContracts.kt`

## 1. 观测封装契约 (`ObservedValue<T>`)

所有进入智能体决策链路的感知量均不再是裸 `Float` 或 `Boolean`，而统一包装为不可变的 `ObservedValue<T>`：

- `value: T` — 观测值
- `timestampMs: Long` — 采集时间戳
- `confidence: Float` — `[0, 1]` 感知置信度
- `source: String` — 来源标识（如 `minimap_ncc`, `tiny_cnn_v4`, `hud_cls`, `bag_sim`）
- `ttlMs: Long` — 有效期限（超时后 `isFresh(nowMs)` 返回 `false`）
- `status: VerificationStatus` — 严格区分 `UNKNOWN`（未知）、`PREDICTED`（推算/预测）与 `VERIFIED`（已验证）

## 2. 六大状态子域

1. **`PlayerState`**：当前角色、队伍成员、生命值及全队血量比例、体力比例、战技 E / 爆发 Q 就绪度、当前姿态、运动光流与受阻标记。
2. **`SpatialState`**：世界坐标（含 `mapId`, `layer`, `z`）、朝向角、A* 航点列表与当前索引、路径置信度与 `isFallbackPath` 标记、局部障碍/水域风险、局部回访密度；提供 `isLocationTrusted(nowMs)` 门禁方法（必须同时满足 `VERIFIED` + 未过期 + 置信度达标）。
3. **`EnvironmentState`**：屏幕分类状态、控制模式（触屏/手柄）、前台包名实测状态、虚拟手柄连接状态、可见世界物体列表（`RESOURCE`/`NPC`/`ENEMY`/`DISTRACTOR`）、战斗交战状态、交互提示及 12D 视觉可通行预测。
4. **`MissionState`**：长期目标、当前任务/子任务 ID、7 阶段 `TargetAcquisitionStage`、9 态 `MissionOutcome`、已完成步骤、待验证回执 ID、已验证数量与目标数量、断点恢复坐标及剩余步数/时间预算。
5. **`ResourceState`**：当前/最大树脂、材料库存映射、每日委托完成进度与时间预算。
6. **`MemorySummaryState`**：近期轨迹、动作、已搜索区域、失败路线、已知空点、失败诊断及已完成任务 ID 摘要。

## 3. 并发一致性保障 (`WorldStateStore`)

`WorldStateStore` 使用不可变 `WorldState` 数据类 + 内部互斥锁串行化纯函数式 `update(nowMs) { cur -> ... }`，每更新一次严格递增 `version`，对外仅暴露只读 `StateFlow<WorldState>`，从根本上消除多协程并写导致的部分字段覆盖竞态。
