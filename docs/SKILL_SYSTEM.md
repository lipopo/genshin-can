# 中观可组合技能系统 (`SKILL_SYSTEM`)

源码：`app/src/main/java/com/teyvat/companion/core/agent/SkillSystem.kt`

## 1. 统一技能契约 (`AgentSkill`)

所有中观专家统一抽象为具备完整生命周期的 `AgentSkill` 接口：

- 元信息：`skillId`、`expectedObservation`、`timeoutMs`、`retryPolicy`、`parameters`
- 状态判定：`checkPreconditions`、`isSuccess`、`isFailure`
- 生命周期：`start`、`tick`、`interrupt`（返回 `InterruptedSkillFrame` 压栈）、`resume`（从暂停栈恢复现场）、`cancel`、`recover`、`lastResult`

## 2. 11 类核心技能库

1. `NavigationSkill` — 委派 `UnifiedNavigationCore` 执行区域级导航与避障
2. `ExplorationSkill` — 未探索扇区扫描发现新目标线索
3. `TargetSearchSkill` — 抵达区域后执行局部螺旋搜索并登记已搜区域
4. `TargetIdentificationSkill` — 核验目标节点身份并避障精准贴近至可交互半径
5. `InteractionSkill` — 触发 `[X]` 交互采集并通知 `OutcomeVerifier.markInteractDispatched`
6. `CombatSkill` — 复用 `JevCombatSpecialist` 执行四角色 Q/E/盾/闪避战斗
7. `SurvivalSkill` — 残血闪避/切盾/撤离或停步回体
8. `DialogueSkill` — 安全推进已确认的 NPC 对话界面
9. `PuzzleSkill` — 机关解谜交互框架（预留专项策略扩展）
10. `RecoverySkill` — 接入 `FailureReflection` 与 `EpisodicMemory` 失败次数记录，**同一位置同一方向连续失败时自动切换策略分支**，禁止机械重复撞墙
11. `VerificationSkill` — 静默等待延迟回执与背包增量核验

## 3. 优先级抢占与暂停恢复栈 (`SkillManager`)

`SkillManager.dispatchTick` 按如下全局不变量调度并支持无缝中断恢复：

1. **全局生存优先**：战斗中 HP < 30% → 抢占当前技能并压入 `EpisodicMemory.pauseStack` → 激活 `SurvivalSkill`
2. **已知对话拦截**：`DIALOG_NPC` → 激活 `DialogueSkill`
3. **定位失锁 / 物理受阻 / 导航环路**：位置不可信、`isFlowBlocked`、或 `REACH_REGION` 阶段回访密度 `>= 0.70` → 激活 `RecoverySkill`（注：近距目标搜索与验证阶段不误触发导航环路拦截）
4. **健康血量战斗接管**：`combatEngaged` → 抢占压栈 → `CombatSkill`
5. **7 阶段目标获取流水线**：依 `OutcomeVerifier.stage` 依次流转 `Navigation -> TargetSearch -> TargetIdentification -> Interaction -> Verification`

当高优先级抢占技能（如 `Survival` / `Combat` / `Recovery`）返回 `SUCCEEDED` 时，`SkillManager` 自动记录 `LongTermMemoryStore` 技能统计并从 `pauseStack` 弹出并 `resume` 原先被打断的技能，实现“搜索中被怪打断 → 生存脱险 → 恢复原搜索阶段”的完整闭环。
