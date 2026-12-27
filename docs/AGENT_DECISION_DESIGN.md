# 原神智能体决策系统设计

基于 `main@547cca5` 的代码审查、资源核对和离线 JVM 实验。本文是设计提案，未改变 Android 运行逻辑。阅读顺序建议先看现状和三个反例，再看接口与验收。

**建议保留 Jev、Tiny-CNN 和地图规划器，先让系统能把一次任务做完、证明做完，并在中断后继续。** 现有代码最完整的是移动控制，最大的缺口在任务进度和技能结果之间。首个贯穿三层的测试选“风起地新增 3 份风车菊”，暂不把一整套日常当作一个测试。

## 1. 代码实际如何运行

[应用装配](../app/src/main/java/com/teyvat/companion/TeyvatApp.kt#L72)中，`AgentWorkflowBrain` 与 `ShizukuAutomationRepository` 共用 `ShizukuManager`。模型和地图可以复用，但控制循环各自维护。要区分“仓库有这个模块”和“从此按钮启动后会用到它”。

| 实际入口 | 控制链 | 特有能力与边界 |
|---|---|---|
| [悬浮球](../app/src/main/java/com/teyvat/companion/core/shizuku/FloatingAgentOverlayService.kt#L300)、[中枢的日常和战斗](../app/src/main/java/com/teyvat/companion/ui/shizuku/ShizukuAutomationDialog.kt#L316) | `startMission → runWorkflowPipeline → WorkflowBrainRouter`，由 Brain 自己跑导航循环 | 有屏幕路由、战斗、交互、定位、航点前瞻、CNN 融合和脱困。悬浮球只传任务枚举，智能跑图和日常默认指向护世森·无郁稠林神像。这里没有调用 `GuidedJevNavigator.navigateToTarget` |
| [定点跑图](../app/src/main/java/com/teyvat/companion/ui/shizuku/ShizukuAutomationDialog.kt#L822) | [ViewModel](../app/src/main/java/com/teyvat/companion/ui/MainViewModel.kt#L762) → [Repository](../app/src/main/java/com/teyvat/companion/data/repository/ShizukuAutomationRepository.kt#L311) → [GuidedJevNavigator](../app/src/main/java/com/teyvat/companion/core/shizuku/GuidedJevNavigator.kt#L55) | 传入起点、目标、锁点和传送选项。有地图传送、标点、位置推算、到点搜索。只在原始特征上补方向与风场，未使用 Brain 的完整视觉融合和战斗路由 |
| [Jev 自由跑图](../app/src/main/java/com/teyvat/companion/ui/shizuku/ShizukuAutomationDialog.kt#L668) | [单独的视觉循环](../app/src/main/java/com/teyvat/companion/data/repository/ShizukuAutomationRepository.kt#L1049) | UI 请求运行 25 步，方向输入固定为 0。适合单独测策略输出，无法据此评价定点到达或任务完成 |

三条链各有 Job。自由跑图与定点跑图的界面有部分互斥检查，悬浮球急停只调用 `brain.stop()`。没有看到三者共同使用的独占会话和统一取消机制。需要防止旧任务延迟返回后继续发动作，或把新任务的输入清零。这里是静态发现的并发风险，未在真机复现。

## 2. 宏观、中观、微观的能力边界

时间范围仅说明决策粒度，不代表设备实测频率。三个层次是职责划分，可以共用一个进程，也不要求训练三个模型。

### 宏观 · 这次要做到什么程度，先做哪件事

**已具备**　[五个任务入口与步骤状态](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L23)、[固定步骤清单](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L1633)、开关、操作统计、日志与急停。另有[实时便笺数据](../app/src/main/java/com/teyvat/companion/data/api/MihoyoModels.kt#L389)，包含树脂、委托进度、额外奖励和派遣。角色面板、[伤害计算](../app/src/main/java/com/teyvat/companion/domain/CombatEngine.kt#L122)和[队伍推演](../app/src/main/java/com/teyvat/companion/domain/WargameSimulator.kt#L487)可以为计划提供先验信息。目前这些业务数据没有作为任务上下文注入 Brain。

**实际边界**　[一键日常](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L386)会尝试巡检手册，随后进入与智能跑图共用的循环。[手册操作](../app/src/main/java/com/teyvat/companion/core/shizuku/UiInteractionSpecialist.kt#L190)返回描述字符串，回到可玩画面不能证明奖励到账。[抵达默认坐标](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L668)可以结束日常。耗尽步数时也会[标记 DONE](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L1226)，启动失败时 [finishWorkflow](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L1693) 仍把当前标题写成“已完成”，尽管错误正文保留。眼下这个入口不能作为“全部日常完成”的证据。

**需要新增**　任务开始或关键条件改变时运行 `MissionPlanner`。输入用户目标、账号与日期、可用时间、允许范围、资源预算、可用技能和已验证进度。输出带依赖的子目标、完成判据与停止条件。先按权限、技能和前置条件过滤不可行任务，再按用户优先级、收益、时间和风险排序。新出现的红点不能擅自替换主目标。

- 日常拆成“核对委托进度”“核对额外奖励”等独立目标。便笺要带账号、时间和来源，接口空数据的[默认对象](../app/src/main/java/com/teyvat/companion/data/api/GameRecordService.kt#L167)不能当作真实的零进度。
- 采集按本次新增数量结算。目标是拿到 3 份，地点只是候选。起始背包已有的数量不计入。无法确认时保留已知进度。
- 主线扩展需要任务文本、章节、前置门槛和恢复点。若暂时无法继续，只在许可范围内插入前置任务，完成后复核原任务是否可继续。

### 中观 · 为当前子目标选什么办法，失败后怎么换

**已具备**　[WorkflowBrainRouter](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L86)按加载、阻塞界面、控制模式、战斗、拾取和移动分派。地图侧有[多站规划](../app/src/main/java/com/teyvat/companion/core/shizuku/TeyvatNavigationPlanner.kt#L359)、锚点和入口选择、地形 A*、传送与徒步比较。Brain 另有[近期重访、净进展、卡住检测](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L723)与脱困重规划。已有局部记忆和反应式切换。

**实际边界**　多站规划到 [previewFarmingRoute](../app/src/main/java/com/teyvat/companion/ui/MainViewModel.kt#L732) 为止，未看到逐站核验和补选的任务循环。路由只看到当前画面、任务枚举和两个开关。它无法判断一个对话框究竟是任务需要的步骤，还是误触要退出的干扰。战斗后能切回移动，但缺少“此前正在验证哪一次交互”的记录。

**需要新增**　用可中断的技能状态机管理持续数秒到数分钟的行为。每个技能声明前置条件、预期画面、成功证据、可恢复失败、超时和取消方式。路由负责选择谁处理，技能负责推进到可验证结果。

| 技能 | 成功证据 | 证据不足或失败 |
|---|---|---|
| 到达目标区域 | 地图与层级一致，新鲜定位连续落在允许范围 | 定位丢失先复核，路线反复受阻就换边或换点 |
| 寻找指定物体或 NPC | 身份与目标吻合，候选位置稳定，可以区分相邻对象 | 改变观察角度，达到搜索预算后换点或暂停 |
| 交互并核验 | 新的同名物品入包记录、库存变化，或指定任务阶段推进 | 先查迟到的回执，避免重复执行，模糊结果保持待核实 |
| 战斗、生存或避战 | 按任务分别验证威胁消失、脱离危险、指定敌人目标推进 | 低血量优先脱险，目标不要求清场时不扩大交战 |
| 补给后恢复 | 生命状态恢复，重新定位，原目标仍有效 | 从最近已验证进度重规划，丢弃原先排队的动作 |

### 微观 · 当前观测可信到什么程度，下一小步该做什么

**已具备**　[画面分类器](../app/src/main/java/com/teyvat/companion/core/shizuku/GenshinScreenStateClassifier.kt#L40)通过像素规则估计界面、血量、敌方方向、交互和技能就绪。[特征提取](../app/src/main/java/com/teyvat/companion/core/shizuku/GenshinFeatureExtractor.kt#L123)打包 64 维向量。[Tiny-CNN](../app/src/main/java/com/teyvat/companion/core/shizuku/TinyVisualTraversabilityNet.kt#L168)使用 32×20 单帧 RGB 和二维卷积，输出 7 个方向的开阔度与 5 个地形指标。它提供通行风险估计，不产生完整三维地图。

[内置策略](../app/src/main/assets/models/jev_traversal_policy.json)版本标识为 Jev v8.0，输入 64 维、隐藏宽度 192。[推理代码](../app/src/main/java/com/teyvat/companion/core/shizuku/JevTraversalPolicy.kt#L154)输出 11 种移动模式、三轴、6 个按键概率和状态价值。Brain 会根据路况、体力、姿态等[再次修改输出](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L948)。[战斗专家](../app/src/main/java/com/teyvat/companion/core/shizuku/JevCombatSpecialist.kt#L75)是规则策略，使用生命、技能就绪和计步器。仓库可核对推理与权重，不能仅凭版本名验证训练过程或在线学习能力。

**需要新增**　保留低延迟控制，对感知补充时间戳、来源、可信度和未知状态。优先补目标身份、交互文案、任务进度与回执识别。战斗需要确认当前角色、真实槽位、职业能力与敌人状态，避免把任意角色的 E 当作治疗或护盾。动作要区分策略建议、规则修改、实际输出和后续观察。

[移动控制](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L1369)的普通分支仅动作等待就有 340 ms，再加串行采帧、识别和规划，稳态下该分支每秒决策次数的理论上限约 2.94。这个数字不是实测帧率。先分段测量延迟，再决定是否增加推理频率。

## 3. 三个可复核的反例

### 到达范围覆盖了好几个资源点

用仓库的地图、地形网格和 Kotlin 规划器，从锚点 13 风起地神像 `(516.5, 404)` 调用 `planMultiStopFarmingRoute("风车菊", start, 3)`。下表是各段直线距离，单位沿用项目地图。

| 站点 | 坐标 | 与上一站距离 | 距起点 |
|---|---|---:|---:|
| 1 | (503.8, 390.5) | 18.53 | 18.53 |
| 2 | (500.5, 390.0) | 3.34 | 21.26 |
| 3 | (493.8, 403.0) | 14.62 | 22.72 |

[定点导航](../app/src/main/java/com/teyvat/companion/core/shizuku/GuidedJevNavigator.kt#L196)在起步距离 ≤18 时可直接返回抵达，跳过后面的近距离搜索。假设每站都从上一个候选坐标起步，第二、三站都满足这个条件。另一路 [Brain](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L640) 使用取整后的距离 ≤28，三个点从起点看都落在范围内。[附近拾取计数](../app/src/main/java/com/teyvat/companion/core/shizuku/GuidedJevNavigator.kt#L547)在决定发出交互时就递增。

核对[地图文件](../app/src/main/assets/map/teyvat_world_meta.json)发现，目录列出 63 种特产，`resourcePoints` 实际提供 10 类、955 个点。按同资源、同层、水平距离 ≤18 统计，543 个点附近还有同类点，风车菊为 80/82。这个比例衡量半径重叠，不能推断实机误采率。

**设计决策**　把近邻归成搜索区。到区触发局部搜索，识别后才选交互对象。只按新增且去重的收取证据记账。调整全局导航半径解决不了目标身份问题。

### 同一危急状态会切去拾取

向 `WorkflowBrainRouter.decideRoute` 输入大世界手柄画面、生命 18%、战斗中、交互提示可见，战斗和拾取均开启。实测日常和智能跑图都选 `COLLECT_LOOT`，战斗专用任务选 `ENGAGE_COMBAT`。移除交互提示后智能跑图选 `RUN_TRAVERSAL_STEP`。因此战斗专家中低于 28% 的紧急换人规则，在前两类任务的这组状态下根本没有机会运行。

另有两处[战后交互](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L570)和[待机清场](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L1206)直接调用拾取，没有再检查拾取开关。

**设计决策**　独立出全任务共用的生存和授权规则。危急时不允许顺手交互，具体选择脱险、暂停或允许的恢复技能。即使专家内部发起交互，也必须经过相同检查。

### 下一步动作改写了上一条经验的奖励

固定 `sₜ`、`aₜ`、`sₜ₊₁` 和目标距离。上一动作 `ly = -1`，下一帧贴墙风险 0.9、两次 `rx = 0`，无地形网格。只改变下一步提出的 `ly`。

| 下一步 ly | 写入上一条经验的 ly | 写入奖励 |
|---:|---:|---:|
| -1 | -1 | -2.05 |
| 0 | -1 | 0.00 |

[记录器](../app/src/main/java/com/teyvat/companion/core/shizuku/JevRlReplayLogger.kt#L62)把距离和血量变化与本步动作惩罚合并，再用[上一动作写入](../app/src/main/java/com/teyvat/companion/core/shizuku/JevRlReplayLogger.kt#L105)。这会让学习算法把下一步的部分选择归到前一步。Brain 的[写入点](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L1155)只在已有定位时记录，传入 `done=false`，到达分支提前返回会绕过末尾的 `close()`。定点导航另有 [finally](../app/src/main/java/com/teyvat/companion/core/shizuku/GuidedJevNavigator.kt#L793)，两路不能混为一谈。

**设计决策**　先存已执行的 `(sₜ, aₜ)`，新观测到来时按 `r(sₜ, aₜ, sₜ₊₁)` 结算。若要惩罚动作抖动，用 `aₜ₋₁` 与 `aₜ`。每轮独立编号，记录实际动作全部轴、按键、时长、是否执行成功和覆盖原因。结束时一次性结算末条，区分成功、失败和外部截断，在 `finally` 关闭并报告写盘错误。切换专家或观测断档时分段，避免把一整场战斗算成上一步移动的效果。

## 4. 建议的运行结构

让现有 `AgentWorkflowBrain` 暂时保留对 UI 的入口，逐步把决策逻辑拆成可在 JVM 单独运行的组件。以下名称为建议新增的接口。

~~~text
用户目标、限制、账号摘要 ──→ MissionPlanner  选择下一个可验证子目标
                                 ↓
当前状态、暂停栈、失败记录 ──→ SkillRunner     每次推进一个技能步骤
                                 ↓
画面与局部状态 ───────────→ Jev / 战斗 / UI  提议短动作
                                 ↓
统一会话与权限 ───────────→ ActionGate      复核、拒绝或交给执行端
                                 ↓
回放 / 合成环境 / 授权测试环境 → 新观测 → OutcomeVerifier
                                              ↓
                         更新世界状态和进度，继续、恢复、改计划或结束
~~~

| 对象 | 最少包含的字段 | 谁可以改 |
|---|---|---|
| `MissionSpec` | 目标、数量、允许的动作与消耗、时间和次数上限、验收条件 | 用户确认的配置。规划器可拆分，不可放宽限制 |
| `WorldState` | 会话号、观测序号、时间、前台、界面、地图层、位置来源、生命体力、当前对象、任务文字 | 感知模块合并观测。每项保留时效与可信度，未知值不能填成正常 |
| `MissionProgress` | 已确认增量、待确认交互、证据编号、暂停栈、失败点与下次可尝试时间 | 验证器提交进度，调度器管理暂停和重试 |
| `SkillRequest` | 子目标、目标对象、进入条件、预期界面、预算、恢复点 | 规划器提议，调度器验证 |
| `ActionProposal` | 会话号、观测序号、负责技能、动作、有效期、预期变化 | 专家提出，统一出口负责最终限制 |
| `SkillResult` | 运行中、成功、受阻、需人工、超时、失败或取消，附原因和证据 | 调度器根据独立验证结果结算，模型自报不能结案 |

**三种记忆分开存。** 最近若干帧和已执行动作支持连续控制。单次任务保存原目标、当前站、失败尝试和待核实回执。跨会话只保留有来源、可过期且按账号隔离的事实。现有 `AgentBrainSnapshot` 适合展示，最近 16 条文本日志不承担恢复职责。

**中断与恢复。** 先处理急停、前台丢失、过期观测与未知高风险界面，再处理加载、生存、任务必需行为和可选行为。预期中的地图或对话交给当前技能。遇敌时保存当前子目标和最后一条有效证据，撤销未执行动作。战后重新定位，先查中断前的待确认结果，再决定继续搜索、换点或结束。对同一地点、同一方法、同一失败原因设置有限重试，只有观测或路径改变后才继续。

**统一动作出口。** 所有入口申请同一会话，同一时刻只有一个技能持有控制权。停止先使会话失效，再取消并等待旧任务退出、清空输入。模型迟到、帧过期、连续采帧失败或前台不符时停止输出。当前 [Brain 主循环](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L459)把前台参数固定为真，采帧失败只等待重试。[未知界面](../app/src/main/java/com/teyvat/companion/core/shizuku/UiInteractionSpecialist.kt#L119)会尝试按键。先在模拟器中验证这些情况默认不发确认动作，消耗、购买和不可逆操作一律由明确权限约束。

### 先统一地图和位置的含义

- [规划器](../app/src/main/java/com/teyvat/companion/core/shizuku/TeyvatNavigationPlanner.kt#L507)除了距离，还有跨图、跨层等独立传送分支。离线试算锚点 13 到 26463，即使距离阈值为一百万仍返回 `shouldTeleport=true`。若要求全程禁传送，应显式过滤该动作，无可行路径时返回受阻。Brain 当前只取 [plan.waypoints](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L655)，不能直接使用以落地锚点为起点、但尚未执行传送的路线。
- [传送脚本](../app/src/main/java/com/teyvat/companion/core/shizuku/ScriptedMapTeleporter.kt#L145)重新看到大世界后，把预期锚点写作落点。应区分预期落点、移动推算和视觉确认。传送失败须从重新核实的位置规划。
- [小地图匹配](../app/src/main/java/com/teyvat/companion/core/shizuku/MinimapLocalizer.kt#L55)只支持主图地表。[定点位移推算](../app/src/main/java/com/teyvat/companion/core/shizuku/GuidedJevNavigator.kt#L715)新建坐标只填 x、y，会回落到[默认主图地表](../app/src/main/java/com/teyvat/companion/core/shizuku/TeyvatNavigationPlanner.kt#L44)，距离函数本身也只比较水平距离。应保留地图与层级，跨层未知时不得确认到达。
- [卡点登记](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt#L771)用向下取整，[规划器](../app/src/main/java/com/teyvat/companion/core/shizuku/TeyvatNavigationPlanner.kt#L824)按最近格取整。应复用同一个格子索引函数，并按地图和层级区分失败地点。定位失锁时冻结对位置相关进度的判断，防止旧坐标制造假卡点。

## 5. 模型应该放在哪里

| 研究结果 | 本项目的取舍 |
|---|---|
| [Lumine 第 7–8 节](https://arxiv.org/html/2511.08892v1) 在原神中把采集、战斗、NPC 交互、解谜划为 141 项任务，并区分简单、困难和未见情境 | 分开测技能和长任务。论文的 5 Hz 观测与 30 Hz 动作依赖动作分块和专门训练，不作为本机指标 |
| [Lumine 2 第 8.1.3、9.1 节](https://arxiv.org/html/2612.02332v1) 记录了补给后偏离目标、重复同一种渡河失败等现象 | 显式记录恢复点与失败路线，并测试关闭记忆后的表现 |
| [HiSTEVE](https://arxiv.org/abs/2610.31162) 在 Minecraft 里把能力约束、规划、完成检测和控制分开 | 模型只从当前可用技能中选，要求提供可观察的预期结果。具体效果要用本项目对照试验检验 |
| [VideoGameBench](https://arxiv.org/abs/2505.18134) 区分实时和可暂停评测，[GameWorld](https://arxiv.org/abs/2604.07429) 使用可核验状态评估结果 | 分别测决策正确性、实时延迟和真实结果，避免只看模型输出是否像正确答案 |

第一版用规则规划器作为基线。任务文本、对话对象、同屏多目标等问题，先比较局部文字识别与视觉语言模型。模型输入只给任务摘要、脱敏后的相关区域、最近事件、当前可选技能和预算。输出限定为技能、目标、预期证据或请求补充观察。在任务变化、失败升级或语义不清时调用，不阻塞每帧控制。跑图沿用端侧 Jev 和确定性约束。只有修正回放并掌握真实失败分布后，才判断应补数据、改规则还是训练新策略。

## 6. 测试空间与落地顺序

**第一条验收任务**　从风起地出发，在限定时间内新增 3 份风车菊。不允许消耗道具、切换任务或跨图。预置一处已采点、相邻干扰物、一次战斗中断和一条迟到的回执。没有足够证据就报告待核实，不能把站点数当数量。

1. 宏观创建目标，记录基线和限制。中观按地图列出候选区，选择可达区域。微观负责观察、朝向和短距离移动。
2. 第一次交互出现回执 A，确认新增 1。第二次交互后遇敌，把“第二次交互待核实”压入暂停栈。
3. 脱险后若看到迟到的回执 B，确认新增第 2 份。重复帧中的 B 不得重复计数。如果只看到“交互提示消失”，继续核实。
4. 空点标记为本轮不可用，换到其他候选。只有第 3 份新增证据成立才成功。超时保留部分成果，例如“已确认 2/3，另有 1 次待核实”。

| 阶段 | 建议先做的工程改动 | 必须通过的回归用例 |
|---|---|---|
| P0 · 统一结果与控制权 | 统一会话、取消、超时、结果枚举、命令时效和回放时序。保留原入口 | 旧会话无后续动作。未知弹窗不确认。低血不顺手拾取。到达、超时、异常、取消各有唯一结局。改变下一动作不影响上一转移奖励 |
| P1 · 一个有证据的任务 | 抽出共享导航步骤和定位状态。先用合成证据接通搜索、交互、核验、恢复 | 三个相邻候选不能直接记 3 份。迟到或重复回执不重记。错误层级不算到达。禁传送约束有效 |
| P2 · 感知与模型对照 | 用带标注的授权片段替换合成观测。固定控制器，分别比较规则、文字识别及视觉语言模型 | 目标相似、提示遮挡、未知弹窗、异步返回过期。按地区、路线、会话隔离训练和测试，避免相邻帧泄漏 |
| P3 · 多任务编排 | 接入有时效的便笺、队伍和资源数据，扩展 NPC、战斗、解谜与主线前置条件 | 中断后恢复原目标，不重复已完成步骤。无可行技能时报告阻塞原因，禁止伪造完成 |

**测试方式**　合成环境允许动作改变后续状态，适合测试分支与恢复。录屏回放只能验证给定轨迹下的识别和决策，无法证明换一套动作后能成功。授权交互环境用于测真实闭环。三组结果分开报告。现有根目录 `lab/index.html` 是独立的过河送信示例，只展示规则和记忆差异，未连接 Kotlin 或 Jev。

**每次实验记录**　固定地图、模型和规则版本，记录场景、起始状态、干扰、原计划、每次观测与动作、覆盖原因、证据和最终状态。按层报告指标。

- 宏观统计独立验收通过数 / 全部可完成任务数、无证据报喜次数、资源越界次数、人工接管次数。要求主动暂停的用例单列。
- 中观统计每个技能的完成率、打断后恢复到中断前子目标的比例、同一失败重复次数和换路后成功率。
- 微观统计目标身份误判率、定位失锁时长、动作被规则覆盖的比例与原因，以及采帧到动作发出的 P50、P95 延迟。重点看不同设备和界面下的差异。

**验证范围**　已检查仓库资源，使用本地 JDK 17 和缓存的 Kotlin 1.9.23，在临时目录提取纯 JVM 逻辑运行 [ShizukuAutomationTest 第 602–1080 行](../app/src/test/java/com/teyvat/companion/ShizukuAutomationTest.kt#L602)的 5 个测试方法，覆盖路线与回放、视觉网络、屏幕分类、战斗与路由、64 维策略。5 个均通过。另做了上面的独立探针。项目完整 Gradle 测试未运行，未验证 Android 集成、实机性能或游戏内成功率。

**测试边界**　[《米哈游原神游戏使用许可及服务协议》](https://fastcdn.mihoyo.com/static-resource-v2/2026/11/06/af30530fba8d0e718fec7630aacccfc6_5312280646659390797.pdf)对模拟操作及未经许可的辅助软件有相关限制，第十九部分列举了自动拾取和自动完成任务。优先使用合成环境、获准使用的离线录屏和明确授权的测试环境。模型输入与回放不应含登录凭据、账号标识或私人聊天内容。
