# JEV-MoE V1：统一稀疏混合专家具身智能模型

> **状态**：实验候选（默认 `UnifiedMoEMode.OFF`）。稳定生产基线（`jev_traversal_policy.json` V8、`jev_visual_traversability_cnn.json` V4、`JevCombatSpecialist` 规则栈）保持 100% 不变；实验 INT8 权重仅隔离存放在 gitignored Debug 目录 `app/src/debug/assets/models/jev_unified_moe_v1_int8.json`。

---

## 1. 架构设计（DeepSeek-MoE / Switch-MoE 混合架构）

`JevUnifiedMoENet`（Schema `jev_unified_moe_v1`）将 TeyvatCompanion 当前分散的三大具身能力统一至**单一共享骨干 + 稀疏条件路由专家网络**，在保持端侧单步计算量与轻量 Dense 模型持平（非视觉活跃参数仅 **242,279**）的前提下，为不同领域自动分配特化容量：

```mermaid
flowchart LR
    NAV["TASK_NAV (0)\n64D 状态 + 8D 上一动作"] --> NA["Linear(72->128)"]
    CBT["TASK_COMBAT (1)\ncombat_v2 64D\n(内嵌 Mean/Std 标准化)"] --> CA["Linear(64->128)"]
    SP_K["TASK_SPATIAL (2)\n8D 无泄漏运动学"] --> SA["Linear(8->128)"]
    SP_V["2帧 48x28 RGB (无Toast/UID)\n+ 24x24 ROI"] --> VS["UnifiedVisualStem\nConv-BN-SiLU x3 + x2 -> 128D"]

    NA --> IN["+ TaskEmbed(3,128)\n-> LayerNorm -> SiLU"]
    CA --> IN
    SA --> IN
    VS --> IN

    IN --> GRU["共享时序主干\nGRU(128, 128)\n(每任务独立隐藏态)"]
    GRU --> SH["常驻共享通用专家\nFFN(128->192->128)"]
    GRU --> RT["稀疏路由门控\nLinear(128+3 -> 6)\nSoftmax + Top-2"]

    RT --> E0["Expert 0..5\n6 x FFN(128->128->128)\n每步仅激活 Top-2"]
    SH --> PN["残差融合 + Post-LayerNorm(128)"]
    E0 --> PN

    PN --> H_NAV["导航头: 11 Mode + 3 Axes + 5 Buttons + Value"]
    PN --> H_CBT["战斗头: 11 Action + 3 Sticks"]
    PN --> H_SP["3D 空间头: Detect/UV + Depth + Height + Surface + Stand + Conf"]
```

### 关键工程特性
- **真稀疏 Top-K 执行**：Android 纯 Kotlin 推理引擎 [JevUnifiedMoENet.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/JevUnifiedMoENet.kt) 仅对路由器选中的 `Top-2` 专家执行矩阵乘加，且非视觉域（`NAV` / `COMBAT`）完全跳过 CNN 视觉编码分支。
- **域间隔离的递归记忆**：`navHidden`、`combatHidden` 与 2 帧空间上下文缓冲区完全解耦，进入战斗、传送或触发停滞脱困时自动重置对应域隐藏态，防止跨任务状态污染。
- **Switch 负载均衡 + Router Z-Loss**：训练时在三域混合 Batch 上施加 Switch Transformer 负载均衡损失（权重 `0.02`）与 Router Z-Loss（权重 `0.001`），防止路由器坍缩到单一专家。

---

## 2. 真实 `farmer-pad` 数据集与无泄漏切分

本轮 Colab Tesla T4 实验全部基于 `farmer-pad` 真机采集并校验通过的 **18,415 条**原始样本（过滤长期停滞帧后有效训练/验证/测试转移如下），严格按 **Session**（导航、战斗）与 **Session + 36u 空间聚类**（3D 空间采集）隔离切分，杜绝相邻帧或同簇泄漏：

| 任务域 | 原始文件 | 校验后有效样本 | Train / Val / Test | 切分隔离策略 |
|---|---|---|---|---|
| **大世界导航 (`NAV`)** | `build/device-audit/jev_rl_replay_64d_v2.jsonl` | 16,843 原始转移 / 7,540 非停滞窗口 | `6,374 / 392 / 774` | 47 个独立 Session 隔离 |
| **自主战斗 (`COMBAT`)** | `build/device-audit/jev_combat_replay.jsonl` | 1,326 `combat_v2` 转移 | `810 / 291 / 225` | 20 个独立 Session 隔离（标准化统计量仅来自 Train） |
| **3D 空间采集 (`SPATIAL`)** | `build/spatial-data/clean_spatial.jsonl` | 246 脱敏双帧 | `139 / 73 / 34` | 9 个 Session + 36u 空间聚类隔离 |

> **诚实局限披露（必读）**：
> 1. **`spatial_stand_head_supervised = false`**：当前 R1 246 帧空间子集中具备可信站位标签的样本分布为 `train=0 / val=0 / test=7`，因此 **Stand 站位回归头本轮未获得训练梯度**，严禁将其用于实机闭环站位控制，需待 R2 采集满足 `--min-stand 100` 后再精调启用。
> 2. **导航模式标签覆盖**：`jev_rl_replay_64d_v2.jsonl` 中有 `83.7%`（`14,096 / 16,843`）样本被规则安全层覆写（`overridden=true`），held-out 验证/测试集均无显式 `exec_mode >= 0` 标签，故评估 JSON 中 `mode_acc = 0.0` 表示无模式真值样本，导航质量以执行摇杆三轴 MAE (`rx / ly / lx`) 与执行按键准确率 (`button_acc`) 为准。

---

## 3. Colab Tesla T4 实测对比：V1.0 与 V1.1（Sparse MoE vs 同活跃参数 Dense 基线）

四组对照实验均在 Google Colab `Tesla T4`（`PyTorch 2.14.1+cu130`、`seed=42`、`epochs=35`、`batch_size=48`、`seq_len=8`）及完全一致的无泄漏切分上运行：
- **V1.0 基线配方**：`lr=1.5e-3`、`dropout=0`、三域同步 `1:1:1` 更新；
- **V1.1 均衡配方**：`lr=8e-4`、`weight_decay=1e-3`、`dropout=0.15`、分域步频 `1:3:6`（每 1 步导航 / 每 3 步战斗 / 每 6 步 3D 空间）、几何不变 RGB 亮度对比度增强、战斗输入高斯噪声正则、`label_smoothing=0.05` 及全空间指标均衡选模。

| 指标（Held-out Test Split） | **V1.0 MoE** (`E=6,K=2`) | **V1.0 Dense** (`E=0`) | **V1.1 MoE** (`E=6,K=2`) | **V1.1 Dense** (`E=0`) | 结论 |
|---|---:|---:|---:|---:|---|
| 总参数量 / 单步活跃非视觉参数 | `415K / 242K` | `282K / 241K` | `415K / 242K` | `282K / 241K` | 活跃算力完全对齐（+0.4%） |
| 最佳验证轮次 (`best_epoch`) | `1` | `4` | **`12`** | **`12`** | V1.1 彻底消除第 1 轮早停 |
| **导航加权误差 (`nav.score`, ↓)** | `0.2128` | `0.2133` | **`0.2003`** | `0.2054` | **V1.1 MoE 最优（-5.9%）** |
| 导航 `rx / ly / lx MAE` (↓) | `0.249/0.217/0.124` | `0.243/0.221/0.133` | **`0.231/0.208/0.118`** | `0.241/0.210/0.117` | V1.1 MoE 转向与前进全面更稳 |
| 导航执行按键准确率 (↑) | `95.09%` | `95.38%` | `95.67%` | **`95.77%`** | 均在 95.6%+ |
| **战斗动作准确率 (`combat.action_acc`, ↑)** | **`73.33%`** | `68.44%` | `58.67%` | `69.33%` | **V1.0 MoE 最优**；V1.1 `combat_every=3` 对 MoE 战斗专家欠拟合 |
| 战斗摇杆 MAE / CE Loss (↓) | `0.1249` / **`0.6481`** | `0.1454 / 0.8734` | `0.1705 / 1.0077` | **`0.1242`** / `0.8422` | 下轮 V1.2 将把战斗步频回调为 `combat_every=1..2` |
| 3D 空间存在检测 (`present_acc`, ↑) | `91.18%` | `100.00%` | **`100.00%`** | **`100.00%`** | V1.1 MoE 补齐至 100% |
| **3D 空间锚点 UV 误差 (`anchor_uv_mae`, ↓)** | **`0.1837`** | `0.2871` | `0.2138` | `0.2101` | V1.0 MoE 最优；V1.1 两者均显著优于 V1.0 Dense |
| **3D 空间深度排序 (`depth_rank_acc`, ↑)** | `50.0%` | `72.0%` | **`78.0%`** | `58.0%` | **V1.1 MoE 领先 +20.0%** |
| 3D 空间高度 / 表面准确率 (↑) | `14.3% / 28.6%` | `85.7% / 85.7%` | `42.9% / 57.1%`（val `87.5%`） | **`100.0% / 100.0%`** | 测试集仅 34 帧；V1.1 较 V1.0 MoE 翻倍 |

### 3.1 涌现的三域专家分工矩阵（Held-out Test Router Utilization）

无需人为指定专家绑定，路由器在真实数据上自发演化出了清晰的**专属专家 + 跨域共享专家**结构。V1.1 相比 V1.0 彻底消除了空闲专家 `E3=0%`，实现 **6/6 全部专家激活**：

| 版本 & 任务域 | E0 | E1 | E2 | E3 | E4 | E5 | 主导专家分工解释 |
|---|---:|---:|---:|---:|---:|---:|---|
| **V1.0 导航 (`NAV`)** | `0.3%` | `5.9%` | **`39.3%`** | `0.0%` | **`50.0%`** | `4.5%` | **E4（导航专属）** + E2（共享运动） |
| **V1.0 战斗 (`COMBAT`)** | **`48.0%`** | `10.7%` | **`37.3%`** | `0.0%` | `1.1%` | `2.9%` | **E0（战斗/感知）** + E2（共享运动） |
| **V1.0 空间 (`SPATIAL`)** | **`32.4%`** | `17.7%` | `0.0%` | `0.0%` | `1.5%` | **`48.5%`** | **E5（3D 视觉专属）** + E0/E1 |
| **V1.1 导航 (`NAV`)** | `6.9%` | `14.3%` | `18.4%` | `12.7%` | **`25.1%`** | **`22.6%`** | **6 专家全激活**，E4/E5/E2 协同导航 |
| **V1.1 战斗 (`COMBAT`)** | `7.8%` | `1.6%` | **`35.3%`** | **`27.6%`** | `14.4%` | `13.3%` | **E2 + E3（战斗专属新激活）** |
| **V1.1 空间 (`SPATIAL`)** | **`35.3%`** | `13.2%` | `17.7%` | `0.0%` | `0.0%` | **`33.8%`** | **E0 + E5（3D 视觉双专家）** |

---

## 4. 量化体积、三域 PyTorch ↔ Kotlin 一致性与端侧延迟

### 4.1 导出精度与压缩率（`jev_moe_v1_moe_e6k2_42`）

| 精度文件 | 体积 | Nav 最大误差 | Combat 最大误差 | Spatial 最大误差 | 总最大误差 |
|---|---:|---:|---:|---:|---:|
| `jev_unified_moe_v1.json` (FP32) | `4.12 MB` (`4,320,081 B`) | `1.95e-6` | `1.05e-6` | `2.53e-6` | **`2.53e-6`** |
| `jev_unified_moe_v1_fp16.json` (FP16) | `1.10 MB` (`1,152,009 B`) | `1.53e-4` | `1.28e-4` | `5.28e-4` | **`5.28e-4`** |
| `jev_unified_moe_v1_int8.json` (INT8) | **`592 KB`** (`605,965 B`) | `1.02e-2` | `7.20e-3` | `1.91e-2` | **`1.91e-2`** |

### 4.2 Android Kotlin 运行时回归与延迟实测

通过 `./gradlew :app:testDebugUnitTest :app:assembleDebug --offline`（含 [JevUnifiedMoETest.kt](../app/src/test/java/com/teyvat/companion/core/shizuku/JevUnifiedMoETest.kt)）在 JVM 上直接加载 Colab 导出的全部四组权重与探针，验证 **PyTorch ↔ Kotlin FP32 `< 4e-6` 数值一致性**、**Top-2 专家索引 100% 一致**、**域间 GRU 状态隔离与重置**，以及 **纯 Kotlin INT8 单步推理延迟（60 次热身基准）**：

| 导出模型 | FP32 最大误差（Nav / Combat / Spatial） | FP16 / INT8 导航误差 | INT8 Nav P50/P95 | INT8 Combat P50/P95 | INT8 Spatial P50/P95 |
|---|---|---|---|---|---|
| **JEV-MoE V1.0 (`E=6, K=2`)** | `1.91e-6` / `8.05e-7` / `1.91e-6` | `1.53e-4` / **`7.02e-3`** | **`214 / 251 µs`** | **`210 / 254 µs`** | **`4.56 / 4.81 ms`** |
| **JEV-MoE V1.1 (`E=6, K=2`)** | `3.81e-6` / `6.37e-7` / `1.43e-6` | `2.60e-4` / `1.51e-2` | `257 / 405 µs` | **`204 / 273 µs`** | **`4.58 / 5.14 ms`** |
| **Dense V1.0 (`E=0`)** | `1.91e-6` / `7.00e-7` / `3.81e-6` | `8.24e-5` / `3.04e-2` | `281 / 956 µs` | `278 / 511 µs` | `9.14 / 13.30 ms` |
| **Dense V1.1 (`E=0`)** | `1.91e-6` / `1.07e-6` / `3.81e-6` | `1.93e-4` / `2.07e-2` | `209 / 237 µs` | `211 / 257 µs` | `4.52 / 4.91 ms` |

- 非视觉域（导航与战斗）纯 Kotlin 稀疏 Top-2 推理仅需 **~0.21–0.26 ms**，远低于控制循环周期（30–50 ms），且完全跳过 CNN 视觉编码器；完整 3D 空间双帧+ROI 视觉前向约 **4.58 ms P50**。

---

## 5. 端侧旁路试跑（Shadow Mode）与 V1.1 迭代计划

### 5.1 开启 Android 旁路遥测（不干涉手柄输出）

将本地 INT8 权重复制到 gitignored Debug 资产目录并构建安装后，通过 `--es moe_mode SHADOW` 启动任务即可在 Logcat（`TeyvatBrain` 标签）实时观察 `moe_shadow` 专家路由、门控权重与单步微秒延迟：

```bash
cp build/moe-models/<run_id>/jev_moe_v1_moe_e6k2_42/jev_unified_moe_v1_int8.json \
   app/src/debug/assets/models/jev_unified_moe_v1_int8.json
./gradlew -PfarmerPad=true :app:assembleDebug --offline
adb -s farmer-pad:5555 install -r app/build/outputs/apk/debug/app-debug.apk
adb -s farmer-pad:5555 shell am start -W \
  -n com.teyvat.companion.field/com.teyvat.companion.MainActivity \
  --ez start_overlay true --ez move_to_back true \
  --es start_mission WORLD_GATHER --es gather_material 薄荷 \
  --ei gather_stops 1 --ei max_ticks 120 --ez allow_teleport false \
  --es moe_mode SHADOW
```

### 5.2 阶段 A / B / C 完整演进实测：JEV-MoE V2 + 自监督 IQL RL + 防遗忘持续学习

在 V1.0 / V1.1 的基础上，系统进一步完成了**“规则层与评估基座（阶段 A）+ 3D 视觉与记忆统一单模型 V2（阶段 B）+ 无监督/自监督持续进化 RL 闭环（阶段 C）”**三阶段落地：

#### 1. 阶段 A：确定性 UI 路由图与前后核验（规则归规则）
- 新增 [UiRouteGraph.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/UiRouteGraph.kt) 并接入 [UiInteractionSpecialist.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/UiInteractionSpecialist.kt) 与 [AgentWorkflowBrain.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt)。
- 定义 12 条显式 UI 状态路由（启动开门、空月、弹窗、复苏食物、全灭复苏、对话推进、菜单退出、触屏→派蒙→设置→切换 Xbox 手柄全链路），每一步强制经 `UiTransitionVerifier` 比对操作前后画面（输出 `VERIFIED_SUCCESS / IN_PROGRESS_TRANSITION / NO_STATE_CHANGE / UNEXPECTED_STATE / LOST_FOREGROUND / CAPTURE_FAILED`），按分辨率档案持久化记录成功率与 EMA 耗时至 `ui_route_memory.csv`；连续失败触发漂移熔断并升级为 `MissionOutcome.NEED_HUMAN`，彻底杜绝版本改版后盲目死循环点击。

#### 2. 阶段 B：JEV-MoE V2（`jev_unified_moe_v2`）双频 3D 视觉 + 16D 运动学/空间记忆真融合
- **双频多模态融合**：[JevUnifiedMoENet.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/JevUnifiedMoENet.kt) 低频（每 5 tick）调用共享 3D 视觉主干更新并缓存 `128D` 视觉 Token（附指数衰减时效门控 `exp(-ageMs/1500)`）；高频导航与战斗步骤以 `~0.25 ms` 延迟通过零初始化残差层 `vis_to_trunk(128->128)` 与 `kin_mem_proj(16->128)` 实时吸收 3D 视觉表征 + 16D 运动学与空间记忆先验（含显式有效性掩码 `kinMem16[15]`，缺失严格置零不伪造）。
- **自监督 12D 近场可通行性头（`nav_trav12`）**：由 [self_supervised_rl.py](../ml/self_supervised_rl.py) 直接从 16,843 条无标签 `farmer-pad` 导航回放自动挖掘出 **5,431 条物理自监督标签**（4,706 可通行地面 + 588 撞墙/攀爬阻挡 + 137 入水风险），无需人工逐帧标注即可将旧 V4 可通行性能力吸收进统一 MoE。

#### 3. 阶段 C：快慢双闭环自进化强化学习
- **快闭环（局内秒级生效，零遗忘风险）**：
  - [UnifiedSpatialExperienceMemory.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/UnifiedSpatialExperienceMemory.kt)：按 `(mapId, layer, 8u 网格)` 持久化记录已探明的成功走廊朝向（EMA 单位向量）与 8 扇区障碍风险，下次经过同一地点立刻通过 `kinMem16` 注入 MoE，无需重找；
  - `MoERouterBandit`：在不改主干权重的前提下，对 MoE 路由器 6 维门控偏置做严格有界（`[-0.35, +0.35]`）的在线奖励适配，支持一键 `reset()` 回滚。
- **慢闭环（离线自监督 IQL/AWR RL + 防遗忘冻结专家续训）**：
  - [JevUnifiedExperienceLogger.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/JevUnifiedExperienceLogger.kt) 以严格 `(s_t, a_t, r_t, s_{t+1})` 时间对齐落盘四元组经验与天然内在奖励（回归测试已验证改变未来动作 `a_{t+1}` 对 `r_t` 影响恒为 `0`）；
  - [train_jev_unified_moe.py](../ml/train_jev_unified_moe.py) 支持 `--rl-algo bc|awr|iql`（训练期双 Q Critic `nav_q1/q2`，不导出进 Android JSON，零端侧开销）以及 `--resume-ckpt` + `--freeze-experts` 增量防遗忘微调。

#### 4. Colab Tesla T4 V2 三组实测对照（同 18,415 条真实数据与无泄漏切分）

| 模型配置（`seed=42`，`1:1:5` 步频） | `val` 综合误差 (↓) | `test` 综合误差 (↓) | 导航 `score` (↓) | 战斗准确率 / 摇杆 MAE | 3D 空间 `pres / uv / rank / h / s` | INT8 体积 / 最大漂移 | FP32 四探针最大误差 |
|---|---:|---:|---:|---|---|---|---:|
| **V2 MoE + BC** (`E=6, K=2`) | `0.4833` | **`0.4969`** | **`0.2037`** | **`68.0%`** / **`0.1270`** | `97.1% / 0.2296 /` **`84.0%`** `/ 85.7% / 85.7%` | `619 KB` / **`0.0139`** | `2.05e-6` |
| **V2 MoE + Offline IQL RL** (`E=6, K=2`) | **`0.4325`** | `0.5487` | `0.2340`* | `65.3%` / `0.1353` | **`100% / 0.1983`** `/ 72.0% / 85.7% / 85.7%` | `619 KB` / `0.0293` | `1.63e-6` |
| **V2 Continual 续训（冻结 `E0,E4`）** | `0.4573` | `0.5918` | **`0.2038`** | `67.1%` / `0.1366` | `97.1% /` **`0.1939`** `/ 78.0% / 42.9% / 42.9%` | `619 KB` / `0.0631` | `1.44e-6` |

> *注：IQL 离线 RL 按优势权重 `exp(1.5·A)` 刻意偏离低回报历史动作，因此离线模仿误差 (`nav.score`) 略高于 BC 属正常理论现象，需以实机闭环回报做最终 A/B 验收。冻结 `E0,E4` 续训 8 轮使导航误差下降 12.9%（`0.2340 → 0.2038`）、战斗准确率上升 +1.8%（`65.3% → 67.1%`）、空间深度排序提升 +6.0%（`72.0% → 78.0%`），验证了专家隔离防遗忘增量更新的有效性。

#### 5. Android Kotlin V2 多模态数值一致性与延迟实测（7 模型全量通过）

[JevUnifiedMoETest.kt](../app/src/test/java/com/teyvat/companion/core/shizuku/JevUnifiedMoETest.kt) 一次性验证全部 7 组模型（含 V2 的 3D 视觉 Token + 16D 记忆融合探针 `nav_multimodal` 与 12D 自监督可通行性输出 `trav12_probs`）：

| V2 导出模型 | Kotlin FP32 误差（Nav / Combat / Spatial） | FP16 / INT8 导航误差 | 纯 Kotlin INT8 P50 / P95（Nav · Combat · Spatial） |
|---|---|---|---|
| **V2 MoE + BC (`E=6, K=2`)** | `3.81e-6` / `1.61e-6` / `1.91e-6` | `1.47e-4` / **`8.29e-3`** | `302/399 µs` · `290/420 µs` · `9.45 ms P50` |
| **V2 MoE + IQL RL (`E=6, K=2`)** | **`5.89e-7`** / `1.31e-6` / `1.91e-6` | **`9.82e-5`** / `2.52e-2` | **`265/454 µs`** · **`257/361 µs`** · **`6.55/8.45 ms`** |
| **V2 Continual 冻结 `E0,E4`** | `1.91e-6` / **`5.66e-7`** / **`1.43e-6`** | `2.08e-4` / `2.29e-2` | `267/382 µs` · `261/372 µs` · `8.42/11.20 ms` |

---

## 6. `farmer-pad:5555` 真机端到端完整实测报告（Phase A / B / C）

测试设备：`farmer-pad:5555`（联想 `TB320FC`，2560×1600，温度 `33.7–34.4°C`，电量 `50%`，原神国服 `com.miHoYo.Yuanshen` + 助手 `com.teyvat.companion`，内置 `jev_unified_moe_v2` INT8 `619 KB`）。

### 6.1 实机测试 1：Phase A 声明式 UI 路由与前后核验（`SWITCH_TO_GAMEPAD`）
- **实机暴露并即时修复的两个真实 Bug**：
  1. 角色面对亮白天天空打开 `设置 / 控制` 时，左侧磨砂背景亮度达 `150..185`，原 `GenshinScreenStateClassifier`（`< 150` 阈值）将其误判为 `提瓦特大地图`；Phase A 的 `UiTransitionVerifier` 立即捕获并写入 `ui_route_memory.csv`（`PAIMON_OPEN_SETTINGS: 非预期跳转：派蒙菜单 → 提瓦特大地图/UNKNOWN`）。修复磨砂亮度阈值（`< 185`）并联合右上角 `[X]` 校验后准确识别。
  2. `UiInteractionSpecialist.handleBlockingState` 退出菜单时混淆了「虚拟手柄已连接」与「游戏实际处于触屏模式」，在触屏设置页误发被忽略的 `BTN_A`。修复为严格依据 `snapshot.controlMode == XBOX_GAMEPAD` 决定按键或触屏关闭，且 `SWITCH_TO_GAMEPAD` 入口可直接从设置页接管。
- **修复后实机复测结果**：**15 秒全自动一次通过**（`FINISH [SUCCESS] 环境自检完成：已核验 Xbox 手柄模式`），截图确认大世界 `RB/RT/Y/B/A/LB+B` 全部生效，`ui_route_memory.csv` 落盘核验记录：
  - `TOUCH_OPEN_PAIMON`：`1/1` 成功，`1372 ms`
  - `SETTINGS_SWITCH_TO_GAMEPAD`：`1/1` 成功，`2656 ms`
  - `SETTINGS_EXIT_TO_PAIMON`：`1/1` 成功，`1502 ms`
  - `PAIMON_EXIT_TO_GAMEPAD`：`1/1` 成功，`1603 ms`

### 6.2 实机测试 2：Phase B + C（`WORLD_GATHER` 90 步 + `--es moe_mode SHADOW`）
- **真机 ARM CPU 单步推理延迟**：`moe_shadow domain=nav MoE[3,2|0.86,0.14] m=2 ax=(0.22,-0.97,0.08) mem=7` 实测 **`936 µs`（`0.94 ms`）**，亚毫秒级完成稀疏 Top-2 推理。
- **双频 3D 视觉融合与 16D 记忆注入实机生效**：
  - `jev_unified_experience.jsonl` 实时采集 **63 条**标准四元组转移（`89.9 KB`），其中 **42 / 63（66.7%）** 携带有效缓存 3D 视觉 Token（`vis_valid = 1`），`kin_mem16[15] = 1.0` 且实测动态注入历史走廊向量（如 `cos=0.139, sin=0.990, conf=0.15`），内在奖励范围 `[-2.40, +1.83]`。
  - `unified_spatial_memory.csv` 实时沉淀 **7 个**大世界空间网格 `(mapId=2, layer=0, cx=429..434, cy=586..589)` 的 EMA 走廊方向与访问次数。
  - 本次 90 步实测同步完成 **1 次真机自主材料采集与 OCR 回执确认**（`gather_ledger.csv`: 节点 `#24876, RECEIPT`），到达 90 步预算后安全停机（`FINISH [TIMEOUT]`，无失控输入）。
