# 离线智能体测试空间与决策实验室 (`EVALUATION_LAB`)

源码：`core/agent/EvaluationLab.kt`、`core/agent/AgentLabController.kt`、`ui/agent/AgentLabDialog.kt`

当前结果与复现命令见[多种子回归报告](PERFORMANCE_REPORT.md)。真实游戏截图另走[只读画面验证](PROJECT_GUIDE.md#设备画面回归)。

## 1. 三种纯离线运行模式（零实机账号接触）

1. **Synthetic Environment（合成仿真环境）**：可重置、可设随机种子、可自由开关 14 项异常注入的 2.5D 物理仿真世界，动作 `(lx, ly, rx, rt, buttonsMask)` 真实驱动位置、朝向、体力、血量、墙壁碰撞、水域惩罚与交互回执。
2. **Replay Environment（离线轨迹回放）**：对 64 维 JSONL 执行审计，界面自回放直接使用当前轨迹中相邻两帧的策略输入，通过 `JevRlReplayLogger.validateReplayLines` 审计数据完整性，并在真实 `JevTraversalPolicy` 上重放计算模式一致率、转向 MAE 与推理延迟。界面与报告均明确声明：**离线回放只能验证既有轨迹上的模型决策一致性，不能直接证明未执行动作在真实环境中的反事实转移效果**。
3. **Mock Environment（模拟执行器）**：`MockAgentExecutor` 完整实现 `ShizukuExecutor` 接口，完全隔离 Android 系统服务、ADB 与真实游戏客户端。

## 2. 首条端到端标志性测试任务

> **“从风起地出发，在规定时间内新增 3 份风车菊”**（`LabScenarioPreset.WINDRISE_ASTER_E2E`，起始坐标 `(516.5, 404.0)`）

默认同时注入全部 9 类真实世界异常：
1. **两个相邻同类型目标**：`node_aster_1 (564.0, 418.5)` 与 `node_aster_2 (573.2, 422.0)`，间距仅 `9.8u`（小于旧版 `18u / 28u` 到达半径）
2. **一个已采集空点**：`node_aster_empty (545.5, 412.5, depleted=true)`
3. **一个非目标干扰物**：`node_mint_distractor (554.0, 415.5, label="薄荷")`
4. **一次低血量战斗中断**：第 14 步触发敌方仇恨且 HP 跌至 22%，触发 `SurvivalSkill` 抢占与暂停栈恢复
5. **一次导航障碍受阻**：`obs_windrise_ruin_wall (535.0, 409.5, r=6.2u)` 拦截直线路径
6. **一次交互回执延迟**：首个风车菊交互后延迟 2 步才返回回执，`OutcomeVerifier` 停留在 `VERIFY_RESULT` 等待核验
7. **一次重复回执**：第二个风车菊在相邻两步重复推送相同 `receiptId`，验证幂等去重不重复计数
8. **一次定位丢失**：第 24 步定位置信度骤降至 `0.21` 且状态降级为 `PREDICTED`，触发 `FailureReflection -> RELOCALIZE`
9. **第 3 份有效目标**：`node_aster_3 (592.0, 428.0)` 完成 3/3 实证闭环

## 3. 完整四类测试场景预设

- **微观操作**：`MICRO_WALL_AND_WATER`、`MICRO_CLIFF_AND_LOOP`
- **中观技能**：`MESO_COMBAT_PREEMPT_RESUME`、`MESO_UNKNOWN_UI_AND_DELAY`
- **宏观任务**：`MACRO_MULTI_GOAL_REPLAN`
- **综合压力**：`STRESS_FULL_CHAOS`（采帧失败 + 定位失锁 + 未知界面 + 并发租约抢占）

## 4. Compose 可视化决策实验室入口

用户可在 App 内通过以下两个无侵入入口一键打开 `AgentLabDialog`（无需连接 Shizuku）：
1. **「我的」页面 (`AccountScreen.kt`)** →「决策实验室」按钮
2. **「Shizuku 自动化中枢」(`ShizukuAutomationDialog.kt`)** → 顶部「打开智能体决策实验室」卡片

界面 100% 展示真实模型计算与仿真结果（无静态假数据），支持单步执行、运行/暂停、整局快跑、重置、场景切换、随机种子、10 项异常注入开关、6 策略 A/B 对比、离线回放审计与 JSON 报告导出。
