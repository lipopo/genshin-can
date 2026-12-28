# 当前限制与下一步

> 最新进度见 [风起地至鹰翔海滩实机记录](WINDRISE_FIELD_REPORT.md) 和 [修复计划](REPAIR_PLAN.md)。
>
> **2026-12-29 凌晨核验更新（基于 `1cc2aed` 及实机闭环修复）**：
> - **已解决并经真机实测 / 事故帧回放验证**：
>   1. **P0-1a 残血误切已阵亡队友 & 双基线后台血条/十字键适配**：`PartyHudReader` 新增 `dy ∈ {0.000h, 0.015h}` 双基线自适应匹配，修复不同队伍/顶部 HUD 偏移下后台满血绿条与 D-pad 方向键漏检问题；原事故帧 `camp_final_t75s.png` / `final_t90s.png` / `run2_t30s.png` 与新实机满血帧 `t30s.png` 均通过 `DeviceFrameProbeTest` 回归。
>   2. **P0-1b 真机深蓝灰「使用道具复苏角色（煎蛋）」弹窗识别与仅允许 `A` 取消**：`GenshinScreenStateClassifier.reviveFoodState()` 已补齐真机深蓝灰底（`#3D4555`）分支并校验底部 `(B)` 红 + `(A)` 绿双键，真实事故截图 `camp_final_t90s.png` 回放命中 `REVIVE_FOOD (confidence=0.86)`，`ActionGate` 严格拦截 `B`/摇杆仅放行 `BTN_A`。
>   3. **出战血条满宽标定**：`readActiveHpRatio()` 改用屏幕高度比例 `0.292 * h` 标定，覆盖 `6%~100%` 实机帧（`27947/27947` 满血滑翔帧实读 `1.0`，`11026/34125 (32.3%)` 实读 `35.1% < 38%` 触发线）。
>   4. **大地图全子界面分类 + 跨区自动切回蒙德 + 夜间传送抽屉校准**：补齐 `GenshinScreenStateClassifier` 对完整大地图（含雪山）、多候选列表弹窗、半透明米灰传送抽屉与选区列表的 `WORLD_MAP` 分类，同步校准 `ScriptedMapTeleporter.isTeleportDrawerVisible()` 与跨区 `Y → 左上 → B` 自动切回蒙德；已在 `farmer-pad:5555` 完成从至冬室内跨区传送至蒙德晨曦酒庄，并完成**单次无中断 75 秒全闭环**（晨曦酒庄 `(-172, 460)` → 风起地七天神像传送与全队满血校验 `hp=0.993, party=1.0/1.0/1.0` → 徒步至鹰翔海滩 `(776, 440)` `NCC=0.88~0.96` → 空营地如实返回 `PARTIAL_SUCCESS`）。
>   5. **P0-2 虚假清营完成**：`CombatSession` 统一 `ENGAGE_COMBAT` 与 `SURVIVAL_EVADE` 会话，`CombatSafetyTest` 全部通过，`threat.csv` 4 张真机帧 4/4 命中。
>   6. **P1-4 战斗水边防落水、破盾战技升级与独立训练/端侧推理管线**：`JevCombatSpecialist` 新增水边/崖边后撤侧闪与持续接敌破盾 E 升级；新增独立 20D `JevCombatReplayLogger`、纯 Kotlin `JevCombatPolicyNet`（支持 MLP/GRU）、PyTorch `ml/train_combat_policy.py` 及 `ml/colab_job.py --combat-data` 封装；Python↔Kotlin 数值对齐均 `< 6e-7`（MLP `4.99e-7`，GRU `5.36e-7`）。
> - **剩余待完成实机与训练项**：
>   1. 采集多会话真实战斗轨迹（需将应用侧写入路径改至 app 可写目录或经 Shizuku 落盘）并通过 `colab` OAuth2 在 Colab GPU 训练战斗策略候选权重（当前生产战斗仍保守使用规则专家）。
>   2. 悬崖跌落意外坠落自动开滑翔伞实机实录验证。
>   3. 独立子图/地下图层大地图配准与非四人队神像恢复适配仍待后续迭代。
>
> 下方保留原始事故记录。

## 已在本轮补齐的能力（离线与端侧基础设施）

1. **非大世界画面分类扩展**：`GenshinScreenStateClassifier` 已补齐暗色元素条/暖白加载屏 (`LOADING_SCREEN`)、黄昏与星空夜间登录门 (`TITLE_OR_DOOR`)、16:10 银蓝空月祝福 (`WELKIN_MOON`) 与深灰获得物品条幅 (`REWARD_POPUP`)，同时保持真正未知画面归入 `UNKNOWN` 拒绝操作（由 `AgentUpgradeVerificationTest` 回归验证）。
2. **小地图定位夜间/城镇与偏移适配**：`MinimapLocalizer` 已支持基于青色玩家箭头质心自动校准小地图中心（适配 16:9 / 16:10 / 20:9 及触屏/手柄偏移）、屏蔽城镇金黄 NPC/商店标记与黑框、夜间暗蓝色调下采用 RGB+亮度混合 NCC，并将全局粗搜步长加密至 4 图集像素。
3. **宏观任务图真闭环与多地形泛化**：`HierarchicalAgentRunner` 现由 `TaskGraph + PriorityScheduler + ResourceManager + ReplanningManager` 实时驱动日常前置核查、采集阶段推进、空点动态重规划与时间预算扣减；新增 `MULTI_TERRAIN_GENERALIZATION` 预设覆盖随机窄门双柱、侧翼水域与动态异常时机。
4. **V9 时序（GRU/TCN/MLP）与 V5 多帧视觉 Android 端推理器与数值对齐**：新增纯 Kotlin [JevTemporalPolicy.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/JevTemporalPolicy.kt) 与 [TinyVisualTraversabilityV5Net.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/TinyVisualTraversabilityV5Net.kt)，在 `ml/train_jev_v9_temporal.py` 与 `ml/train_tiny_cnn_v5.py` 增加 `policy_android.json` / `vision_android.json` 候选导出，并经 `ml/verify_v9_v5_parity.py` 与 Android JVM 单测验证 4 种架构数值误差均 `< 1e-4`（生产权重 V8/V4 保持不变）。
5. **旁路手柄控制收口与阶段耗时遥测**：`ShizukuAutomationRepository.executeGamepadSequence` 纳入 `AgentControlHub.leaseManager` 排他租约与非有限值拦截；`AgentWorkflowBrain` 接入 `PerformanceProfiler` 实时统计 Capture / Decode / Classify 阶段耗时（`AgentBrainSnapshot.latencyText`）。

## 仍需真机授权数据与云端 GPU 完成的事项

1. **真机画面回归样本验收**：上述画面分类与夜间/城镇小地图改进已通过合成与纹理回归测试，仍需使用真机授权截图通过 `DeviceFrameProbeTest -PdeviceFrames=...` 逐帧复核不同地区、天气与缩放下的实测命中率。
2. **采集新格式 64D 真机轨迹并启动 Colab 训练**：旧有 4,430 条设备回放缺少 `session`/`ts`/`lx`/`terminated` 字段，严格校验可用量为 0；需使用新版记录器采集涵盖多地形/多姿态的新格式 64D 轨迹及多天气/困难负样本视觉帧后，再通过 `ml/colab_job.py` 在 Colab GPU 上训练真正超越 V8/V4 基线的 V9/V5 候选权重。
3. **真机端到端延迟与长时稳定性实测**：离线 JVM 决策核心仅需 ~0.8 ms，真机侧的实际截图/解码/手柄写入 P50/P95、断连释放、前后台切换与长时间温控仍需在真机授权环境实测验证。

## 2026-12-28 真机风起地传送与清怪实测记录与遗留问题（`farmer-pad:5555`）

### 本轮已落地并验证
- **传送→跑点闭环**：`AgentWorkflowBrain` 已接入 `ScriptedMapTeleporter`（抽离 `maybeTeleportToPlanAnchor` 与 `runBootstrapAndEntrySetup` 避开 JVM 64KB 方法限制），实机完成从璃月 `(-976, 732)` 及鹰翔海滩自动大地图传送到风起地七天神像并平滑徒步至目标点（误差 `2~3` 地图单位）。
- **小地图雨夜/图标遮挡修复**：`MinimapLocalizer` 新增 5px 图标光晕掩码与全局 Top-6 粗峰精化，风起地神像+Boss 图标重叠雨夜帧的冷启动 NCC 由 `0.526` 提升至 `0.866`。
- **意外坠落开伞与战斗感知升级**：修复 `GenshinFeatureExtractor` 将自由落体误判为已滑翔的缺陷并在 `OverlandPilot` 增加单次 `BTN_A` 开翼脉冲与 3 步防误收冷却（已通过 `OverlandPilotTest` 回归）；`GenshinScreenStateClassifier` 下探敌方血条区至 `y=0.78` 并新增屏幕外红色受击箭头检测（和平帧 `0 px`，实机受击帧 `132~261 px`）；新增 `CLEAR_CAMP` 清怪闭环模式及悬浮球「🔥 清怪闭环」入口。

### 实测暴露的待修复问题（优先级排序）
1. **[P0] 残血紧急切人误切已阵亡队友触发「使用道具复苏角色」弹窗导致卡死团灭**
   - **现象**：2026-12-28 鹰翔海滩实测中，哥伦比亚血量 `32.3% (< 38%)` 触发紧急切人时，按十字键切到了已阵亡的队友，弹出「使用道具复苏角色（美味的提瓦特煎蛋）」模态框，角色原地停住被丘丘射手击杀。
   - **根因**：16:10 屏幕上 `GenshinScreenStateClassifier.extractPartySlotHpRatios` 未结合右侧头像彩色饱和度过滤灰显阵亡槽位；且分类器未识别复活食物弹窗，导致无法自动按 `A` 取消。
   - **修复方案**：给队友槽位存活判定增加头像饱和度门槛 + 绿血条校验；新增复活食物弹窗状态识别并按 `A` 立即取消。
2. **[P0] `CLEAR_CAMP` 经 `SURVIVAL_EVADE` 分支产生虚假完成（`战斗 0 次`）**
   - **现象**：上述弹窗出现后，面板记录 `[SUCCESS] 已完成清怪闭环 (战斗 0 次, 拾取 0 次)`，而此时角色已阵亡。
   - **根因**：`SURVIVAL_EVADE` 分支置了 `campCombatEngaged = true` 但未同步置 `inCombatSession = true` 与递增 `combatEncounters`，复活框打断 `combatEngaged` 后直接满足 `!inCombatSession && campCombatEngaged` 误判完成。
   - **修复方案**：`SURVIVAL_EVADE` 必须同步置 `inCombatSession = true` 并计数；`CLEAR_CAMP` 成功判定必须要求 `snap.isPlayable && activeHpRatio > 0.05f && combatEncounters >= 1` 且连续 6 帧无敌无红箭头。
3. **[P1] 传送七天神像后未贴近回满血即直接奔赴营地**
   - **现象**：传送落地风起地七天神像后立即远离神像基座，导致先前阵亡或残血队友未触发神像自动回血/复苏便残血接战。
   - **修复方案**：落地锚点为 `kind == "statue"` 且检测到残血/减员时，先向神像基座贴近并停留 2 秒等待回满状态再出发。
4. **[P1] 战斗仍为启发式规则专家，缺少专项模型训练与水边/破盾意识**
   - **现象**：在世界等级 9（Lv.88 怪物）下，~1.5s 采帧-执行节拍与纯规则连段难以稳定对抗木盾丘丘人/萨满，且贴近礁石水边易被打落入水。
   - **修复方案**：采集独立战斗轨迹（敌方血条/受击箭头/距离/E-Q 冷却/全队血量/水边风险），在 Colab 上训练轻量战斗决策策略头替代纯规则专家。
5. **[P2] 意外坠落自动开滑翔伞待悬崖实机验收**
   - **现状**：已完成自由落体特征修复、`BTN_A` 单脉冲防误收冷却与 JVM 单元测试，但本轮风起地-海滩实测均为平地/缓坡，需在悬崖跌落场景补充真机实录验收。

## 判定规则

按[回归报告](PERFORMANCE_REPORT.md)复现基线，用[训练指南](MODEL_TRAINING.md)处理数据。实机阶段先测画面，再做人工可接管的短程验证，最后扩大范围。尚无真实新权重相对基线的收益结论。
