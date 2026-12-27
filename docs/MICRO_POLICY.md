# 微观运动决策与模型演进 (`MICRO_POLICY`)

源码：`core/agent/UnifiedNavigationCore.kt`、`core/shizuku/JevTraversalPolicy.kt`、`core/shizuku/TinyVisualTraversabilityNet.kt`

## 1. 现役生产基线（完整保留且可随时回退）

| 模型资产 | 路径 | 规格与实测元数据 |
|---|---|---|
| Jev V8.0-RL | `app/src/main/assets/models/jev_traversal_policy.json` | 64D 输入，192D 隐层，2 组 Residual SiLU + LayerNorm，11 种战术模式 + HL-Gauss Soft-Argmax 连续摇杆头 + 6 按键头 + State Value 头；版本 `jev-v8.0-rl-64d-iql-awr-wall-stamina-loop` |
| Tiny-CNN V4 | `app/src/main/assets/models/jev_visual_traversability_cnn.json` | 32×20 RGB 二维卷积网络，12D 输出（7 扇区开阔度 + 地面可走 + 死墙风险 + 悬崖跌落 + 水域风险 + 可攀矮崖），权重元数据显示 `train_frames = 622` |

> **术语准确性说明**：`TinyVisualTraversabilityNet` 本质上是基于单帧/多帧 RGB 蒸馏的**轻量化 2D 卷积可通行性感知网络**，而非完整 3D 点云重建或 SLAM 网格建图系统。

## 2. 统一导航决策核心 (`UnifiedNavigationCore`)

将原先分散在 `AgentWorkflowBrain`、`GuidedJevNavigator` 与 `runAutonomousJevTraversal` 中的控制逻辑收敛至 `UnifiedNavigationCore`：

- **Corner-Safe Pure Pursuit**：沿 A* 航点前瞻计算平滑期望航向，拐弯提前减速，避免切角撞墙。
- **PD 转向阻尼与 `ALIGN ↔ CRUISE_LOCK` 滞回锁航**：用于抑制高频左右摇晃。
- **深度门控近墙急停 + 记忆侧绕保持（`detourHoldTicks`）**：结合视觉 `deadWallRisk` 与空间绕行记忆，在发现墙体后连续侧绕 5 步脱离障碍，降低原地左右震荡概率。
- **低体力拒水与峭壁攀爬中止**：低体力临水原地转往干岸，高崖低体主动松手撤离。
- **6 种内置 A/B 对照变体**：`JEV_V8_FULL`、`JEV_V8_RAW`、`JEV_V8_NO_VISION`、`JEV_V8_NO_MEMORY`、`LEGACY_RULE_ONLY`、`IMPROVED_RULE_ONLY`。

## 3. 下一代微观模型演进方案（Jev V9 Temporal & Tiny-CNN V5）

在独立训练工程 `ml/` 中提供：
- **时序建模 (`ml/train_jev_v9_temporal.py`)**：引入 `T=8` 步 `(state_history[T, 64] + previous_action_history[T, 8])` 窗口，对比 `GRU`、`Causal TCN` 与单帧 `MLP` 编码器，在独立测试路线上验证时序信息对遮挡、动作惯性和重复绕圈的影响。
- **离线强化学习算法支持**：同一套数据管线支持 `BC`、`IQL`（Expectile Value + Advantage-Weighted Actor）、`AWR` 与 `CQL`（保守 Q 正则化）对照实验。
- **多帧视觉与置信度校准 (`ml/train_tiny_cnn_v5.py`)**：3 帧 RGB 堆叠（9 通道）+ 温度缩放（Temperature Scaling）+ 异方差不确定性头，仍需端侧适配与拒动阈值验证。详见[训练指南](MODEL_TRAINING.md)。
