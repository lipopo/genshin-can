# JEV 空间采集与平滑控制测试及实机报告（GATHER_SPATIAL_FIELD_REPORT）

实测日期 2026-12-31，离线复核 2027-01-01。

## 本轮实机验收

**M3 已采到回执，空间接管尚未通过。** 以 Android 端原控制器写手柄，R1 INT8 只做旁路推理。核对本机签名与设备 `.field` 一致后用 `-PfarmerPad=true` 构建并原位升级，未卸载或清除数据。普通包签名不同，未改动。用户开启旁路供电并允许低电量测试。各行按任务独立报告，站数仅含已结算点，未完成的最后一站不计入分母。

| 模式与区域 | 同名回执 / 结算点 | 结束 | 回放帧 / 推理次数 | 转镜 / 误爬 / 跌落计数 | 推理 P50/P95 ms | 采集处理 P50/P95 ms | 取帧至处理返回 P50/P95 ms | 电池温度 °C |
|---|---|---|---|---|---|---|---|---|
| SHADOW 酒庄 19 | 4/7 | 300 步超时 | 157/132 | 16/1/0 | 8.46/12.42 | 511.6/773.9 | 808.5/1067.5 | 37→38 |
| SHADOW 风起地 13 | 1/4 | 240 步超时 | 103/67 | 15/0/0 | 8.92/14.64 | 465.8/771.6 | 767.2/1067.8 | 38→38 |
| SHADOW 清泉镇 | 1/1 | 150 步超时 | 37/18 | 3/0/0 | 8.35/11.19 | 1.9/666.9 | 320.2/983.6 | 结束 40 |
| SHADOW 明蕴镇 35 | 0/1 | 90 步超时 | 6/6 | 0/5/1 | 8.25/11.54 | 1.9/763.2 | 322.9/1071.9 | 40→39 |
| SHADOW 酒庄独立点补采 | 0/4 | 200 步超时 | 121/121 | 8/2/0 | 8.76/13.25 | 470.6/776.3 | 803.4/1106.3 | 过程 40 |
| LEGACY 同场基线 | 未跑 | 待 M3 | — | — | — | — | — | — |
| SPATIAL_ASSIST | 未跑 | 待 M3 | — | — | — | — | — | — |
| SPATIAL_FULL 首访及复访 | 未跑 | 待 M3 | — | — | — | — | — | — |

- 酒庄 4 次甜甜花回执，另有 3 次 `EMPTY`。风起地 #17944 在 564 ms 收到风车菊 0→1，邻近同名点保留 `nodeId=null`，该轮无 `ABOVE` 标注。另有 3 次 `BLOCKED`。两类未确认结果都不证明材料缺失。
- 两区 260 帧中有 199 次推理，调度跳过率均为 0%。旁路没有生成非零运动建议，不能用零违规证明接管有效。历史回放、影子控制和独立 LEGACY 同场基线分开计算。尚无可比较的复访记忆命中率、推理削减、转镜削减、过冲和误按 X 指标。取帧至处理返回包含控制等待，仅统计进入采集处理的帧，未度量游戏渲染到动作生效的时延。
- 首次从纳塔切换蒙德后定位 NCC 约 0.86。当前样本未复现奔狼领抽屉漏检，保留原阈值。风起地 11 条标定输入仅覆盖高档，禁止用本批估计替换整张稳定表。
- 清泉镇首次接近期间，前台切换触发 `BLOCKED`，没有继续发游戏输入。该段单列为安全中止，未算作采集结果。
- 清泉镇复测从约 182u 外抵达 #878，首次读取 591 ms 无增量，1133 ms 同名慕风蘑菇 0→1。原提示帧固定标为地面，导致 4 条错误站位候选。已修正端侧并复跑离线标注，本轮墙面样本贡献 0 条地面标签。第 150 步为腾空，未触发超时下撤。
- 明蕴镇 #8812 鸟蛋邻居数为 2，回放保留空节点，建议时长为零。后续 #8797 附近出现游泳与攀爬信号，未确认采获。误爬和跌落为端侧计数器事件，未逐次人工确认。没有高 NCC 有效位移对，标定工具正确拒绝拟合。四区均未观察到超时挂墙下撤的成功日志。
- 修复版独立点补采 121 条的邻居数均为 1，但 4 点均为 `EMPTY`。120 条调度记录中 52 次高残差，50 次过期。该轮 3 条有效位移输入全部落在 1.00 档。独立点筛选改善了归属，仍缺连续可用的接近样本。

### M3 门禁结论

五轮合计结算 17 点、6 次同名回执、7 次 `EMPTY`、4 次 `BLOCKED`。回放共 424 条，其中 418 帧带图像、6 条回执事件。模型调用 344 次，非零运动建议 0 次，违规建议 0 次。**未达到 M4 放行条件**。旁路推理不负责这 6 次采获。

日志中 411 条调度决策包含高残差 154 次、过期 69 次、碰撞或停滞 68 次、歧义 61 次、地形风险 17 次及其他 42 次。前置拦截另计，腾空 39 次、攀爬 33 次、游泳 6 次、无法安全定位 1 次。前置拦截早于回放生成，不能把回放中姿态拦截帧为零解释成未发生攀爬。调度过期与回放按采集时间检查的过期计数口径不同。

离线构建使用 Windows Gradle 8.9 和 `-PfarmerPad=true`。219 项 Android 测试中 215 通过，3 项联网接口冒烟测试与 1 项可选 V9 导出测试跳过，零失败。空间 15 项和运动 19 项全部执行，包含 R1 FP32 对齐测试。Python 空间及 Colab 测试 17 项通过。

---

## 一、历史真机基线与针对性工程修复核对

| 历史真机样本（`farmer-pad`） | 历史现象 | 本轮代码级修复机制 | 验证状态 |
|---|---|---|---|
| 璃月薄荷 `#9416`、甜甜花 `#9398`、晨曦酒庄风车菊 `#11061/#11060` | 平面距离 `4~6u` 时出现提示并成功采获，固定脉冲易过冲 | `GatherInteractionPosition` 设定地面后退 `1.55u` 站位；`GatherTrajectoryPlanner` 五次曲线首尾零速平滑刹停；提示出现即刻原子中断轨迹 | 单测与离线曲线验证通过（过冲 `0.331u → 0.000u`）；待真机 A/D 同场复测 |
| 晨曦酒庄风车菊 `#11059/#11058` | 距离低至 `1.41/1.12u` 仍无提示（`EMPTY`） | `STAND_REACHED_NO_PROMPT` 强制制动并失效缓存重观察，严禁沿原方向盲走或误标「材料不存在」 | `test17` 回归通过 |
| 风起地风车菊 `#17944` | 角色误爬七天神像基座后下撤 | `GatherDepthEstimator` 解耦 `PlayerPosture.CLIMBING` 与目标高差，识别为 `intermediateObstacleClimbed` 并保持目标高差 `UNKNOWN`、`BLOCKED` | `test20` + 教师标注单测通过 |
| 明蕴镇 `#8860/#8811/#8812` | 相距 `<4u` 的重叠点反复无效搜索 | `sameMaterialNeighborsCount > 1` 触发 `AMBIGUOUS_CLUSTER`，置 `nodeId = null`，禁止盲预测与点位记忆污染，保留局部区域降权 | `test19` 回归通过 |
| 璃月琉璃袋 `#41792`（成功）与 `#1166/#1470`（攀爬受阻/超时仍在墙上） | 预算耗尽 `TIMEOUT` 时角色仍挂在岩壁上 | 保留有证据的安全攀爬拾取（体力 `>=22%`）；在 `AgentWorkflowBrain` 超时退出路径新增最多 4 拍 `ly=1f` 安全下撤落地确认（`gather_timeout_descend`）+ 强制 `gamepadReset()` | 代码已接入 APK，待真机岩壁超时复测 |

---

## 二、离线四组体制回放对比（`ml/replay_gather_spatial.py`）

在 246 帧真机历史采集轨迹（39 段目标接近轨迹）以及多步连续地面接近序列上的决策触发对比（注：**离线回放仅度量相同观测序列下的模型调用与转镜触发次数，不代表替代动作在闭环游戏中的真实采获率**）：

1. **真实历史混合轨迹（246 帧，含大量攀爬受阻、密集歧义点与探测帧）**：
   - `A (LEGACY 2D 脉冲)`：右摇杆转镜 `51` 次，非墙面材料误爬帧 `52` 帧；
   - `B (2D + 五次平滑左摇杆优先)`：右摇杆转镜降至 **`1` 次**（减少 **98.04%**），但仍缺乏三维障碍/附着面区分；
   - `C (逐帧运行 3D 空间感知)`：3D 感知调用 `246` 次，转镜 `1` 次，过滤中间神像误爬；
   - `D (事件驱动 3D + 坐标预测 + 空间记忆)`：在拒绝所有歧义点（92 帧）与攀爬/未定尺度帧（235 帧）盲预测的严格安全门禁下，仅对确认安全的地面同层帧跳过 3D 推理，并在多帧确认地面走廊序列（单测基准）上实现 **66.67%** 的 3D 推理调用削减。

2. **运动平滑度与过冲离线评测（`ml/evaluate_gather_motion.py`）**：
   - 测试段长：`1.8u / 3.5u / 6.0u / 10.0u / 14.0u`
   - 旧固定脉冲平均过冲 `0.3311 u` → 五次最小加加速度曲线 **`0.0000 u`**；
   - 摇杆冲击度（Jerk Index）由 `461.44` 降至 **`7.814`**。

---

## 三、`farmer-pad:5555` 分阶段复测命令

先核验供电、温度、游戏前台、无人操作、中文大世界 Xbox、Shizuku 和悬浮窗权限。一般要求电量至少 25%。下例使用普通包。若已确认签名相同并使用 `-PfarmerPad=true` 构建实测包，改用 `pkg=com.teyvat.companion.field`。仅原位安装允许更新的同签名包，签名不符时停止，不卸载、不清数据。

```bash
pkg=com.teyvat.companion
adb connect farmer-pad:5555
adb -s farmer-pad:5555 install -r app/build/outputs/apk/debug/app-debug.apk

# 每次只启动一个任务，完成后检查结果和前台状态。
run_gather() {
  adb -s farmer-pad:5555 shell am start -W -n "$pkg/com.teyvat.companion.MainActivity" \
    --ez start_overlay true --ez move_to_back true --es start_mission WORLD_GATHER \
    --es gather_account "$1" --es gather_mode "$2" --ez spatial_debug true \
    --ei start_statue_id "$3" --es gather_material "$4" --ei gather_stops "$5" \
    --ei max_ticks "$6" --ez allow_teleport true
}
run_gather spatial_m3 SPATIAL_SHADOW 19 风车菊,薄荷,甜甜花 8 300
# run_gather spatial_m3 SPATIAL_SHADOW 13 风车菊,薄荷 6 240
# run_gather spatial_m3 SPATIAL_SHADOW 35 鸟蛋,蘑菇 3 90

# 待 M3 合格后，单独执行各组。复访更换账本但不删除共享记忆。
# run_gather m4_legacy LEGACY 19 风车菊,薄荷,甜甜花 5 240
# run_gather m4_shadow SPATIAL_SHADOW 19 风车菊,薄荷,甜甜花 5 240
# run_gather m4_assist SPATIAL_ASSIST 19 风车菊,薄荷,甜甜花 5 240
# run_gather m4_full SPATIAL_FULL 19 风车菊,薄荷,甜甜花 5 240
# run_gather m4_revisit SPATIAL_FULL 19 风车菊,薄荷,甜甜花 5 240
```

清泉镇从近处启用同一任务，去掉 `start_statue_id`，材料为慕风蘑菇。独立地面点补采可在 SHADOW 任务追加 `--ez gather_isolated_only true`。每轮独立保存本地日志。多轮追加回放只拉取最新完整快照，按会话拆分后做标定。

```bash
d=build/spatial-data
mkdir -p "$d"
adb -s farmer-pad:5555 pull "/sdcard/Android/data/$pkg/files/gather_spatial_replay.jsonl" "$d/replay.jsonl"
python3 ml/audit_gather_shadow.py "$d/replay.jsonl" --log "$d/run1.log" --log "$d/run2.log"
python3 ml/calibrate_gather_motion.py --shadow-replay "$d/run1.jsonl" --shadow-log "$d/run1.log" --out "$d/run1-candidate.json"
```
