# 三维空间采集数据集与脱敏标注规范（GATHER_SPATIAL_DATASET）

**状态**：Schema v1 已冻结 · 端侧实时脱敏记录器与离线构建/教师标注/防泄漏切分工具全部就绪并通过单测。

---

## 一、存储隔离与隐私脱敏规则

1. **三类持久化数据严格分离**：
   - `gather_ledger.csv`（按 `gather_account` 隔离）：仅记录账号维度的材料采集冷却与重试时间；
   - `gather_spatial_memory_v1.jsonl`（世界环境维度共享）：仅记录无歧义点位的地形附着面、高差、多角度已验证拾取站位偏移、失败方向与 `error95`；
   - `gather_spatial_replay.jsonl`（训练回放维度）：保存 `schema = 1` 的帧级空间观测、动作与结果标签，按 `(session, track, frame)` 严格去重。

2. **强制隐私脱敏与防事后回执泄漏（`GatherSpatialReplayLogger.kt` & `ml/collect_gather_spatial_dataset.py`）**：
   - `rgb48x28` 上下文张量在落盘前直接置零：顶部/底部 HUD 与右下角 UID、左下聊天区（`y < 4 || y >= 23`）、右侧队伍角色名与血条栏（`x >= 39`）、左上小地图（`x < 12 && y < 11`），以及**左侧获得物品弹出条区域（`x < 18 && y in 8..21`）**，从源头杜绝模型把拾取后的「获得提示」当作观察时刻的视觉输入。
   - `roi24x24` 高清局部裁剪同样对进入上述敏感坐标比例区的像素执行置零掩码。
   - 原始未脱敏截图、账号 Token、ADC/OAuth 凭据严禁提交至 Git 仓库。

---

## 二、Schema v1 字段与不确定性保留约定

- **同类密集点歧义（`ambiguous = true`）**：当同一材料在 `gather_surface.csv` 中 `<= 6.0` 地图单位内存在多个候选点（如明蕴镇鸟蛋 `#8860/#8812`）时，`nodeId` 强制写 `null`；允许用于视觉检测与深度排序复核，但自动关闭 `standXY` 站位回归监督（`_can_supervise_stand = false`）与点位记忆写入。
- **未确认高差与尺度**：角色自身处于 `CLIMBING` 姿态且缺乏墙面特产/交互证据时，教师审计器（`ml/annotate_gather_depth.py`）强制保持 `height = "UNKNOWN"`（防止风起地 `#17944` 爬神像污染标签）；纯转镜或无可靠平移基线时强制置 `scaleSource = "UNSCALED_RELATIVE"`、`targetXY = null`、`standXY = null`。
- **未采获样本处理**：接近坐标但未出现交互提示（`EMPTY/BLOCKED`）只代表本次搜索未果，绝不自动标注为「材料不存在」负例；只有真实无提示/空地探测帧结合明确可见性证据才参与 `present = 0` 训练。

---

## 三、首批真机脱敏数据集统计（`build/spatial-data/clean_spatial.jsonl`）

- **数据来源**：`farmer-pad` 真机历史实测会话（覆盖风起地、清泉镇墙面慕风蘑菇、晨曦酒庄、跨区传送与连采演示）。
- **校验哈希**：`1ec17b066c89c99f2dc826c715464d2d9b0647463ae52c3ebb14ea0493f702df`
- **有效记录数**：`246` 条（`error_count = 0`，`duplicates_dropped = 0`，`is_clean = true`）
- **不确定性保留分布**：密集点歧义保留 `ambiguous_rows = 92` 条；单目未定尺度 `unscaled_rows = 235` 条；严格无歧义地面度量站位样本 `metric_stand_eligible = 7` 条。
- **教师审计置信度分布**（`geometry_parallax_perspective_teacher_v1`，100% 规则复核）：
  - `>= 0.75`：`224` 条（91.1%）
  - `0.50 ~ 0.75`：`19` 条（7.7%）
  - `< 0.50`：`3` 条（1.2%）
- **防泄漏并查集切分（会话 + `<= 36u` 空间连通簇联合隔离，`seed = 42`）**：
  - `train`：`139` 条
  - `val`：`73` 条
  - `test`：`34` 条（完全未见的会话与地理簇）
