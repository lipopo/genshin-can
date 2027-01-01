# 当前限制与下一步

## 空间采集真机复核

- 截至 2027-01-01，11 轮共 816 行、703 次模型调用，8 次同名增量。非零建议和违规均为 0。加上 R1 共 15 条可监督站位，训练分区仍为 0。M4 与 R2 暂不放行。
- 三轮 102 对同帧定位观测的残差 P95 从原网格 8.792u 变为亚像素 8.913u，尚不宜接入控制。全量 21 个非空通道均无法容纳碰撞半径与定位误差。需补充横向视差和有尺度的走廊宽度证据。
- 风起地河岸实测普通攀爬恢复未能确认下撤，已安全停止输入。停止时角色仍在岩壁上。独立采样的绕路预算只对开始规划时有效，不能保证后续航点可通行。
- 在 0.29 px/u 的宽视野地图下，酒庄、风起地、星落湖已能传送。风龙废墟 #25 靠近目标时仍会丢配准。酒庄 #19 传送落地后可能被岩石挡住，低血量时神像恢复检查会中止。该次切换到风起地后通过回血检查。
- 重访酒庄时在离目标 #68084 约 40u 处仅一帧出现同名甜甜花提示，附近另有目录点 #13483（约 6u）。不能直接给原目标记回执。需独立复核邻近点身份、刷新状态及多帧提示。

- M3 已覆盖酒庄、风起地、清泉镇和明蕴镇。四区 303 帧、223 次模型调用，收到 6 次同名增量回执。没有有效的非零平滑建议。即便所有违规计数均为零，接管能力仍无实机证据。运行 `ml/audit_gather_shadow.py` 时保留非零退出状态。姿态前置拦截单独写日志，不在全量回放分母中。
- 小地图坐标常以 4u 跳变，超过 3.6u 残差触发线。酒庄首轮 149 条旁路决策中有 84 次因定位残差过大重观察。设备还存在岩壁滞留、低置信度目标和贴近后无提示。单独放宽 TTL、残差线或走廊要求会放大误爬风险。
- 清泉镇墙面回执暴露旧版提示记录固定写入地面的问题。新标注器排除墙面、树上和未知材料，旧回放需重新标注。R1 另有 48 条历史 ROI 缺少裁剪几何，无法独立重建屏幕位置。R1 站位头训练监督为零，已停止融合该头输出。
- 酒庄第 130 步攀爬超时后已确认落地一次。尚未覆盖不同高度与狭小落脚点，普通攀爬恢复仍有失败记录。各轮数据及复访缺口见[真机报告](GATHER_SPATIAL_FIELD_REPORT.md)。

<a id="world-gather"></a>

## Android 全域采集的已知限制（2026-12-31）

[使用说明和逐轮记录](WORLD_GATHER.md) · [下一步与验收条件](REPAIR_PLAN.md#world-gather)

**12 月 31 日复测与 3D 空间采集升级**　见[全目录实测记录](WORLD_GATHER.md#farmer-pad-全目录实测2026-12-31)与[空间采集测试及实机验收报告](GATHER_SPATIAL_FIELD_REPORT.md)。前期璃月巡查 8 点取得 3 次同名材料回执，跨区传送风起地回血与重选点成功；针对其中暴露的「角色爬上神像基座误判高差（`#17944`）」「密集重叠点反复搜索（`#8860/#8812`）」「近场固定脉冲过冲」「步数耗尽时角色仍挂在岩壁上」四类问题，本轮已完成 `GatherSpatialTarget`、`GatherDepthEstimator`、`GatherSpatialMemory`、`GatherSpatialPerception`（Colab T4 四组消融训练 + FP32/FP16/INT8 三精度导出 + Kotlin `<1e-4` 数值对齐）、`GatherPositionFilter`、`GatherTrajectoryPlanner`（五次最小加加速度平滑曲线 + 左摇杆优先防原地旋转）、`GatherPerceptionScheduler`（10 状态/18 事件驱动跳过冗余 3D 推理）以及超时攀爬自动安全下撤（`gather_timeout_descend`）的全套端侧实现与 32 项专项单元测试。生产默认保持 `gather_mode=LEGACY` 稳定基线；本轮构建时 `farmer-pad:5555` 处于休眠断网（`No route to host`），待设备唤醒联网后按 [验收报告](GATHER_SPATIAL_FIELD_REPORT.md) 执行 `SPATIAL_SHADOW → SPATIAL_ASSIST → SPATIAL_FULL` 真机同场闭环对照。

**截至 12 月 30 日已验证的范围**　farmer-pad、中文 Xbox 布局、蒙德风起地/清泉镇地表与墙面短途。累计画面与自动核验确认：薄荷 ×1、日落果 ×1、甜甜花 ×2、蘑菇 ×2、松果 ×2、**风车菊 ×3**（`1078` 聚集优先 + `1083` `VISUAL_LOCK` 视觉引导与 `p1_verify` 账号隔离续跑）、**墙面慕风蘑菇 ×1**（`11718`，攀爬状态下自动核验 `before=0 now=1`）。已落地 `GatherTargetTracker`、`LocalObstacleMemory`、`GatherAccountScope`（多账号隔离）、`GatherRegionStats`、`GatherRouteScorer`（动态收益/地形/传送/聚集评分）、`CombatRuntime.deferBurstUi` 爆发防误判与 `tools/desensitize_gather_replay.py` 脱敏回放包。同时已在 Colab T4 完成 16,843 条 64D 真机转移与 1,326 条 `combat_v2` 转移的会话隔离对照训练与 Kotlin `<6e-7` 数值对齐，实验权重保留本地，生产权重继续采用稳定的 V8+V4。但仍仅覆盖有限路线，不能推算全地图 18,435 点整体成功率。

| 限制 | 对使用者的影响 | 当前建议 |
|---|---|---|
| 地图只有地表候选坐标 | 主地图 2、第 0 层有 18,435 条候选记录。目录缺少可靠高度、附着面、账号解锁和刷新状态。距离很近仍可能隔着墙或楼层 | 从开阔地面的普通材料开始。把 `EMPTY` 理解为搜索未果，不能据此认定材料已被采完 |
| 局部搜索与绕障 | 近点搜索依赖水平距离、朝向和闪光。攀爬时仅在距离和体力符合条件时核验目标材料，腾空、滑翔和水中不拾取。换点后仍可能撞回原建筑 | 观察 `gather_detour` 与 `gather_climb`。有下撤和停机保护，未保证任意高度都能安全返回地面 |
| 跨区域定位和路线 | 扩展底图可用于定位，地形代价网格只覆盖部分区域。底图外冷启动有合成回放，已真机验证指定神像传送后重新选点，仍需验证长途自动选区和连续采获 | 首轮禁用传送、限制点数和步数。即使禁止传送，失锁恢复仍可能短暂打开地图校准 |
| 布局与文字识别 | 选中行、按钮和获得数量按中文手柄界面校准。遮挡、连续同名掉落、语言和 HUD 比例变化都可能漏读 | 触屏与手柄分开验证。只有新增的同名数量计入成功，`gather_press` 和提示消失都不能证明入包 |
| 遇敌与弹窗 | 晚霞和特效可能干扰敌情判断。已有战斗中断后恢复路线的样本，未覆盖所有队伍和弹窗。技能反馈也不能证明命中 | 进入大世界后再启动，遇到异常先急停。战斗配置与 `cast_check` 见[战斗指南](COMBAT_POLICY.md) |
| 续跑与重复尝试 | 等待时间由助手设定，未读取服务器的真实刷新时刻。账本按应用包、`gather_account` 和点位 ID 隔离，不自动识别游戏账号 | 换包或换账号时先核对账本。不要用另一账号的历史记录推断当前材料状态 |

## 战斗与导航历史记录

> 相关记录见 [风起地至鹰翔海滩实机记录](WINDRISE_FIELD_REPORT.md) 和 [修复计划](REPAIR_PLAN.md)。
>
> **2026-12-29 下午战斗系统优化与实机/Colab 闭环更新（基于 `c4923b0` 及本轮修复）**：
> - **本轮实机定位并解决的 6 项战斗系统瓶颈**：
>   1. **星扩散队真机键位核验与配轴校准**：实机 Xbox 手柄截屏核实 `farmer-pad:5555` 绑定为 `1(上)=薇斯纳 / 3(右)=沃雅妮莎 / 5(下)=奥黛塔 / 7(左)=安娜丝塔夏`，修正 `docs/combat_team.star_swirl.json` 5/7 互反问题并将 `alignX` 由 `0.16` 调宽至 `0.28`；同步验证 `CombatHudLayout.GAMEPAD` 在夜间/晴天强光沙滩下 E/Q 判亮均准确。
>   2. **减员后丢 `activeKey()` 导致整套技能循环失灵**：修复 `PartyHudReader.kt` 对灰显阵亡槽位跳过 `readKey` 的缺陷——始终读取三行十字键以供 `activeKey()` 准确反推当前存活出战角色，同时保持灰显槽位 `hp = 0f` 不削弱防误切安全门禁（实机 Session 4c 与 Shadow 运行全程零缺键）。
>   3. **五星爆发 `Q` 动画期误中断与样本丢弃**：`JevCombatSpecialist.isInBurstCinematic()` + `CombatRuntime.observe()` 在 `<=2.5s` 短暂 `UNKNOWN` 动画帧期间保留 `pendingCast` 与回放缓冲（爆发确认超时延至 `2.6s`），新增 `CombatRotationTest` 回归覆盖。
>   4. **镜头对准过冲、`turns>=6` 永久锁死、满血未显条死锁与 1 帧红条闪烁**：降低 `FACE_TARGET` 镜头增益（`0.55*dx + 0.08*sign(dx)`，`110ms`），为 `turns>=6` 增加 3 拍冷却解锁（实机 `停止扫视` 由 45 次降至 1 次），新增非 Boss 满血敌人限频试探普攻与 1 帧红条防闪烁保持。
>   5. **真实 5 会话 758 条 64 维 `combat_v2` 采集 + Colab T4 训练对照 + `SHADOW` 实机验收**：
>      - 5 个独立实机战斗会话共落盘 **758 条 100% 合规 `combat_v2` 样本**；
>      - 首版 16:1 线性反频率权重 GRU 在真机 `SHADOW` 实测（86 帧）暴露类别失衡（75.6% 预测 `EMERGENCY_SWAP`，一致率 `5.8%`），`SHADOW` 门禁正确拦截未晋级 `ACTIVE`；
>      - 将 `ml/train_combat_policy.py` 改为活跃类别平方根封顶权重 `[0.5, 2.5]` + `weight_decay=1e-3` 后，于 Colab T4 复训（672 训练 / 同一 86 条低血留出会话验证）：**48 隐层 GRU 达 `val_acc=75.58%`（`val_loss=1.0797`，Kotlin 对齐误差 `4.77e-7`）**，显著优于同宽 **MLP 的 `53.49%`（`val_loss=1.4211`，对齐 `5.07e-7`）**。
>   6. **生产保守策略**：平板已恢复 `mode=RULES`，实验权重保留在本地 `build/combat-models/`，不入库、不覆盖生产权重。
> - **剩余待推进项**：
>   1. 满血起步（神像满池或补给后）采集高密度 `CAST_SKILL_E / CAST_BURST_Q / 派生 E` 人工校正或高技能占比样本，解决当前 758 条中 `E/Q` 样本稀少问题，再做校准版 GRU 的 `SHADOW → ACTIVE` 同场实测验收。
>   2. 悬崖跌落意外坠落自动开滑翔伞实机实录验证。
>   3. 独立子图/地下图层大地图配准与非四人队神像恢复适配。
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
