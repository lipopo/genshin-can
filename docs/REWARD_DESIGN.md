# 强化学习奖励设计与时间归因修复 (`REWARD_DESIGN`)

源码：`app/src/main/java/com/teyvat/companion/core/shizuku/JevRlReplayLogger.kt` 与 `ml/reward_engine.py`

## 1. P0-2 时间归因缺陷根因与彻底修复

在旧实现中，第 `t+1` 步调用 `recordStep` 时，将本步新选择的动作 `a_{t+1}`（转向抖动、按键、冲刺）直接用于计算写入上一条经验 `(s_t, a_t, r_t, s_{t+1})` 的奖励 `r_t`，导致离线实验中仅修改未来动作 `a_{t+1}` 即可使历史奖励从 `-2.05` 突变为 `0`。

新版严格实现标准 MDP 转移元组：
`(s_t, a_t, r_t, s_{t+1}, terminated, truncated)`

关键工程保证：
1. **零未来动作泄漏**：`computeTransitionReward(...)` 的函数签名仅接收 `(prevFeatures, prevAction, prevPrevExecRx, prevDistToGoal, prevHpRatio, nextPos, nextDistToGoal, nextFeatures, terrainGrid)`，在编译期即杜绝 `a_{t+1}` 介入 `r_t` 计算（已由 `AgentSystemTest.p0_rlRewardTemporalAttributionImmuneToFutureActionMutation` 与 `ml/reward_engine.py` 双端验证）。
2. **原始动作与仲裁动作分离记录**：每条 JSONL 转移同时保存 `raw_rx / raw_ly / raw_lx / raw_mask / m`（策略原始输出）与 `rx / ly / lx / mask`（规则/门禁后实际执行动作）、`overridden`、`dur_ms`、`ts / ts2`。
3. **终止与截断明确分离**：严格区分 `terminated`（自然完成）与 `truncated`（超时截断 / 人工取消 / 环境异常），并在 `try/finally` 中调用 `finishEpisode(...)` 可靠落盘最后一条转移与幂等关闭流。
4. **跨任务/跨专家边界隔离**：`sessionId` 或 `specialistId` 变更时重置待定转移，严禁拼接无关轨迹。

## 2. 多目标拆分奖励 (`RewardBreakdown`)

| 分量 | 设计目的 | 避免的奖励投机 |
|---|---|---|
| `progressReward` | 沿规划航点/目标有效距离推进奖励（截断于 `[-1.5, +2.2]`） | 防止瞬移/跳变产生异常梯度 |
| `terrainReward` | 主路/安全地形通行正向激励 | 防止无意义绕进水域或乱撞野地 |
| `survivalReward` | 掉血惩罚与生存保持 | 防止低血贪拾取或硬扛伤害 |
| `hazardPenalty` | 低体力下水、低体力攀爬、面对死墙硬推、受阻停滞惩罚 | 直接抑制撞墙/淹死/卡死 |
| `smoothnessPenalty` | 基于 `|a_t.rx - a_{t-1}.rx|` 的转向抖动惩罚 | 消除 S 型高频摇晃 |
| `loopPenalty` | 基于局部回访密度的重复访问惩罚 | 抑制原地转圈 |
| `completionBonus` | 仅当 `OutcomeVerifier` 实证核验目标完成时发放（+6.0 / +3.0 per verified delta） | 防止“只跑近不核验”刷局部奖励 |
| `safetyViolationPenalty` | 触发 `ActionGate` 安全拦截时扣除 `-1.5` | 惩罚越权、过期或非法界面动作 |

## 3. 数据完整性校验器

- Kotlin 端：`JevRlReplayLogger.validateReplayFile(File)` / `validateReplayLines(List<String>)`
- Python 端：`ml/data_validator.py`（零第三方依赖）

校验项涵盖：JSON 合法性、`s`/`s2` 维度一致性、`NaN/Inf` 数值检测、时间戳单调递增检测、`terminated && truncated` 矛盾检测、动作范围告警与自动按会话/时间间隔切分 Episode。
