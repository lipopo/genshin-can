# JEV 空间采集系统架构说明（GATHER_SPATIAL_ARCHITECTURE）

**文档版本**：1.0（基于 `docs/GATHER_3D_VISION.md` 工程实现）

## 一、模块落地与验证状态总览

| 模块 / 能力 | 代码路径 | 当前真实状态 |
|---|---|---|
| 统一材料空间状态（目标/附着点/原点/站位/局部航点分离） | `GatherSpatialTarget.kt`、`GatherSpatialObservation.kt` | **已实现 · 已通过单元测试** |
| 单帧共享与阶段延迟统计（A/B/C/D 指标聚合） | `GatherSpatialProfiler.kt`、`AgentWorkflowBrain.kt` | **已实现 · 已通过单元测试** |
| 脱敏空间标注记录器（`schema=1`，屏蔽 UID/聊天/队名/获得提示条） | `GatherSpatialReplayLogger.kt` | **已实现 · 已通过单元测试** |
| 多帧视差三角测量与姿态/目标高差解耦（`#17944` 防护） | `GatherDepthEstimator.kt` | **已实现 · 已通过单元测试** |
| 可交互站位后退计算与失败方向侧向绕行（`±38°`） | `GatherInteractionPosition.kt` | **已实现 · 已通过单元测试** |
| 持久化三维环境空间记忆（与账号刷新账本 `gather_ledger.csv` 物理隔离） | `GatherSpatialMemory.kt`、`GatherAccountStore.kt` | **已实现 · 已通过单元测试** |
| 纯 Kotlin 轻量多任务空间感知模型推理器（支持 FP32/FP16/INT8） | `GatherSpatialPerception.kt` | **已实现 · 已完成 Colab T4 训练 · 已通过 PyTorch↔Kotlin `<1e-4` 数值对齐** |
| 事件驱动 10 态感知调度器（18 类重感知触发 + 迟到帧丢弃） | `GatherPerceptionScheduler.kt` | **已实现 · 已通过单元测试** |
| 渐进灰度控制接入（`LEGACY / SPATIAL_SHADOW / SPATIAL_ASSIST / SPATIAL_FULL`）与超时安全下撤 | `GatherRuntime.kt`、`AgentWorkflowBrain.kt`、`FloatingAgentOverlayService.kt`、`MainActivity.kt` | **已实现 · 已打包 Debug APK · 待 `farmer-pad` 重新唤醒联网后执行四模式同场对照实测** |

---

## 二、三层协同与调用链

1. **宏观决策层（Macro）**
   - `GatherRoute.kt` + `GatherRouteScorer.kt` + `GatherRegionStats.kt` + `GatherAccountScope`：负责 91 种材料、18,435 条地表候选点的空间网格索引（`28u` 桶，免全量两两计算）、传送折算、聚集加分、障碍惩罚、区域历史收益平滑与多账号冷却账本隔离。
   - `AgentWorkflowBrain.kt`：管理唯一 `ControlLease`、游戏前台核验、战斗抢占（`onCombatPreempted`）、低血量神像恢复（`GatherHealth` + `StatueRecovery`）、传送重置（`onTeleportReset`）与预算耗尽时的攀爬安全下撤（`gather_timeout_descend`）。

2. **中观空间层（Meso）**
   - `MinimapLocalizer.kt`：局部优先小地图 NCC 定位。
   - `GatherPerceptionScheduler.kt`：维护 `EXPLORE → ACQUIRE → CONFIRM → PREDICT → CORRECT → FINE_ALIGN → INTERACT → VERIFY → RECOVER → ABORT` 10 个状态。当地面同层目标、安全走廊和有效期（`validUntilTimestampMs`）均成立时进入 `PREDICT/FINE_ALIGN`，**跳过目标级 3D 推理与全屏闪光像素扫描**。
   - `GatherSpatialPerception.kt` + `GatherDepthEstimator.kt` + `GatherInteractionPosition.kt`：仅在事件触发时运行，联合估计实例锚点、相对深度趋势、高差（`SAME_LEVEL/ABOVE/BELOW/UNKNOWN`）、附着面（`GROUND/WALL/TREE/ROOF/CLIFF/WATER_EDGE/UNKNOWN`）与后退 `1.55u` 的最佳拾取站位。
   - `GatherSpatialMemory.kt`：在 `gather_spatial_memory_v1.jsonl`（LRU 上限 2048 条）中持久化无歧义点位的多方向成功拾取站位偏移、失败接近方向、地图版本与标定版本；连续 2 次复核失败或版本变化自动降级为候选（`isCandidateOnly == true`）。

3. **微观运动与交互层（Micro）**
   - `GatherPositionFilter.kt` + `GatherMotionPredictor.kt`：按单调时钟（`System.nanoTime()`）积分已确认摇杆切片，并在收到延迟小地图定位时回溯至 `captureMonoMs` 做方差加权融合并前向重放后续切片。
   - `GatherSafetyCorridor.kt` + `GatherTrajectoryPlanner.kt` + `GatherSmoothController.kt` + `GatherMotionWatchdog.kt`：校验纵向制动余量、横向漂移上界与有效期后，以 `40ms`（25 Hz）量化输出五次最小加加速度（Quintic Minimum-Jerk / `C²` Hermite）左摇杆曲线；优先全向推左摇杆接近，视野内保持右摇杆 `rx = 0`。
   - `GatherPrompt` + `GatherEvidence`：仅在选中行 OCR 与目标材料匹配时制动按 `X`，并以左侧同名获得提示数量增长（`GatherResult.RECEIPT`）作为唯一成功证据。

---

## 三、关键边界与防退化设计

- **姿态与目标高差解耦**：针对风起地风车菊 `#17944` 误爬七天神像基座问题，`GatherDepthEstimator` 明确将 `PlayerPosture.CLIMBING` 识别为中间障碍攀爬（`intermediateObstacleClimbed = true`），绝不将角色自身爬墙当作目标位于 `ABOVE` 的证据。
- **单目相对深度尺度门禁**：单帧单目 `relDepth` 标记为 `UNSCALED_RELATIVE`，禁止直接换算世界坐标；仅多帧有效平移视差（`>= 1.15u` 且非纯转镜）、高置信度地面平面几何一致性或已验证无歧义空间记忆（`PRIOR_MEMORY`）可提供度量尺度。
- **同类密集点歧义保护**：针对明蕴镇 `#8860/#8812` 等 `<= 6u` 相邻同名候选点，`GatherRoute.sameMaterialNeighborsCount(node) > 1` 时自动将回放记录 `nodeId` 置为 `null`，并禁止该点直接启用盲预测或写入点位空间记忆。
- **调试显示零污染**：空间状态、高度/附着面、站位距离、TTL、推理跳过率仅显示在可折叠悬浮面板遥测栏与 `gather_spatial` 日志中，绝不叠加在游戏画面拾取区、获得提示区或模型输入裁剪区。
