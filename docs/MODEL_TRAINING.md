# 模型训练工程与离线流水线 (`MODEL_TRAINING`)

源码目录：`ml/`

## 1. 训练工程组成

| 文件 | 依赖 | 用途 |
|---|---|---|
| `ml/data_validator.py` | Python 标准库 | JSONL 经验校验、清洗与 Episode 切分 |
| `ml/reward_engine.py` | Python 标准库 | Kotlin `computeTransitionReward` 的严格 Python 镜像与无泄漏自测 |
| `ml/eval_parity.py` | Python 标准库 | 现役 Android JSON 权重前向推理与 Python↔Kotlin 数值一致性校验 |
| `ml/train_jev_v9_temporal.py` | PyTorch + NumPy | Jev V9 时序策略离线训练（`GRU` / `TCN` / `MLP` × `BC` / `IQL` / `AWR` / `CQL`） |
| `ml/train_tiny_cnn_v5.py` | PyTorch + Pillow | Tiny-CNN V5 多帧 2D 可通行性与置信度校准训练框架 |
| `ml/requirements.txt` | — | 训练环境依赖清单 |

## 2. 现有已授权离线回放数据体检结果（实测）

运行 `python3 ml/data_validator.py` 对本机已有历史授权采集回放的实际体检输出：

| 数据集 | 总行数 | 有效转移 | 畸形/NaN/时序错 | 状态维度 | 平均奖励 | 奖励范围 | 备注 |
|---|---:|---:|---:|---|---:|---|---|
| `jev_rl_replay_64d_live.jsonl` | 1,060 | 1,060 | 0 / 0 / 0 | 64D (100%) | -2.1944 | `[-10.751, +3.231]` | 旧格式（无 `session`/`terminated` 字段，需用新 `JevRlReplayLogger` 采集新数据） |
| `jev_rl_replay_44d_full.jsonl` | 30,810 | 30,810 | 0 / 0 / 0 | 44D (100%) | -0.6441 | `[-11.537, +4.200]` | 44D 历史经验，用于预训练/基线对照 |

## 3. Python ↔ Android Kotlin 推理一致性实测 (`ml/eval_parity.py` vs `AgentSystemTest`)

在 `app/src/main/assets/models/jev_traversal_policy.json`（`jev-v8.0-rl-64d-iql-awr-wall-stamina-loop`, `inDim=64, dim=192`）上的 3 组黄金探针向量：

| 探针场景 | Python `mode` | Python `rx` | Python `ly` | Python `V(s)` | Android JVM 误差 |
|---|---:|---:|---:|---:|---|
| `open_road`（开阔主路） | 0 (巡航直跑) | `+0.035750` | `-0.938865` | `+9.785416` | `< 1e-4` (通过 ✓) |
| `close_dead_wall`（近距死墙） | 1 (左绕避障) | `+0.209929` | `+0.628246` | `+8.586634` | `< 1e-4` (通过 ✓) |
| `low_stamina_water`（低体力水域） | 0 (拒冲刺) | `-0.000489` | `-0.879841` | `-6.819189` | `< 1e-4` (通过 ✓) |

## 4. 候选模型准入与回滚规范

- 训练脚本**禁止直接覆盖** `app/src/main/assets/models/` 下的生产权重；候选产物固定输出至 `ml/artifacts/`。
- 新候选模型必须同时满足：(1) Python↔Kotlin 数值误差 `< 1e-4`；(2) 在相同种子与预算下的 `EvaluationLab` 6 策略基准中综合指标优于基线且零虚假完成；(3) 全量 JVM 单元测试通过，方可人工替换上线；原权重保留版本备份以便秒级回滚。
- **当前环境说明**：本开发机未安装本地 PyTorch / CUDA GPU，因此 `Jev V9 Temporal` 与 `Tiny-CNN V5` 标记为 **待在 Colab/GPU 训练（Ready-to-Train）**，未编造任何未实测的 V9/V5 训练精度或收益数字。
