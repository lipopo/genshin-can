# 已知限制与后续工作清单 (`KNOWN_LIMITATIONS`)

本文件如实记录当前版本的硬件、数据、环境与架构边界，避免将离线仿真结果包装成实机全场景能力。

## 1. 硬件与模型训练限制

1. **本地无 PyTorch / CUDA GPU**：本开发机仅安装了 Python 3 + Pillow，未安装 PyTorch 与 GPU 驱动，因此 `ml/train_jev_v9_temporal.py`（GRU/TCN 时序策略）与 `ml/train_tiny_cnn_v5.py`（多帧视觉感知）已完成代码编写与语法检查，但**尚未执行 GPU 训练与权重导出**，现役生产权重仍为已验证的 Jev V8.0-RL 与 Tiny-CNN v4。
2. **视觉样本多样性不足**：现役 Tiny-CNN v4 权重元数据显示仅基于 `622` 帧训练，且缺少跨天气（雨雾/黑夜）、跨地区（须弥雨林/枫丹水下/纳塔悬崖）与困难负样本（透明栏杆/半高门框/水面反光）的系统标注数据。
3. **历史 64D 回放数据量较小且为旧格式**：本地 `jev_rl_replay_64d_live.jsonl` 仅含 `1,060` 条转移，且采自时间归因修复前的旧版 Logger（无 `session`/`terminated`/`raw_*` 字段）。在训练 Jev V9 前，建议使用新版 `JevRlReplayLogger` 采集经 `ml/data_validator.py` 验证的纯净 64D 轨迹，或先用 `ml/reward_engine.py` 对清洗后的轨迹执行离线奖励重算。

## 2. 仿真与回放边界

1. **合成环境 ≠ 真实 3D 游戏引擎**：`EvaluationLab` 中的 `SyntheticEnvironment` 是确定性 2.5D 物理仿真世界，能严格验证分层架构、状态机、安全门禁、幂等核验、失败反思与回归不变量，但无法替代真实 3D 地形物理、光照遮挡与角色动作帧。
2. **离线回放无反事实动力学**：`ReplayEnvironment` 只能检验模型在历史既定状态上的输出一致性与奖励归因正确性，无法证明当策略选择了与历史日志不同的动作时真实环境会如何演化。
3. **小地图定位覆盖范围**：`MinimapLocalizer` 当前主要覆盖提瓦特主图地表（`mapId=2, layer=0`）；地下洞穴、渊下宫、层岩巨渊地下与室内副本仍需依赖多图集或地标视觉定位扩展。

## 3. 后续推进优先级（待办清单）

- [ ] 在 Google Colab T4/L4 上运行 `ml/train_jev_v9_temporal.py` 对比 `GRU` / `TCN` × `IQL` / `AWR` / `CQL`，完成候选导出与 Android JVM 一致性测试。
- [ ] 扩充授权多地区/多天气/困难负样本视觉数据集，训练 `Tiny-CNN V5` 并验证置信度校准效果。
- [ ] 接入可选的大模型 / VLM 规划实现（实现 `StructuredLlmPlannerPort`，全程经 `CapabilityValidator` 校验）。
- [ ] 在 Android 真机授权测试环境中使用 `PerformanceProfiler` 实测采集/解码/定位/推理全链路耗时，推进无 Base64 采帧与 `inBitmap` 内存复用优化。
