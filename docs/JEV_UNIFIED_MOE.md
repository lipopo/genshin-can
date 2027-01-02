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

### 5.2 基于 V1.0 / V1.1 实测结果的 V1.2 下一轮改进项
1. **调优战斗专家更新频率（`combat_every=1..2`）**：V1.1 的 `1:3:6` 步频成功将 MoE 导航误差降至 `0.2003`、深度排序拉升至 `78.0%`、消除空闲专家，但 `combat_every=3` 叠加 `dropout=0.15` 使 MoE 战斗准确率低于 V1.0（`58.7%` vs `73.3%`）。V1.2 将采用 `1:1:4` 或 **分域独立学习率 + 仅空间视觉加增强**，兼得 V1.0 战斗精度与 V1.1 导航/深度优势。
2. **补齐 R2 空间站位与真实采集数据**：在 `farmer-pad` 上采集 ≥100 条可信 `stand` 监督样本后，重新训练并解锁 `spatial_stand_head_supervised = true`。
3. **接入第四域（V5 视觉航点 85-way 头）**：将方向引导 2D 视觉航点并入统一 MoE 架构，彻底消除多模型独立驻留内存开销。
4. **实机闭环 A/B 验收**：当前结果均为离线 held-out 测试集与端侧单步数值/延迟验证，严禁直接替代生产权重；须先完成 `SHADOW` 实机对比、无回归后再设计受控 `ACTIVE` 灰度开关。
