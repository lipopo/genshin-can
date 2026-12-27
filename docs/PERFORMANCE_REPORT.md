# 决策系统回归报告

代码版本 `2cf018d`，比较基线 `08feee8`。默认权重保持不变。这轮改动涵盖动作仲裁、技能恢复、回放和训练工具。下表衡量的是整个控制系统。

## 复现方法

在 Windows PowerShell 仓库根目录运行。使用 JDK 17、Android SDK 35 和项目 Gradle Wrapper。评估脚本读取 Gradle 缓存中当前项目版本的 Kotlin、协程和序列化库。升级依赖后需同步检查脚本中的版本。

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
.\tools\evaluation\matrix.ps1
```

[矩阵程序](../tools/evaluation/ReviewMatrix.java)对 7 个预设、6 个变体和 0–50 共 51 个种子各执行一局，产生 2,142 条记录。CSV 写入 `build/review/evaluation.csv`。各变体使用相同预算和默认异常配置。当前种子主要扰动初始位置，地图、障碍分布与真实世界的多样性相差很大。

## 结果

每格为 51 局中的成功数。压力场景单独列出。

| 场景 | 完整 V8 | 原始 V8 | 去视觉 | 去记忆 | 旧规则 | 改进规则 |
|---|---:|---:|---:|---:|---:|---:|
| 风起地采集 3 份 | 51 | 51 | 51 | 50 | 50 | 51 |
| 近墙与水域 | 51 | 51 | 51 | 36 | 45 | 50 |
| 峭壁与循环 | 51 | 50 | 51 | 50 | 46 | 51 |
| 战斗抢占与恢复 | 51 | 51 | 51 | 51 | 51 | 51 |
| 未知界面与延迟 | 51 | 51 | 51 | 51 | 51 | 51 |
| 多目标重规划 | 51 | 51 | 51 | 50 | 50 | 51 |
| 合计 | **306** | 305 | **306** | 288 | 293 | 305 |

- 旧提交完整 V8 同六场景合计 288/306，当前 306/306。改动包含仿真器、状态更新和恢复选择条件，无法把差异单独归因于某一项。
- 压力场景中完整 V8 有 44 局触发抢占并取消，7 局在抢占前完成。改进规则为 50 局取消、1 局提前完成，其他四个变体各 51 局取消。提前完成的样本没有验证取消链路。
- 风起地种子 42 的完整 V8 在 46 步内核验 3 份，碰撞 0，改进规则用 39 步。按每局碰撞率取平均，风起地完整 V8 约 0.45%，去视觉约 12.14%。即使成功率相同，动作质量仍有差异。
- 完整 V8 常规场景的动作差异率在 95.2%–100% 之间。该比率比较原始动作和最终命令，包含专家切换、规则改写和门禁拒绝。不能解读为网络自身错误率。去视觉和去记忆仅移除导航核心中的对应信号，技能层和合成环境仍有其他观测。

## 实测边界

使用 [DeviceFrameProbeTest](../app/src/test/java/com/teyvat/companion/core/agent/DeviceFrameProbeTest.kt) 在 JVM 上重放离线真实平板截图（分辨率从 2560×1600 缩至 1280×800，使用当前仓库分类器、特征提取器、Tiny-CNN v4、MinimapLocalizer、V8 策略与模拟门禁，不向设备发送任何按键）：

1. **历史 12 张大世界真机截图离线回归（本轮实测）**：
   - `12 / 12` 全部准确识别为 `OPEN_WORLD_GAMEPAD`（置信度 `0.8575–0.97`）且 `world = true`；
   - 修复低亮度教程遮罩下的暗红血条识别（`frame04_t20_20min.png` 实图血量 `4183 / 16732 = 25.0%`，修复前两条路径均误报 `0.0` 且 `world = false`，修复后双路径对齐为 `0.26` 且 `world = true`）；
   - `MinimapLocalizer` 全图无先验匹配 `12 / 12` 全部锁定，实测 `NCC = 0.714–0.935`（均值 `0.81`）；
   - 模拟手柄未连接时 `ActionGate` `12 / 12` 全部拦截（`allowed = false`）。
2. **此前 6 张私有真机截图观察记录（待用新版分类器与夜间小地图补强后复测）**：
   - 加载、开门、月卡、奖励四个界面此前归为 `UNKNOWN`（新版分类器已补齐暗色加载、夜间/黄昏开门、16:10 银蓝月卡与获得物品横幅并在 `AgentUpgradeVerificationTest` 通过回归，待真机原始截图复测）；
   - 夜间城镇触屏大世界两帧此前全图定位无匹配（新版 `MinimapLocalizer` 已新增自动中心校准、金黄图标屏蔽、夜间亮度混合 NCC 与 4px 全局步长，待原图复测）。

当前默认 Android 单测共 67 项（63 项通过，0 失败，4 项跳过：3 项默认关闭的在线 API 冒烟测试 + 1 项需传 `-PdeviceFrames` 的真机截图探针），调试 APK 与 Lint 均 0 错误通过。Python / Colab GPU 侧已在现役 Tesla T4 会话 `jepa-p2d`（`PyTorch 2.14.1+cu130, CUDA: True`）实测跑通：
- 全套 `ml/test_pipeline.py` 与 `ml/test_colab_job.py`（含 `export_android_json` / `export_android_v5_json` Schema 校验）全部通过；
- 修复 Colab Jupyter Contents API 将二进制 `.ts` 当作 TypeScript 文本解码报 `HTTP 400` 的真实下载缺陷（统一改为 `policy_ts.pt` / `vision_ts.pt`）；
- 通过 `ml/colab_job.py --session jepa-p2d` 端到端跑通 V9 GRU-IQL（5 轮 CUDA）与 V5 多帧视觉（5 轮 CUDA）合成训练并完整回传 `latest.pt / metrics.json / *.pt / *_ts.pt / *_android.json`；
- 从真实 PyTorch 2.14.1 导出 `V9-GRU`、`V9-TCN`、`V9-MLP` 与完整 `48×28×9` `V5-CNN` 权重与前向基准，经 Android JVM `AgentUpgradeVerificationTest` 校验全通道误差 `< 1e-4`。

设备已有的 4,430 条旧 64 维记录均缺会话、时间戳、横轴与显式终止字段，因此严格训练可用量为 0。该文件没有任何一条 `d=1` 记录。3,630 条样本中记录的生命值处于 0 到 30% 之间，需核查是否来自同一段低血量操作，避免把单一分布当作完整任务。没有提交、上传截图或原始回放。后续重点见[当前限制](KNOWN_LIMITATIONS.md)。
