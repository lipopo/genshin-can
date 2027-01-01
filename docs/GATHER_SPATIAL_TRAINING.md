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
3. **站位头缺少监督**。重新校验 R1 原始 246 行和 full/42 导出后，按原 36u 会话连通分量切分复现 139 / 73 / 34。可用站位标签分别为 **0 / 0 / 7**，测试集中有 6 条非零位移。R1 的站位梯度始终为零，验证集也无法筛选这一头。测试集 14.4342u 的误差不能用于确定制动距离。Android 继续运行 R1 视觉推理，暂时停用神经站位及通道预测融合，使用几何与已核验记忆。

## R2 精调前检查

### 2027-01-01 独立采样增量

渌华池、风起地及河岸共增加 168 行，含薄荷 3 条、金鱼草 4 条有效站位。7 条中 5 条为非零接近，均来自两次已确认回执，不能视为 7 次独立采获。晚间风起地、星落湖和酒庄再增加 224 行，无新增有效站位。R1 的 246 行与 11 个真机会话的 816 行合并，校验 1062 / 1062，0 重复、0 错误，304 条歧义，995 条无尺度。按会话和 36u 邻近关系分组后得到下表。

| 分区 | 监督行 | 有效站位 | 其中非零 |
|---|---:|---:|---:|
| 训练 | 139 | 0 | 0 |
| 验证 | 80 | 7 | 5 |
| 测试 | 35 | 8 | 6 |

共 15 / 100，训练分区仍无站位监督。T4 种子 42、13、7 的 `--min-stand 100 --dry-run` 均被预检拦下，未分配 GPU，ADC 会话列表为空。没有 R2 三精度导出、种子波动或精度改善结论。新样本应覆盖不同地理簇与独立会话，保留有效的接近轨迹。禁止为凑数复制相邻帧、把验证点挪入训练集或把重复回执计为多次采获。

### 首批五轮与 R1 复核结果

私有交接的 9 个 R1 文件均通过指定 SHA-256 核验。用 R1 `best.pt` 在 CPU 重算 34 条留出样本，`present_acc=1.0000`、`anchor_uv_mae=0.2188`、`depth_rank_acc=0.7600`、`height_acc=0.4286`、`surface_acc=0.4286`。其中 7 条站位误差均值为 14.4342u。上述均为 R1 测试集结果，前表锚点误差 0.1014 为验证集结果。

| 数据 | 总行数 | 有效站位 | 非零位移 |
|---|---:|---:|---:|
| R1 原集 | 246 | 7 | 6 |
| 五轮新回放 | 424 | 1 | 0 |
| 合并校验 | 670 | 8 | 6 |
| 监督训练集 | 139 | 0 | 0 |
| 监督验证集 | 73 | 0 | 0 |
| 监督测试集 | 35 | 8 | 6 |

合并校验 670/670 有效，0 重复，304 条归属有歧义。只用有监督的 247 条参与损失和评估，其余保留作时序上下文及防泄漏分组。独立地面点 #13483 的同名增量回执只支持零位移。清泉镇 #878 的 4 条误标已排除。对新增样本实测 PyTorch 反向传播，只有站位 XY 输出有梯度，通道长宽和其他各头均无梯度。

**R2 尚未开训**。三个种子 42、13、7 均在本地 `--min-stand 100 --dry-run` 被拦截，距总数下限还差 92 条，且训练和验证分区缺少非零接近轨迹。未分配 T4，ADC 会话查询为零。暂无 R2 种子波动、三精度产物、2.5u 达标证据或端侧复验。

先对新采集的独立会话做标注、校验、去重，再与未改写的 R1 数据合并。按会话和距离不超过 36u 的空间邻域构建连通分量。至少有三个分量带非零站位时，为训练、验证和测试各分配一个，再按规模分配余下分量。分区不足时禁止回退到训练集算测试分数。保留区域与相邻点、同会话整体留出。

```bash
python3 ml/build_gather_temporal_dataset.py --input build/spatial-data/r2.jsonl \
  --out-dir build/spatial-data/r2-temporal --seed 42
for seed in 42 13 7; do
  python3 ml/colab_job.py --auth adc --gpu T4 --spatial-gather build/spatial-data/r2.jsonl \
    --spatial-ablation full --min-stand 100 --epochs 45 --batch-size 32 --seed "$seed" \
    --out-dir build/spatial-models --dry-run || break
done
```

确认真机 M3 / M4 达标、各分区有独立非零接近轨迹且脱敏有效，再移除 `--dry-run`。三个优化器种子共享切分种子 42。报告每个分区的 `stand_counts`、每头指标和种子波动。若变更了分区，禁止直接恢复 R1 优化器或拿原训练会话作为预训练模型的留出集。当前命令执行独立重训对照，`--resume` 仅用于同数据哈希、同切分的中断恢复。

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
