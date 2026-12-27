# 08feee8 代码复查与复测

审查范围是 `main` 上 `547cca5 → 08feee8` 的 41 个变更文件及其调用方，并运行全应用 Debug 构建、默认单元测试与 Android Lint。这次只新增离线诊断材料，没有替换模型或改动应用源码。

**建议继续做离线开发，暂缓用现有回放批量训练 V9。** 新版确实修好了奖励引用下一步动作的问题，也新增了可以重复运行的实验室。当前最值得先改的三件事是执行前检查、真实动作与回放的对应关系、实验室测量口径。三处都会影响对模型能力的判断。

## 1. 验证结果

| 检查 | 结果 | 范围 |
|---|---|---|
| Git | `HEAD = origin/main = 08feee8`，快进更新，差异空白检查通过 | 上次未跟踪的报告和工具均保留 |
| Gradle 8.8、JDK 17、Android SDK 35 | `:app:assembleDebug` 通过 | [调试 APK](../app/build/outputs/apk/debug/app-debug.apk)，未安装到设备 |
| `:app:testDebugUnitTest` | 58 项中通过 55，失败 0，跳过 3 | 新增的 Agent 测试 14 项均通过。[测试报告](../app/build/reports/tests/testDebugUnitTest/index.html) 中跳过的是默认关闭的在线 API 冒烟测试 |
| `:app:lintDebug` | 0 错误、75 警告 | [全项目报告](../app/build/reports/lint-results-debug.html)，含 36 条依赖版本提示、19 条硬编码存储路径。不代表这些都是本轮新增 |
| 模型 | 生产资产无变更，Jev V8 168,997 个参数，Tiny CNN v4 17,916 个参数 | [三组 Kotlin 对照输出](../tools/jev_audit/08feee8/probe.txt) 与 [Python V8 前向](../ml/eval_parity.py#L111) 的模式相同，摇杆和 V 值差均小于 0.00001。该 Python 脚本本身只输出 Python 结果，没有自动调用 Android |
| 离线实验室 | 7 个预设 × 6 个变体 × 51 个种子，共 2,142 局，第二次运行 CSV 差异为 0 | [逐局结果](../tools/jev_audit/08feee8/matrix.csv)。种子只使起始 X、Y 发生约 ±1 单位扰动。未覆盖不同地区、光照或设备 |
| 训练链路 | 5 份 Python 脚本语法通过，奖励脚本自测通过，4 组 V9 配置在 CPU 上各完成 1 轮 | 只验证可运行性和实现差异。没有真实训练集、实机闭环或新权重质量结论 |

### 上轮问题逐一验证

| 上轮问题 | 新版结果 | 判断 |
|---|---|---|
| 只改变下一步 LY，上一步奖励跟着改变 | 同一案例由 −2.05 和 0 变成 0.35 和 0.35 | **原错位已修**。[记录器使用上一条执行动作](../app/src/main/java/com/teyvat/companion/core/shizuku/JevRlReplayLogger.kt#L184) |
| 达到预算仍报任务完成、采帧失败仍持续输出 | [Brain 明确标记超时](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L1326)，[截图和解码失败复位](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L497)，主循环加入前台更新 | **已改善**。前台状态最多间隔 15 个循环复查一次，Guided 与 Direct 的解码空结果仍可直接跳过 |
| 不允许传送时仍跨子图 | [规划器显式拒绝](../app/src/main/java/com/teyvat/companion/core/shizuku/TeyvatNavigationPlanner.kt#L441)，[Guided 检查不可行结果](../app/src/main/java/com/teyvat/companion/core/shizuku/GuidedJevNavigator.kt#L93) | **初始规划已改善**。Brain 重规划仍直接取航点，未按可行性和回退置信度分流 |
| 非开放世界拒绝被覆盖 | 同一合成画面产生 `openWorld=0` 和可操作路由。有效定位且道路对齐时最终仍为 `LY=-1` 加 RB | **仍可复现** |
| 水险抢在腾空之前 | 水险 0.44 到 0.46 后，仍从开翼变成无 A 的原地转向。旧版还有后退动作 | **仍可复现** |
| 游泳时体力条遮挡、左右岔路相互抵消 | 0.046 跳到 0.18。两侧可通、中间堵塞时仍向正前方推 0.45 | **仍可复现**。见[体力估算](../app/src/main/java/com/teyvat/companion/core/shizuku/GenshinFeatureExtractor.kt#L882)与[扇区加权](../app/src/main/java/com/teyvat/companion/core/shizuku/TinyVisualTraversabilityNet.kt#L68) |
| 模式与按键独立、错维与非有限输入 | 原权重及 [V8 解码](../app/src/main/java/com/teyvat/companion/core/shizuku/JevTraversalPolicy.kt#L156) 未变，18 维补零和 NaN 传播复现 | **仍需修复**。本次没有重算旧版所有输出比例 |

## 2. 优先解决的运行问题

### P0 · 最后一次检查不在真实发送路径上

[架构文档](AGENT_ARCHITECTURE.md) 描述了统一的导航、门禁和执行流程。当前 `ActionGate` 的实际调用位于[离线实验室](../app/src/main/java/com/teyvat/companion/core/agent/EvaluationLab.kt#L1303)。三条真实入口各有自己的最终裁决。

| 入口 | 实际调用 | 具体风险 |
|---|---|---|
| Brain | [单独融合和调用策略](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L957) → 独立仲裁 → [控制脉冲](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L1264) | 全零拒绝携带直行标签，锁航可以重新赋予前进和冲刺。脱困也可直接发送多段指令 |
| Guided | [调用新核心](../app/src/main/java/com/teyvat/companion/core/shizuku/GuidedJevNavigator.kt#L470)，视觉预测为空 → [按原始模式再次改写](../app/src/main/java/com/teyvat/companion/core/shizuku/GuidedJevNavigator.kt#L501) → 扫墙等覆盖 → 发送 | 同一时刻有两个动作裁决者。例如 `CRUISE_RUN` 分支可把安全刹车的 LY 再次写回模型值 |
| Direct | [伪目标位于当前朝向，预测及地图为空](../app/src/main/java/com/teyvat/companion/data/repository/ShizukuAutomationRepository.kt#L1109) → 核心 → 单独限制 RT 和按键 | 额外的开放世界判断能拦住部分错误。但缺图、无视觉、角度恒为零时常进入锁航，行为不能等同于实验室 FULL |

**可以重复的失败条件**见[探针输出](../tools/jev_audit/08feee8/probe.txt)。

1. 构造像素先经过实际分类器、提取器和 CNN，组合有效定位与官道。Brain 的 V8 输出全零后仍发送意图为冲刺的动作。单测新核心传入 `openWorld=0` 同样会产生锁航冲刺建议。Direct 外层另有检查，因此不能推论每条入口都会把该建议发送到设备。
2. 体力 40%、腾空、正对目标，水险从 0.44 到 0.46。Brain 和统一核心中 V8 两次都选择开翼并给出 A。高水险时两者最终均为 `LY=0, RX=0.8, mask=0`。[Brain 条件](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L993) 与 [新核心条件](../app/src/main/java/com/teyvat/companion/core/agent/UnifiedNavigationCore.kt#L199) 仅排除游泳，未限定地面。
3. [ActionGate](../app/src/main/java/com/teyvat/companion/core/agent/ActionGate.kt#L103) 对轴做范围裁剪。实际喂入 `rx=NaN` 得到 `allowed=true`、`rx=NaN`。即使接上这层，还需显式检查数值是否有限。

**修复验收**。拒绝状态与正常零动作分开表示。把地面避水限定在地面，让姿态决定可用动作。三入口及脱困、拾取等旁路都在真正发送前检查当前所有权、前台、观测时效、画面一致性和有限值。逐条验证拒绝后无移动、合法开翼不被地面逻辑覆盖、滑翔不重发 A。

### P0 · 控制权切换时旧任务仍有机会操作

[租约管理](../app/src/main/java/com/teyvat/companion/core/agent/AgentContracts.kt#L73) 用新令牌替换旧令牌，旧任务仅在显式检查时知道自己失效。以下为代码路径确认的风险，尚未在设备上进行并发复现。

- Guided 在 [80 行取得租约](../app/src/main/java/com/teyvat/companion/core/shizuku/GuidedJevNavigator.kt#L80)，到 [260 行](../app/src/main/java/com/teyvat/companion/core/shizuku/GuidedJevNavigator.kt#L260) 才进受保护的循环。连接失败、起点已到达等早退不经过统一释放。正常退出又在 [875 行释放](../app/src/main/java/com/teyvat/companion/core/shizuku/GuidedJevNavigator.kt#L875) 后执行复位，并可能继续近距离拾取。新任务若在此时接手，旧任务仍可能写手柄。
- Brain 在循环开头检查租约，[脱困序列](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L1341) 中有多次等待和写入，切换所有者后仍可能发下一段。Direct 在取得租约前已发起应用启动和连接操作。[仓库调用](../app/src/main/java/com/teyvat/companion/data/repository/ShizukuAutomationRepository.kt#L1063)
- 将控制权作用域覆盖整个任务。令牌校验与实际写操作由同一串行执行器处理。旧任务的清理不能覆盖新任务的动作。用带延迟的假执行器在每个等待点抢占，验证旧令牌的后续写入数为零。

### P1 · 成功、失败和已执行的含义仍不统一

[Brain 的到达分支](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L728) 调用 `finishWorkflow` 未传结果，函数[默认 UNKNOWN](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L1808)。所以文案显示抵达，结构化结果却是未知。未授权、无法进入大世界、手柄自检完成也有同样的缺省问题。另有三种判断口径需要一起处理。

- [Guided](../app/src/main/java/com/teyvat/companion/core/shizuku/GuidedJevNavigator.kt#L291) 可以按估计位置到达返回成功。资源目标没有强制验证新增物品，不能将导航到达计为采集成功。
- [仓库日志](../app/src/main/java/com/teyvat/companion/data/repository/ShizukuAutomationRepository.kt#L343) 走过一步就可以记成功，即使结果是超时或取消。应分开记录调用成功、到达、任务证据和取消。
- Brain 到达用取整距离 ≤28，结束回放用浮点距离 ≤28，奖励里为 ≤21.6。[奖励条件](../app/src/main/java/com/teyvat/companion/core/shizuku/JevRlReplayLogger.kt#L449) 会让部分已经报告到达的样本拿不到完成奖励。建议将终态、证据和阈值集中定义。

## 3. 启动正式训练前要修复的数据问题

### P0 · 上一步奖励公式修好了，调用方仍能把经历配错

- **Guided 混合两个时刻。** [调用顺序](../app/src/main/java/com/teyvat/companion/core/shizuku/GuidedJevNavigator.kt#L756) 是先执行，再按经验速度估位置，之后用[执行前的特征和执行后的估计距离](../app/src/main/java/com/teyvat/companion/core/shizuku/GuidedJevNavigator.kt#L820)记录。输入核心之前的 `guidedFeat` 也不同于[模型真正使用的 f](../app/src/main/java/com/teyvat/companion/core/agent/UnifiedNavigationCore.kt#L114)。最后一步若使距离达标，`done=true` 会结束上一条转移并[清空当前动作](../app/src/main/java/com/teyvat/companion/core/shizuku/JevRlReplayLogger.kt#L222)。按相同调用顺序连续提交两个动作，第一次动作后剩 20、第二次后剩 17，结果只保存第一条 LY=−1 的动作，奖励 15.95。真正跨越到达阈值的第二条 LY=−0.3 没有记录。
- **Brain 缺少独立终态。** [记录发生在发指令前](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L1221)。到达时先返回，在 [finally 中复用 lastLoggedFeatures](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L1300)，终态图像特征可能与上一状态完全相同，位置却来自新定位。还可能跨过战斗、脱困和 UI 操作，填给上一次跑图动作。`ENV_ANOMALY` 分支存在 terminated 与 truncated 同时为假的尾条。
- **执行信息仍不完整。** [写出字段](../app/src/main/java/com/teyvat/companion/core/shizuku/JevRlReplayLogger.kt#L327) 已区分原始轴和执行轴，也有会话、时长和终态。但只有原始模式，缺执行事件、RT、分段转向和发送是否成功。写入失败被捕获，计数先于落盘。Brain 有定位后丢失匹配，[失败分支仍更新尝试时间](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L737)，坐标可继续被当作新进展证据。

建议用一次完整的 `observe → propose → execute → observe → closeTransition` 序列回归。统一记录实际送入模型的 64 维、发送结果、新鲜定位编号、终态证据。缺最后一次观测时标为截断并单独处理，不能用旧帧充当真实后继。要求“执行两步后抵达”留下两条记录，终态只属于第二条。

### P0 · 记录器、回放器和清洗器没有遵守同一协议

| 路径 | 复现或代码证据 | 建议 |
|---|---|---|
| [模式回放](../app/src/main/java/com/teyvat/companion/core/agent/EvaluationLab.kt#L1561) | 记录器写 `m`，回放器只读 `raw_mode` 或 `mode`，再默认 0。用同一个 `DEPLOY_GLIDER` 样本，`m=5` 时模式一致率 0，改成 `raw_mode=5` 后为 1 | 统一版本化字段，未知值不能默认为直行。分别比较原始输出与执行动作 |
| [界面自回放](../app/src/main/java/com/teyvat/companion/core/agent/AgentLabController.kt#L214) | 只构造 6 个非默认位置，索引 0–2 写左右和中间通畅度，而原协议为朝向正余弦、相对角。`s2` 直接等于 `s`。时间字段也不同 | 在推理点保存实际输入与下一状态。自回放应能复现同一权重的原始输出，不能用重拼的向量核验 |
| [Python 校验](../ml/data_validator.py#L63) | 4 行构造数据包含状态不连续、LX 为 NaN、1 维状态、模式 36 和 LY=8。4 行都通过，`is_clean=True`，仅 1 条越界告警。坏时间戳引发未捕获的 ValueError | 针对 V9 数据集强制 64 维、全通道有限和范围检查、时间及相邻状态连续性。坏行隔离并断段，旧版另走转换器 |
| [Python 奖励](../ml/reward_engine.py#L50) | 与 [Kotlin 奖励](../app/src/main/java/com/teyvat/companion/core/shizuku/JevRlReplayLogger.kt#L393) 的时间点和系数不同。例如相距缩短 10 单位，进展项分别为 1.4 和 2.0，完成奖励分别为 6 和附条件的 15 | 如果要复算同一份历史数据，应共用版本和固定样例。若是实验奖励，分开命名并记录来源 |

### P1 · 训练脚本能执行，方法对比和导出还没有完成

在 PyTorch 2.8 CPU 上构造 4 个会话，每个 8 步，种子 42、隐藏宽度 32、批量 8。GRU/IQL、GRU/AWR、TCN/CQL、MLP/BC 均完成 1 轮并生成临时检查点。使用的是小样本冒烟测试，临时检查点不进应用。

1. **IQL 和 AWR 跑的是相同分支。** 两次损失完全一致，训练损失 6.6775、验证损失 4.4832，26 个参数张量逐项比较，最大绝对差为 0。[Q 目标直接回归即时奖励](../ml/train_jev_v9_temporal.py#L207)，`s2` 没有用于下步价值，`done` 算出后未进入批次。[两种选择共用优势权重](../ml/train_jev_v9_temporal.py#L219)，当前不能作为两套独立算法的比较结果。
2. [Q 头为单层线性映射](../ml/train_jev_v9_temporal.py#L122)。对固定状态比较两个动作，状态项完全抵消，两个动作的相对 Q 排序不随状态改变。若要学习同一动作在不同地形的效果，需加入状态与动作交互。当前动作输入也只有三根轴。
3. [训练目标](../ml/train_jev_v9_temporal.py#L61) 同时取原始模式与改写后的轴，没有使用 mask 和 RT。训练前应决定模型负责选择机动还是完整按键。若按键由规则生成，必须明确解码协议和相应测试。
4. [数据集划分](../ml/train_jev_v9_temporal.py#L173) 在会话过少时会复用训练或验证集。验证只看模式和 RX，测试集仅计数。输出为 `.pt` 及元数据，缺少 Android 可用的 V9 推理加载和独立对齐检查。
5. [视觉 V5](../ml/train_tiny_cnn_v5.py#L60) 给定存在但为空的清单也会正常结束，打印 78,590 个参数，输出目录无文件。当前入口只有模型初始化，还缺数据集、优化、评估、校准和保存。

## 4. 离线实验室的复测与解释

调用 [AgentBenchmarkRunner](../app/src/main/java/com/teyvat/companion/core/agent/EvaluationLab.kt#L1605)，保留每个预设的默认异常和预算，种子 0–50。表内为每 51 次运行中的 `SUCCESS` 次数，按代码里的变体名称归类。

| 预设 | 完整 V8 | 原始 V8 | 关视觉 | 关记忆 | 旧规则 | 改进规则 |
|---|---:|---:|---:|---:|---:|---:|
| 风起地采集 3 份 | 48 | 41 | 44 | 41 | 43 | 47 |
| 近墙与水域 | 42 | 46 | 41 | 41 | 44 | 42 |
| 峭壁与循环 | 47 | 43 | 41 | 44 | 45 | 45 |
| 战斗抢占与恢复 | 51 | 51 | 51 | 51 | 51 | 51 |
| 未知 UI 与延迟 | 51 | 51 | 51 | 51 | 51 | 51 |
| 多目标重规划 | 49 | 45 | 44 | 42 | 44 | 48 |
| **以上六项合计，分母 306** | **288** | **277** | **272** | **270** | **278** | **284** |

压力场景单列，因为预期是租约失效后取消。完整 V8 有 46 次取消，其他五种各 51 次。完整 V8 的另外 5 局在第 32 或 35 步提前完成任务，未跑到[第 36 步才触发的冲突](../app/src/main/java/com/teyvat/companion/core/agent/EvaluationLab.kt#L560)。这五局没有验证冲突处理，不能计为拦截失败或拦截成功。

**如何看这组数据。** 种子 42 的风起地结果与仓库记录一致，完整 V8 用 54 步，改进规则用 46 步。扩展到 51 组配对运行，两者共同成功 44 次，只有完整 V8 成功 4 次，只有改进规则成功 3 次。完整 V8 和改进规则的平均步数分别为 77.76 和 72.84，逐局碰撞率均值分别为 6.30% 和 1.26%，包含未成功的局。两者任务通过数接近，建议保留改进规则作为基线。暂不能归因于某个模型组件，原因如下。

- **同一步可能更新导航两次。** [实验室先调用一次](../app/src/main/java/com/teyvat/companion/core/agent/EvaluationLab.kt#L1258)，[导航技能再次调用](../app/src/main/java/com/teyvat/companion/core/agent/SkillSystem.kt#L157)，最后又用第一次建议覆盖第二次输出。核心会修改巡航步数和绕行计数，额外调用会改变未来行为。应对每份观测只计算一次，将不可变结果交给技能和日志。
- **消融不彻底。** 关视觉时仍从[已注入视觉特征的输入](../app/src/main/java/com/teyvat/companion/core/agent/EvaluationLab.kt#L659)取回 [CNN 字段](../app/src/main/java/com/teyvat/companion/core/agent/UnifiedNavigationCore.kt#L125)。规则组也在分支前调用模型，不能从耗时推导纯规则开销。合成视觉来自几何规则，没有运行生产 CNN。另外[仿真侧向值](../app/src/main/java/com/teyvat/companion/core/agent/EvaluationLab.kt#L696)取左减右，[Brain](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L1645)取右减左，同向证据可能得到不同的绕行方向。
- **覆盖率与完成指标失真。** [门禁比较整个数据对象](../app/src/main/java/com/teyvat/companion/core/agent/ActionGate.kt#L39)，实测只改 source 也判覆盖。完整 V8 六个任务预设的 306 局全报 100% 覆盖。假完成计数和成功判定共用同一个 verifiedCount，回执核验率只取 0 或 1。[报表逻辑](../app/src/main/java/com/teyvat/companion/core/agent/EvaluationLab.kt#L1469) 应改为逐通道比较实际指令，并从仿真真值独立核验成果。
- **部分报表数值是占位值。** [预算违规数固定为 0，任务成功时技能成功率固定为 0.95](../app/src/main/java/com/teyvat/companion/core/agent/EvaluationLab.kt#L1485)，重复失败次数直接用卡住步数除以 4。目前不能用它们做发布门槛。缺少真实分母的指标应显示为未测量。
- **宏观图没有真正推进。** [构图后](../app/src/main/java/com/teyvat/companion/core/agent/EvaluationLab.kt#L1069)只读首节点与节点数，随后[直接按可见物体选择局部目标](../app/src/main/java/com/teyvat/companion/core/agent/EvaluationLab.kt#L1134)。宏观预设可以验证采集流程，却不足以证明预算、前置任务、优先级和重规划生效。中观两组所有变体全部成功，也无法区分微观策略优劣。
- **实验室界面有潜在并发问题。** [批量运行与 A/B](../app/src/main/java/com/teyvat/companion/core/agent/AgentLabController.kt#L164) 启动后台任务，pause 只取消 playJob。用户切换预设或关闭窗口时，旧任务可能继续写入当前界面。建议跟踪所有任务，给结果附运行编号，拒收过期结果。此项为静态检查发现，未在设备交互中复现。

## 5. 建议的合并和训练门槛

1. **先保证执行可控。** 用相同观测和假执行器跑三入口测试，覆盖开翼与水险冲突、拒绝后锁航、租约抢占、取消、过期帧及 NaN。所有旧令牌在切换后必须无后续动作。
2. **让数据可复算。** 两步到达案例必须有两条正确归属的转移，末条拥有真实终态和奖励。Android 写出的 JSONL 经 Kotlin 与 Python 读取后，模式、归因、有效样本和奖励分项一致。保留旧格式兼容测试。
3. **再做策略比较。** 先固定每步一次导航、真实的消融输入、独立任务真值和可解释的接管统计，再按同一批种子重跑。补上不同地图、HUD 遮挡和真实录屏。锁定路线与会话独立的测试集，保留规则基线。
4. **最后启动正式训练。** 分离算法、完善测试集评估和候选导出。没有后继数据时，先做可验证的行为克隆与条件动作基线，再评估时序网络和长期回报。

### 复现

在项目根目录运行。前两条需要 Windows、Android SDK 35 和 JDK 17。`matrix.ps1` 读取默认 Gradle 依赖缓存及已编译的 Debug 类。独立离线探针还需 Node 和本机 Gradle 8.9 的 lib 目录，可用 `GRADLE_LIB_DIR` 指定。Python 冒烟测试使用 [ml/requirements.txt](../ml/requirements.txt) 的依赖。

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
.\tools\jev_audit\08feee8\matrix.ps1
node tools/jev_audit/08feee8/run.cjs
python -B tools/jev_audit/08feee8/smoke.py
```

[动作探针](../tools/jev_audit/08feee8/run.cjs) 复用原有测试夹具，按本次提交行号抽取真实 Kotlin 片段，使用像素适配器与固定输入。它验证单步输出，未验证 Android 传输和手柄生效。原来的 `tools/jev_audit/run.cjs` 仍对应旧提交。另附[运行矩阵](../tools/jev_audit/08feee8/ReviewMatrix.java)、[回放字段复现](../tools/jev_audit/08feee8/ReviewReplay.java)和[训练冒烟脚本](../tools/jev_audit/08feee8/smoke.py)。本次未执行实机操作、在线 API、发布构建或真实数据训练。
