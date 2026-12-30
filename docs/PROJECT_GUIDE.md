# 从仓库到可验证的版本

仓库包含 Android 助手、离线决策实验室和 Python 训练工程。使用源码压缩包时直接在解压后的根目录运行构建命令，跳过克隆步骤。第一次运行建议先构建调试版，进入「我的 → 决策实验室」，选择风起地采集预设，先单步检查动作，再运行完整回合。实验室可在无游戏、无账号、无 Shizuku 的环境运行。它使用合成几何生成观测，不能测量真实截图识别率。

要在真机运行 `WORLD_GATHER`，请按[Android 自主采集指南](WORLD_GATHER.md)安装并授权实测包。实验室的风起地预设不会操作游戏，也不会写入真机采集账本。

## 获取与构建

需要 Git、JDK 17、Android SDK Platform 35 和 Build Tools。将 `JAVA_HOME` 和 `ANDROID_HOME` 指向本机安装目录，或使用 Android Studio 配置项目的 `local.properties`。首次构建需要网络下载 Gradle 和依赖。下列 Windows PowerShell 命令在新目录执行。

```powershell
git clone https://github.com/lipopo/genshin-can.git
cd genshin-can
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
```

在 macOS 或 Linux 上使用 `./gradlew`。调试 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。测试和静态检查结果分别位于 `app/build/reports/tests/testDebugUnitTest/index.html` 与 `app/build/reports/lint-results-debug.html`。默认不运行联网 API 冒烟测试。构建和离线实验不需要任何账号凭据。

## 按问题定位代码

| 目标 | 入口 | 检查要点 |
|---|---|---|
| 确认项目功能与依赖 | [README](../README.md)、[Android 构建配置](../app/build.gradle.kts) | 账号、角色、抽卡、兵棋和模型模块分别验收 |
| 定位宏观任务 | [MacroPlanner](../app/src/main/java/com/teyvat/companion/core/agent/MacroPlanner.kt) | 预算、前置、任务终态，区分规划结果与实际执行 |
| 查看技能切换 | [SkillSystem](../app/src/main/java/com/teyvat/companion/core/agent/SkillSystem.kt)、[OutcomeVerifier](../app/src/main/java/com/teyvat/companion/core/agent/OutcomeVerifier.kt) | 遇敌、恢复、回执去重、空目标 |
| 排查动作 | [UnifiedNavigationCore](../app/src/main/java/com/teyvat/companion/core/agent/UnifiedNavigationCore.kt)、[ActionGate](../app/src/main/java/com/teyvat/companion/core/agent/ActionGate.kt) | 对照原始建议、规则改写、拒绝原因和实际动作 |
| 寻找运行入口 | [Brain](../app/src/main/java/com/teyvat/companion/core/shizuku/AgentWorkflowBrain.kt)、[Guided](../app/src/main/java/com/teyvat/companion/core/shizuku/GuidedJevNavigator.kt)、[Direct](../app/src/main/java/com/teyvat/companion/data/repository/ShizukuAutomationRepository.kt) | 同一套权重可能拿到不同目标、定位和视觉信息 |
| 调查模型与训练 | [记录器](../app/src/main/java/com/teyvat/companion/core/shizuku/JevRlReplayLogger.kt)、[训练指南](MODEL_TRAINING.md) | 检查数据是否连续、训练集隔离、候选模型输出和回滚 |
| 复查评估逻辑 | [EvaluationLab](../app/src/main/java/com/teyvat/companion/core/agent/EvaluationLab.kt)、[测试目录](../app/src/test/java/com/teyvat/companion/core/agent) | 对照相同起点、任务、预算和失败注入，按场景查看结果 |

## 设备画面回归

先使用设备上有权限采集的截图。目录放在 Git 忽略的 `build/` 内，只读取以 `frame` 开头的 PNG、JPG、JPEG 文件，按文件名排序。用 `frame01__OPEN_WORLD_TOUCH.png` 这样的文件名可额外校验人工标注的屏幕类型。测试只在电脑上运行，模拟手柄未连接，绝不向设备发按键。

```powershell
adb devices -l
New-Item -ItemType Directory -Force build/frames | Out-Null
$device = Read-Host "输入设备序列号"
# PowerShell 7.4 以上支持保留原生程序输出的二进制字节
adb -s $device exec-out screencap -p > build/frames/frame01.png
.\gradlew.bat :app:testDebugUnitTest --tests "*DeviceFrameProbeTest" -PdeviceFrames=build/frames
```

查看输出的 `PROBE` 行。先对照真实画面检查界面、血条、定位相关分数与建议模式。没有定位时会输出 `ncc=null`。回放固定取当前朝向作为假设目标，没有实机路线、动作历史或延迟信息。它也无法验证 Shizuku 手柄写入、自动恢复或最终到达。需要采集真实训练数据时，使用[训练指南](MODEL_TRAINING.md)中的新格式。

通过画面验证后，建议先在安全位置、正常生命值和稳定定位下做一个短程任务。观察按键释放、前后台切换、弹窗、停止和异常中止。每轮都记录任务前后可见证据。没有授权的资源操作应留给人工处理。运行长期测试前检查设备温升、截图耗时、端到端延迟和输入响应。

## 怎么判断一个版本值得保留

1. 先运行默认测试与 Lint，记录提交号、构建环境、测试失败和跳过项。
2. 用固定种子复现一条失败轨迹。保存触发条件、最后有效观测、模型建议、接管者及结果。比较改动前后相同条件下的首个差异。
3. 再运行多种子对照。任务成功看可验证增量，超时与取消单列。若测试要求抢占而任务提前结束，标为事件未触发。一个种子的高分不能代表跨场景表现。
4. 新模型保存在候选目录。先完成 Python 指标、端侧数值对照、相同资源预算下的评估，再决定是否修改运行入口。保留基线权重与构建记录。
5. 发布或分享项目时只包含必要的源码、测试、说明和授权资产。真实回放、截图、登录信息、签名文件、本地 SDK 路径和大体积检查点不应随 Git 提交。
