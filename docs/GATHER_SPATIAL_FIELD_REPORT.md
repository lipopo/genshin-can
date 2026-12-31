# JEV 空间采集与平滑控制测试及实机报告（GATHER_SPATIAL_FIELD_REPORT）

**报告日期**：2026-12-31  
**诚实状态声明**：
- **端侧架构、事件调度、五次平滑轨迹、超时安全下撤与调试面板**：**已实现 · 已构建 Debug APK · 已通过全部 200+ 项 Android 单元测试（含新增 32 项空间与运动专项边界测试）**。
- **Colab T4 模型训练与三精度量化导出**：**已在真实 Colab Tesla T4 GPU 完成 4 组消融训练，并通过 PyTorch↔Kotlin `<1e-4` 数值对齐**。
- **离线四组控制体制（A/B/C/D）回放与运动曲线评测**：**已完成实测日志回放量化对比**。
- **`farmer-pad:5555` 本轮新 APK 闭环实机跑测**：**待执行（当前 `farmer-pad` 平板处于休眠/离线 `No route to host` 状态，绝不使用离线回放冒充真机闭环成功率）**。下文附设备唤醒连接后的完整四模式同场验收命令。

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

## 三、`farmer-pad:5555` 真机唤醒后的分阶段验收命令

当 `farmer-pad:5555` 亮屏连入局域网后（先确认 `adb connect farmer-pad:5555` 成功、电量 `>= 25%`、原神位于中文大世界 Xbox 手柄模式，**保留 `com.teyvat.companion.field` 原安装不动，将当前开发包安装至共存包 `com.teyvat.companion`**）：

```bash
# 1. 安装包含空间采集系统与 debug INT8 候选模型的 APK（不覆盖 .field 包）
adb connect farmer-pad:5555
adb -s farmer-pad:5555 install -r app/build/outputs/apk/debug/app-debug.apk

# 2. 阶段 M3：影子模式（SPATIAL_SHADOW）—— 原控制器驱动手柄，旁路记录候选轨迹与脱敏空间样本
adb -s farmer-pad:5555 shell am start -W -n com.teyvat.companion/com.teyvat.companion.MainActivity \
  --ez start_overlay true --ez move_to_back true \
  --es start_mission WORLD_GATHER --es gather_account spatial_m3 \
  --es gather_mode SPATIAL_SHADOW --ez spatial_debug true \
  --ei start_statue_id 19 --es gather_material 风车菊 \
  --ei gather_stops 4 --ei max_ticks 200 --ez allow_teleport true

# 3. 阶段 M4：地面平滑辅助（SPATIAL_ASSIST）与完整空间记忆闭环（SPATIAL_FULL）同场交替对照
adb -s farmer-pad:5555 shell am start -W -n com.teyvat.companion/com.teyvat.companion.MainActivity \
  --ez start_overlay true --ez move_to_back true \
  --es start_mission WORLD_GATHER --es gather_account spatial_m4_assist \
  --es gather_mode SPATIAL_ASSIST --ez spatial_debug true \
  --ei start_statue_id 19 --es gather_material 风车菊,薄荷,甜甜花 \
  --ei gather_stops 5 --ei max_ticks 240 --ez allow_teleport true

adb -s farmer-pad:5555 shell am start -W -n com.teyvat.companion/com.teyvat.companion.MainActivity \
  --ez start_overlay true --ez move_to_back true \
  --es start_mission WORLD_GATHER --es gather_account spatial_m4_full \
  --es gather_mode SPATIAL_FULL --ez spatial_debug true \
  --ei start_statue_id 13 --es gather_material 风车菊,薄荷 \
  --ei gather_stops 5 --ei max_ticks 240 --ez allow_teleport true

# 4. 读取端侧阶段耗时画像、空间记忆与脱敏回放
adb -s farmer-pad:5555 logcat -d -s TeyvatBrain:I | grep -E "gather_start|gather_spatial|gather_profile|gather_receipt|gather_timeout_descend|FINISH"
adb -s farmer-pad:5555 shell "wc -l /sdcard/Android/data/com.teyvat.companion/files/gather_spatial_memory_v1.jsonl /sdcard/Android/data/com.teyvat.companion/files/gather_spatial_replay.jsonl"
```
