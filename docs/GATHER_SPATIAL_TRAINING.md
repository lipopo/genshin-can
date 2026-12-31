# JEV Spatial Gather V1 模型训练与量化报告（GATHER_SPATIAL_TRAINING）

**状态**：训练管线已实现 · 已在 Google Colab Tesla T4 GPU 完成 4 组消融实验与 3 种精度导出 · Android Kotlin 数值对齐已验证（FP32 `< 1e-4`） · 候选权重按实验规范置于 `app/src/debug/assets/models/jev_spatial_gather_v1_int8.json`（未覆盖生产 V8/V4 稳定权重）。

---

## 一、网络结构（`JevSpatialGatherV1Net`）

总参数量：**`40,869`**（纯 Kotlin 零第三方推理依赖，导出时已完成 `Conv2d + BatchNorm2d` 代数折叠）：

1. **双帧场景上下文分支（Context Branch）**：连续 2 帧脱敏且屏蔽左侧获得提示条（`x<18, y in 8..21`）的 `48×28` RGB 张量（`[6, 28, 48]`）→ 3 层 `Conv3x3(s=2)+BN+SiLU`（`16 → 32 → 48`）→ `AdaptiveAvgPool(1, 2)` → `96D`。
2. **高分辨率局部裁剪分支（ROI Branch）**：围绕候选/闪光位置的 `24×24` 脱敏局部裁剪（`[3, 24, 24]`）→ 2 层 `Conv3x3(s=2)+BN+SiLU`（`16 → 32`）→ `AdaptiveAvgPool(1, 1)` → `32D`。
3. **无泄漏本体运动学分支（Ego-Kinematic Branch）**：8 维实时前置特征 `[dx/20, dy/20, sin(relBearing), cos(relBearing), dist/20, minimapNcc, isWallFloraCategory, isClimbingPosture]` → `Linear(8, 16) + SiLU` → `16D`（严禁混入任何真值标签）。
4. **共享主干与 6 个掩码多任务输出头**：`Linear(144, 96) + SiLU` →
   - `head_detect (3D)`：可见存在概率 + 归一化附着锚点 `(u, v)`；
   - `head_depth (2D)`：单目相对深度排序（成对 Margin Ranking + Smooth-L1）+ 多帧接近趋势；
   - `head_height (4D)`：`[SAME_LEVEL, ABOVE, BELOW, UNKNOWN]`；
   - `head_surface (7D)`：`[GROUND, WALL, TREE, ROOF, CLIFF, WATER_EDGE, UNKNOWN]`；
   - `head_stand (4D)`：无歧义度量监督下的站位偏移 `(standDx, standDy)` 与安全通道 `(clearLen, halfWidth)`（缺失度量尺度样本掩码 `mask=0`）；
   - `head_conf (1D)`：异方差不确定度校准置信度（验证集温度缩放校准）。

---

## 二、Colab Tesla T4 真实训练与四组消融实验结果

- **代码基线**：`0c5bea7` / `c213448`
- **训练环境**：Google Colab GPU（Tesla T4，`device=cuda`），随机种子 `seed=42`，`epochs=45`，`batch_size=32`，`AdamW(lr=1e-3, wd=1e-4)`
- **数据集哈希**：`sha256 = 1ec17b066c89c99f2dc826c715464d2d9b0647463ae52c3ebb14ea0493f702df`
- **防泄漏切分**（按会话 + `<=36u` 空间连通簇联合隔离）：`train = 139` / `val = 73` / `test = 34`（共 246 条真机脱敏时序样本）

| 实验组 (`--spatial-ablation`) | Best Epoch | Val Loss ↓ | Val `present_acc` ↑ | Val `anchor_uv_mae` ↓ | Val `depth_rank_acc` ↑ | Test `present_acc` ↑ | Test `depth_rank_acc` ↑ |
|---|---:|---:|---:|---:|---:|---:|---:|
| **`full`（双帧+ROI+运动学）** | 37 | **0.5346** | **1.0000** | **0.1014** | **0.8269** | **1.0000** | **0.7600** |
| `single_frame`（单帧+ROI+运动学） | 35 | 0.6942 | 1.0000 | 0.1444 | 0.8269 | 1.0000 | 0.6800 |
| `no_kinematic`（双帧+ROI，无运动学） | 34 | 0.5089 | 1.0000 | 0.1564 | 0.7308 | 0.9706 | 0.7000 |
| `no_roi`（双帧+运动学，无局部裁剪） | 7 | 2.6301 | 0.8082 | 0.1649 | 0.7500 | 0.6471 | 0.5800 |

### 关键实验结论与诚实边界
1. **局部高分辨率 `24×24` ROI 分支是核心增益来源**：去除 ROI（`no_roi`）后验证集总损失从 `0.5346` 恶化至 `2.6301`，留出测试集存在检测准确率跌至 `64.71%`，深度排序准确率从 `76.00%` 跌至 `58.00%`。
2. **双帧时序堆叠显著提升锚点稳定性与深度排序泛化**：相比 `single_frame`，`full` 将验证集锚点误差 `anchor_uv_mae` 降低 **29.8%**（`0.1444 → 0.1014`），留出地理簇测试集深度排序准确率提升 **+8.0 个百分点**（`68.0% → 76.0%`）。
3. **当前站位回归头的样本量限制与端侧保护**：首批历史日志中满足「非密集歧义 + 高 NCC 度量尺度确认 + 同层地面」严格站位监督门禁的样本仅 `7` 条，导致纯神经网络直接回归 `stand_xy` 在未见区域测试集上的误差仍较大（`11.8–14.4u`）。因此 Android 端 `GatherInteractionPosition.kt` 已内置严格几何门禁：**优先使用多帧视差/地图几何后退 `1.55u` 与已验证空间记忆站位，仅当模型站位预测与几何目标距离偏差 `<= 3.5u` 且置信度 `>= 0.72` 时才允许融合**，绝不让欠拟合回归头直接驱动摇杆。随着 `SPATIAL_SHADOW / SPATIAL_ASSIST` 持续落盘 `gather_spatial_replay.jsonl`，可在下一轮扩充度量站位监督样本。

---

## 三、FP32 / FP16 / INT8 导出对比与 Kotlin 数值一致性

针对 `full` 最佳检查点（温度校准 `T = 1.15`）：

| 导出精度 | 文件名 | 体积 | 相对体积压缩 | 相对 PyTorch FP32 最大绝对误差 | Android `GatherSpatialPerception` 对齐测试 |
|---|---|---:|---:|---:|---|
| **FP32** | `jev_spatial_gather_v1.json` | 422,829 B (~413 KB) | 基准 | `7.63e-6` | **通过（`< 1e-4`）** |
| **FP16** | `jev_spatial_gather_v1_fp16.json` | 112,135 B (~110 KB) | -73.5% | `1.25e-3` | **通过（`< 5e-3`）** |
| **INT8** | `jev_spatial_gather_v1_int8.json` | **58,775 B (~57.4 KB)** | **-86.1%** | `1.18e-2` | **通过（`< 3e-2`，已置入 `src/debug/assets/models/`）** |

---

## 四、一键复现命令

```bash
# 1. 从真机脱敏采集目录与回放日志构建数据集 + 教师审计 + 防泄漏校验
PYTHONPATH=ml python3 ml/collect_gather_spatial_dataset.py \
  --run-dirs <field_capture_dirs...> \
  --out build/spatial-data/raw_spatial.jsonl
PYTHONPATH=ml python3 ml/annotate_gather_depth.py \
  --input build/spatial-data/raw_spatial.jsonl \
  --out build/spatial-data/annotated_spatial.jsonl
PYTHONPATH=ml python3 ml/validate_gather_spatial_dataset.py \
  build/spatial-data/annotated_spatial.jsonl \
  --clean-out build/spatial-data/clean_spatial.jsonl

# 2. 提交 Google Colab T4 GPU 自动训练、断点保护与三精度导出
python3 ml/colab_job.py \
  --spatial-gather build/spatial-data/clean_spatial.jsonl \
  --spatial-ablation full \
  --epochs 45 --batch-size 32 --seed 42 \
  --out-dir build/spatial-models

# 3. 验证 Android Kotlin 推理与 Colab PyTorch 数值一致性
./gradlew :app:testDebugUnitTest --tests "*GatherSpatialSystemTest.test32_colabExportedSpatialModelMatchesPythonReferenceParity" --offline
```
