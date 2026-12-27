# 决策系统的分层与执行边界

## 宏观层决定任务和终止条件

[MacroPlanner](../app/src/main/java/com/teyvat/companion/core/agent/MacroPlanner.kt)负责生成与验证任务计划，任务有能力约束、前置条件和预算。实验室的采集任务必须以核验增量为终点。在真机上，[AgentWorkflowBrain](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt)从固定任务类型启动，按屏幕状态路由。它尚未直接执行完整的宏观任务图。

单纯导航以定位距离为证据，预算耗尽、授权不足、不可达、取消与到达分别记录。日常流程中的抵达只说明跑图阶段抵达，无法据此证明奖励已经入账。若把目标扩展到道具采集，需要为该入口接入独立的库存增量或去重回执。

## 中观层决定当前由哪个技能接管

[SkillSystem](../app/src/main/java/com/teyvat/companion/core/agent/SkillSystem.kt)处理任务阶段、战斗与生存、定位丢失、恢复和中断栈。[OutcomeVerifier](../app/src/main/java/com/teyvat/companion/core/agent/OutcomeVerifier.kt)区分抵达区域、搜索、识别、靠近、交互、核验与完成。现有实验室使用这一整套技能分发。真机工作流仍使用 WorkflowBrainRouter 与专项执行器。

仿真中高重访密度需要同时满足近期位移不足，才触发宏观导航脱困。采集点附近主动搜索不触发这条规则。控制权冲突、未知界面和掉帧应先停手，再检查新的状态。脱困后依据当前目标恢复或切换技能，避免反复堆积中断记录。

## 微观层从画面得出动作

| 入口 | 可用观测 | 执行特点 |
|---|---|---|
| 工作流 | 状态分类、64 维特征、可选视觉网络、定位和地形网格 | 直达目标或绕行，未取得有效位置或定位过旧时暂停跑图 |
| 定点导航 | 路径、航点、估计位置、小地图和画面 | 有局部交互与重定位逻辑，仍会使用里程推算 |
| 自由探索 | 当前画面和朝向 | 伪目标在前方，不提供真实到达标签 |
| 决策实验室 | 合成几何、模拟任务与回执 | 每帧计算一次导航决定，技能复用该决定，模拟执行器与真机隔离 |

三个自主跑图入口都使用 [UnifiedNavigationCore](../app/src/main/java/com/teyvat/companion/core/agent/UnifiedNavigationCore.kt)。原始模式和摇杆建议先经过地形、体力、姿态、锁航和短程绕行规则，再交给执行器。上层仍决定目标、脉冲和必要的交互。输入不同，动作可能不同。

[SessionGamepad](../app/src/main/java/com/teyvat/companion/core/shizuku/SessionGamepad.kt)串行化自主手柄写入。每次发送时核对当前租约、前台、手柄连接与画面，再调用 [ActionGate](../app/src/main/java/com/teyvat/companion/core/agent/ActionGate.kt)。旧任务结束时不能复位新任务。该边界尚未统一覆盖所有触屏步骤、地图操作与独立演示。

## 评估和演进

从[项目指南](PROJECT_GUIDE.md)复现构建、[实验室](EVALUATION_LAB.md)和真机截图对照。先用[回归报告](PERFORMANCE_REPORT.md)定位失败属于目标、技能还是动作，再进入[训练指南](MODEL_TRAINING.md)。近期重点是收集新格式、多场景、可核验的连续轨迹。Web 或云端模型规划如需接入，应让它提出有限的目标与约束，保留本地能力校验、执行门禁和人工停止。
