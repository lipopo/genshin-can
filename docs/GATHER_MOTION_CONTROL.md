# 轻量坐标预测与平滑运动控制（GATHER_MOTION_CONTROL）

**状态**：核心代码已实现 · 运动学标定表已部署 `assets/models/motion_calibration_v1.json` · 32 项单元与边界测试全部通过 · 待 `farmer-pad` 重新唤醒后执行平地分档复核与四模式实机对照。

---

## 一、运动学标定模型（`GatherMotionCalibration`）

配置文件：`app/src/main/assets/models/motion_calibration_v1.json`（基于 `farmer-pad` 222 组高置信度 `NCC >= 0.75` 实测位移切片初始化，并支持 `ml/calibrate_gather_motion.py` 重拟合更新）：

- **地图比例**：`4.0` 世界坐标单位 / 图集像素，角色碰撞半宽 `0.65u`。
- **摇杆死区与量化**：死区 `stickDeadzone = 0.16`，发送量化步长 `0.035`，保活周期 `120ms`；`SessionGamepad` 在活跃导航段内提供 `180ms` 单调时钟前台状态缓存（`>= 5.5 Hz` 前台核验 + 每次写入必过 `ActionGate` 与租约校验），消除每次 `40ms` 插值重复派生 `dumpsys` 的阻塞。
- **分段线性速度查表**（幅度 `[0.00, 0.16, 0.20, 0.35, 0.50, 0.65, 0.80, 1.00]`）：
  - 普通行走/奔跑（`u/s`）：`[0.00, 0.00, 1.35, 3.30, 5.45, 7.60, 9.55, 11.20]`
  - 冲刺（`u/s`）：`[0.00, 0.00, 1.80, 4.20, 7.10, 9.80, 12.10, 14.10]`
  - 方向系数：前进 `1.00`、斜向 `0.97`、横移 `0.94`、后退 `0.88`。
- **起步与制动动力学**：输入响应延迟 `55ms`，起步时间常数 `115ms`，松杆滑行 `140ms`，减速度 `28.0 u/s²`。

---

## 二、单调时钟航位推算与延迟定位回溯融合

1. **坐标与角度约定（`GatherMotionPredictor`）**：
   - 世界坐标 `+X` 向东、`+Y` 向南；摇杆前进为 `ly < 0`、向右为 `lx > 0`。
   - 运动方向严格遵循：
     $$\theta = \text{yaw} + \operatorname{atan2}(l_x, -l_y)$$
   - 零摇杆（$\|(l_x, l_y)\| \le 0.16$）独立走指数制动滑行分支，绝不在零向量上求 $\operatorname{atan2}(0, 0)$。
   - 所有 `dt` 来自 `System.nanoTime() / 1_000_000L` 单调时钟，严禁按固定帧率推算。

2. **回溯融合与前向重放（`GatherPositionFilter`）**：
   - 小地图定位对应采帧时刻 `captureMonoMs`。滤波器从状态环中查找 `captureMonoMs` 时刻的预测位置计算新息残差 `residual`。
   - 当 `residual` 超过 `max(16u, 3.5 * sqrt(predVar + mapVar) + 4u)` 时判定为小地图跳变异常（`outlierRejected = true`），拒绝污染位置并增大位置方差。
   - 残差合法时按 `gain = predVar / (predVar + mapVar)` 修正 `captureMonoMs` 处的状态，并重放 `(captureMonoMs, nowMonoMs]` 区间内已确认下发的摇杆切片，彻底消除截屏与定位耗时重复计入。
   - 纯预测坐标绝不写入 `RecentMinimapFix`（`last_verified_fix.csv`）。

---

## 三、安全走廊约束与五次最小加加速度曲线

1. **安全走廊不等式（`GatherSafetyCorridor`）**：
   - 仅对无歧义、同层地面、尺度可信、未过期的 `GatherSpatialTarget` 求解：
     $$\text{margin} = \text{error95} + \text{driftBound}(T) + \text{stopDistance}(v)$$
     $$L \le \min(d_{\text{stand}}, L_{\text{clear}}, L_{\text{obstacle}}) - \text{margin}$$
     $$L \sin(\min(|\Delta\psi|, \pi/2)) + \text{error95} + \text{driftBound}(T) < W_{\text{half}} - r_{\text{player}}$$
     $$t_{\text{now}} + T + t_{\text{stop}} \le t_{\text{validUntil}}$$
   - 已进入站位容差范围时返回 `AT_STAND_CHECK_PROMPT`，强制制动复核交互行，**禁止沿原方向盲目追加前进**。

2. **五次多项式平滑轨迹与左摇杆优先（`GatherTrajectoryPlanner`）**：
   - 静止到静止短段：$u = \operatorname{clamp}(t/T, 0, 1)$，$s(u) = L(10u^3 - 15u^4 + 6u^5)$，峰值速度 $v_{\max} = 1.875 L / T$，首尾速度与加速度严格为 0。
   - 连续段衔接：采用 `C²` Quintic Hermite 样条保留初速度 $v_0$ 与末速度 $v_1$，避免每次微校正都急刹归零。
   - **离线制动对比（`ml/evaluate_gather_motion.py`，测试距离 `[1.8, 3.5, 6.0, 10.0, 14.0] u`）**：
     - 旧版固定脉冲平均过冲：`0.3311 u`，加加速度冲击指标（Jerk Index）：`461.44`；
     - 五次平滑曲线平均过冲：**`0.0000 u`**，加加速度冲击指标：**`7.814`**（降低 **98.3%**）。
   - **左摇杆优先与防原地打转**：目标位于水平视野（`±42°`）内时保持 `rx = 0`，仅用左摇杆全向接近；超出视野才允许带冷却与滞回的温和转镜；同一位置累计转角 `>= 300°` 立即切断 `rx` 防原地旋转。

3. **看门狗与原子归零（`GatherMotionWatchdog` + `GatherSmoothController`）**：
   - 单段上限 `550ms`、帧龄上限 `1100ms`；任何提前提示、遇敌、失焦、租约变更、协程取消均通过原子 `epoch` 立即作废当前轨迹，并在 `NonCancellable` `finally` 中强制执行 `gamepadReset()`。

## M3 小地图亚像素对照

仅在 `SPATIAL_SHADOW` 且 `spatial_debug=true` 时启用。端侧在局部定位 NCC 至少为 0.75 时，额外计算整数峰值左右和上下共四个相关值。对每个轴上的三个值 $l,c,r$ 拟合抛物线，取偏移 $(r-l)/(2(2c-l-r))$，限于半个图集像素。任一轴越界、含非有限值、中心不是局部最大值或曲率小于 0.01 时丢弃候选。全局重定位不拟合。

两组残差都相对于取帧时刻、融合前的同一个运动预测计算。只有原始网格坐标更新滤波器、记录回执并参与控制。候选只写入本地 `gather_peak` 日志。预热、低置信和缺失候选的帧不补零。原定位门禁拒绝的帧单列。

使用 `python3 ml/audit_gather_shadow.py <单轮回放> --log <同轮日志>` 查看 `paired_residual_units`。对比两组 P50、P95、超过 3.6u 的次数，以及从超限变为未超限和反向变化的次数。残差反映与运动预测的一致性，不能单独证明绝对坐标更准。挂墙、错层、碰撞和到达站位仍需单独核验。审计对没有运动正例的回放返回非零退出码。
