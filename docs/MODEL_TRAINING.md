# 用 Colab CLI 训练 Jev V9 和 Tiny CNN V5

当前 Android 版本继续加载 `app/src/main/assets/models/` 下的 V8 和 v4 JSON。下面的流程将候选保存在独立目录。训练、选模、验证端侧输入输出和发布是四个独立步骤。[项目指南](PROJECT_GUIDE.md)给出了构建命令，[回归结果](PERFORMANCE_REPORT.md)记录了固定条件下的基线。

## 1. 先通一遍云端流程

以下命令从仓库根目录运行。使用 Linux、macOS 或 Windows 的 WSL。Python 3.10 以上即可做本地校验，正式训练通过 [Google 官方 Colab CLI](https://github.com/googlecolab/google-colab-cli) 执行。这套流程不挂载 Drive，无需 Notebook。使用项目内已安装的 CLI 时，可以跳过安装。

```bash
# 已有项目环境
source build/colab-venv/bin/activate
colab version
colab sessions
```

新机器可用 `uv tool install google-colab-cli`。也可在仓库中单独创建环境，后者会随清理 `build/` 一起删除。

```bash
python3 -m venv build/colab-venv
source build/colab-venv/bin/activate
python -m pip install google-colab-cli
colab sessions
```

首次登录按 CLI 提示在本机完成 Google 授权。**在一个新终端再次执行 `colab sessions`，确认无需重复授权**。如果 WSL 提示没有可用的系统密钥环，先配置并解锁桌面 Secret Service，或按[官方 ADC 说明](https://github.com/googlecolab/google-colab-cli#global-options)配置 Application Default Credentials。使用 ADC 时先用 `colab --auth adc sessions` 检查，然后给以下训练命令加 `--auth adc`。不要把令牌、授权码或密钥文件放入仓库。

### WSL 重复登录

如果上一条命令已成功授权，下一条却仍提示 `No recommended backend was available`，说明当前命令无法通过系统密钥环复用令牌。可选择 [Google Cloud CLI](https://docs.cloud.google.com/sdk/docs/install-sdk) 的 ADC 模式。按官方要求先确认授权范围，在私人终端执行登录，浏览器返回的代码只填回本机终端。已有 ADC 的机器应先检查 `colab --auth adc sessions`，以免更改已有登录。

```bash
# 当 gcloud 已在 PATH 中时直接使用 gcloud。以下是项目机器的用户级安装示例。
GCLOUD="$HOME/.local/share/jev-colab/google-cloud-sdk/bin/gcloud"
"$GCLOUD" auth application-default login --no-launch-browser \
  --scopes=openid,https://www.googleapis.com/auth/cloud-platform,https://www.googleapis.com/auth/userinfo.email,https://www.googleapis.com/auth/colaboratory
build/colab-venv/bin/colab --auth adc sessions
python3 ml/colab_job.py --auth adc --demo policy --dry-run
```

从根目录的 PowerShell 也能使用 `wsl -d Debian -- ./build/colab-venv/bin/colab --auth adc sessions`。启动器优先查找 PATH 内的 `colab`，找不到时尝试项目的 `build/colab-venv/bin/colab`。ADC 身份可能被同一用户的其他 Google 工具使用。若不再需要，可以在确认没有其他任务使用它后运行 `gcloud auth application-default revoke`。

### 提交样例任务

```bash
python3 ml/colab_job.py --demo policy --dry-run
python3 ml/colab_job.py --demo policy --encoder gru --algo bc --epochs 1
python3 ml/colab_job.py --demo vision --epochs 1
```

第一条只在本机检查打包和参数。后两条分别启动临时 T4，消耗账号额度，远端生成 6 组共 48 条合成转移及 36 组三帧色块。程序按 `new → upload → exec → download → stop` 调用 CLI。使用已有 GPU 时加 `--session 你的会话名`，该会话不会被脚本关闭，数据和输出会留在 `/content/jev-…/`。不指定现有会话时，每个任务仅释放自己创建的运行时。进程被强制结束或网络中断时，使用 `colab sessions` 和 `colab stop -s 会话名` 检查并释放自己的临时任务。

本地结果在 `ml/artifacts/colab/jev-*/`。每次运行分配独立目录。`metrics.json` 记录实际分组、配置、数据指纹、最佳轮次与测试结果。`latest.pt` 用于续训，`policy.pt` 或 `vision.pt` 保存最佳参数，`policy.ts` 或 `vision.ts` 是经过 Python 重载对照的 TorchScript。样例仅检验流程，任何样例分数都不用于评估游戏效果。

## 2. 采集真实样本

优先在有权限的环境里录制短任务。先用[设备画面回归](PROJECT_GUIDE.md#设备画面回归)检查界面、血量和定位，再测试短距离动作。按地形分开记录直路、转角、墙边、临水、爬升、掉落、卡住后恢复、低体力、战斗打断与截图失败。每段注明设备、分辨率、游戏版本、控制方式、区域、任务预算、结束原因和人工干预。保留失败段，人工接手时切断轨迹。训练前人工抽查场景和动作是否匹配。

- 工作流在有效定位后记录跑图，定点导航记录动作发出前的位置与观测。自由探索没有真实目标距离，默认不产出导航训练集。
- 记录器写入应用外部专属目录的 `jev_rl_replay_64d_v2.jsonl`。它与旧的 `jev_rl_replay_64d.jsonl` 分开。仅安装新版本并使用对应入口后才会出现新文件。
- `s` 是当前策略输入，`s2` 来自下一次观测。写入成功的控制请求不代表游戏接受了动作。`dur_ms` 是指令计划时长，脉冲释放、采帧和系统调用延迟尚未逐条对齐。
- 截图失败、切换专家和脱困会断开待写转移。取消或超时缺少下一帧时舍弃最后一个待写动作。`DATA_CUT` 表示数据边界，不能当成功。定点导航的里程推算与真实位置可能有偏差，应人工确认终点。
- 回放只包含结构化状态。V5 仍需额外采集脱敏图像和人工标签。不要上传账号信息、原始 UID、聊天、设备日志和授权凭据。上传前检查数据文件中的所有扩展字段。

在安装和授权均完成后，使用 Windows PowerShell 从指定设备复制文件。下面的参数由 `adb devices -l` 决定。文件为累积写入，多次导出同一文件时不要简单拼接。

```powershell
adb devices -l
New-Item -ItemType Directory -Force ml/data | Out-Null
$device = Read-Host "输入 ADB 设备序列号"
adb -s $device pull /sdcard/Android/data/com.teyvat.companion/files/jev_rl_replay_64d_v2.jsonl ml/data/raw.jsonl
```

## 3. 先校验，再分组

```bash
python3 ml/data_validator.py ml/data/raw.jsonl --clean-out ml/data/checked.jsonl
python3 ml/data_validator.py ml/data/checked.jsonl
python3 ml/reward_engine.py
```

源文件有错误时第一条返回非零，即使已经生成了候选清洗文件。先记录拒绝比例，定位错误来自哪个版本或会话，检查截断是否合理。不能因为清洗后的文件能通过校验就丢掉源文件。原始文件与输出文件必须不同。字段按每行一个 JSON 对象组织。

| 字段 | 约束和含义 |
|---|---|
| `s`、`s2` | 两组 64 个有限数字，顺序由 [GenshinFrameFeatures.toFloatArray](../app/src/main/java/com/teyvat/companion/core/shizuku/GenshinFeatureExtractor.kt) 定义 |
| `session`、`specialist`、`ts`、`ts2` | 两个非空字符串、毫秒级整数时间。结束晚于开始，单步不超过 10 秒，同一会话不得重叠 |
| `m`、`rx`、`ly`、`lx`、`mask`、`rt` | 原始模式 0–10，执行摇杆在 −1 到 1 之间，整数掩码 0–65535，RT 在 0 到 1 之间。兼容缺失 RT 的旧行，屏蔽相应监督 |
| `raw_*`、`overridden`、`exec_mode` | 分开保留建议和执行动作。规则改写后缺少明确执行模式时，跳过该行模式监督，保留轴和按键监督 |
| `r`、`terminated`、`truncated`、`d` | 有限奖励、两个互斥布尔值。若含 `d`，它必须等于两种结束标志的逻辑或转成的整数。详见[奖励说明](REWARD_DESIGN.md) |
| `route` | 推荐用去标识的路线组名，同一路线的重复采样应共用一组。一个会话只对应一组。Android 默认没有这个字段，需按采集记录补充 |

相邻行要满足前一行 `ts2` 等于下一行 `ts`，且 `s2` 与下一行 `s` 每维相差不超过 0.0011。时间空隙、会话变化、专家切换和坏行都会切段。状态不连续会额外报告错误。只有 `s,s2,m,rx,ly,mask,r,d` 的旧文件可用于描述统计，缺少左摇杆横轴、会话和真实终止语义，不能靠补零、顺序编号或复制末帧恢复。

训练、验证、测试至少各一组。默认按会话隔离，若同一路线有多次重复，使用 `--group-by route`。固定随机种子后取约 15% 组做验证、约 15% 组做测试，其余训练。先切组再生成重叠窗口。至少三个组只是运行下限。正式实验要另留从未调参的地区或设备作为最终验收集。同一随机种子下先横向比较，跨种子时检查分组变化。

## 4. 训练策略

```bash
python3 ml/colab_job.py --dataset ml/data/checked.jsonl --encoder mlp --algo bc --epochs 20 --seed 42 --dry-run
python3 ml/colab_job.py --dataset ml/data/checked.jsonl --encoder mlp --algo bc --epochs 20 --seed 42
python3 ml/colab_job.py --dataset ml/data/checked.jsonl --encoder gru --algo bc --epochs 20 --seed 42
python3 ml/colab_job.py --dataset ml/data/checked.jsonl --encoder gru --algo iql --epochs 20 --seed 42
```

上面是可复现的起始配置。确定主实验分组后，对所有命令使用同一分组方式。每次只改一个因素，先对照 MLP 与 GRU 的 BC，再固定编码器对照 IQL。数据足够且需要降低延迟时加入 TCN。默认窗口 8、隐藏宽度 192、批量 128、折扣 0.99、学习率 0.0003。显存不足先降低 `--batch-size`，使用新的实验目录，保留原始配置。

输入为 `[B,T,72]`。前 64 维是状态，后 8 维按 `rx, ly, lx, RB, A, X, B, RT` 编码上一动作。片段左侧补零，不把当前动作送给当前策略。按钮掩码分别是 128、1、8、2，RT 按 0.5 二值化。模型输出 11 个模式概率、3 个连续轴和 5 个按键概率。LB、方向键、精确脉宽和 UI 操作仍需独立处理。

| 算法 | 用何种信号学习 | 使用条件 |
|---|---|---|
| BC | 执行动作的监督损失 | 先看人工示范与规则接管的分布。用旧策略动作训练会继承原有偏差 |
| AWR | 已终止训练片段的折扣回报与价值差 | 训练分组里必须有观测到终止的轨迹。检查是否只留下成功段 |
| IQL | 双 Q、期望分位价值回归、下一状态的 TD 目标、优势加权策略 | 终止停止自举，截断保留已观测下一状态。对奖励与状态连续性要求高 |
| CQL | 此处为采样保守正则的实验实现，每条样本比较 10 个随机动作 | 与同数据上的 IQL 对照。不能仅凭损失变低判断安全性 |

模型选择只用验证集。策略分数为三轴平均绝对误差的均值、按键错误率、可用模式错误率之和，越低越好。若全部标签被接管，模式准确率为 null。查看 `modes_labeled` 和每轴 MAE，单靠按键准确率会掩盖稀有的开翼、松手和交互动作。发布前另算分场景召回和误触，尤其低体力入水、贴墙和高处下落。

## 5. 训练视觉模型

在 `ml/data/vision/` 中放置已脱敏的截图和 `manifest.jsonl`。每行按时间从旧到新列出三张不同图像，标签对应最后一帧。所有文件必须在清单目录或其子目录。相同路径不能跨路线，复制、裁剪和相邻帧也要人工归入同组。

```json
{"route":"harbor-night-01","frames":["a.png","b.png","c.png"],"target12":[0.9,0.7,0.5,0.1,0.2,0.5,0.8,0.3,0.9,0.1,0.0,0.1],"hard_negative":true}
```

前七个数表示从左到右扇区开阔度，之后是地面可走、死墙、跌落、水面和可攀矮沿。范围 0–1。难负样本如玻璃栏杆、水面反光和暗处门洞会获得双倍损失权重。逐帧 RGB 双线性缩放到 48×28，归一到 [−1,1] 后沿通道拼接成 `[B,9,28,48]`。

```bash
python3 ml/colab_job.py --manifest ml/data/vision/manifest.jsonl --epochs 20 --seed 42
```

按验证 MAE 保留最佳轮次，验证集 MSE 选择温度，测试集查看逐通道 MAE 与扇区命中率。温度缩放作用于可通行性输出。不确定性头尚未接入手机门禁，需另校准拒动阈值，对照误停率和危险漏检率。

## 6. 续训、验收和回滚

```bash
python3 ml/colab_job.py --dataset ml/data/checked.jsonl --encoder gru --algo iql --seed 42 \
  --epochs 40 --resume ml/artifacts/colab/jev-实际任务号/gru_iql_42/latest.pt
```

`--epochs` 是目标总轮数。续训只用本人可信的 `latest.pt`，模型、优化器、目标网络、随机数状态和最佳参数一并恢复。数据指纹或关键超参数不符时停止。每轮检查点先落在远端运行时，正常结束再下载，执行异常会尝试抢救最近一轮。虚拟机丢失或本地进程被强杀时不能保证取回。长任务适合使用已命名会话，另开终端用 `colab download -s 会话名 /content/任务号/out/模型目录/latest.pt 本地路径` 定期保存。

1. 留存代码提交号、数据指纹、分组、训练配置、验证结果与失败场景。不要用测试结果反复调参。
2. `python3 ml/eval_parity.py` 输出在用 V8 的 Python 参考值及视觉文件元数据，配合 Android JVM 对照测试。它不验证 V9。V9 的 `metrics.json` 中有 `probe.x` 和对应输出，需实现新端侧推理适配器，复现历史窗口、归一化、按钮解码和重置行为，对比同输入所有输出。V5 还需单独准备图像对照。
3. 用固定预算和相同路线对照规则基线与当前模型。回放只能验证历史动作一致性。验收还要看完成证据、误触、碰撞、接管、实机采帧到执行的 P95 延迟和内存。当前 JVM 多种子评测只加载 V8。
4. 先观察建议，再在可人工接管的环境做短程测试。定位丢失、控制权冲突、非预期界面、掉帧或资源确认时停止。保留旧 APK 和原始 JSON，出现回归就切回基线。`.pt` 或 `.ts` 文件不能直接覆盖 Android 的 JSON 资产。

---

## 7. Jev V10 视觉航点与 V9 10D 视觉分支训练入口

完整的真实设备训练记录、1,016 标签 11 路线消融实验 A–F、14,707 条轨迹 V9+10D 视觉分支对比及 `farmer-pad:5555` 望舒客栈桥段三方案实测结果详见 [V10_TRAINING_REPORT.md](V10_TRAINING_REPORT.md)。

### 7.1 采集、标注与校验视觉航点数据集

```bash
# Linux/WSL 旁路采集真实脱敏 48x28 航点观测（不替换已安装 App）
./tools/run_overland.sh --serial farmer-pad:5555 --steps 120 --waypoint-mode SHADOW --run

# 检查已采集会话分布并启动本地浏览器标注工具（支持单点、多候选、null、场景类别与反事实方向对照）
python3 ml/waypoint_annotator.py inspect build/overland
python3 ml/waypoint_annotator.py serve \
  --trace ml/data/waypoints/bridge/waypoints.jsonl \
  --labels ml/data/waypoints/labels.jsonl --route bridge
python3 ml/waypoint_annotator.py validate ml/data/waypoints/labels.jsonl
```

### 7.2 通过 Colab CLI 训练 V5 视觉航点与消融实验 A–F

```bash
# 本机打包与数据完整性 dry-run（检查 >=3 独立路线、无跨路线会话泄漏、可达/null 均衡）
python3 ml/colab_job.py --auth adc --waypoint-labels ml/data/waypoints/labels.jsonl \
  --ablation calibrated --stack-frames 3 --no-point-weight 1.5 --epochs 40 --seed 42 --dry-run

# 正式提交 Colab GPU 训练并自动下载 latest.pt / waypoint.pt / metrics.json / jev_waypoint_v5.json / waypoint_parity.txt
python3 ml/colab_job.py --auth adc --waypoint-labels ml/data/waypoints/labels.jsonl \
  --ablation calibrated --stack-frames 3 --no-point-weight 1.5 --epochs 40 --seed 42

# 在同一路线划分上批量运行消融 A-F 及 3 随机种子（42/7/13）
python3 ml/run_v5_real_ablations.py --labels ml/data/waypoints/labels.jsonl \
  --out-dir ml/artifacts/waypoint_real_v5 --epochs 40 --batch-size 32
```

### 7.3 将真实 V5 航点特征接入 V9 10D 视觉分支并验证端侧一致

```bash
# 用已验证的 V5 waypoint.pt 提取实机配对 10D 视觉目标特征（goalVisible 显式置 0 掩码）
python3 ml/build_v9_visual_dataset.py \
  --overland-dir build/overland \
  --waypoint-ckpt ml/artifacts/waypoint_real_v5_r2/E_calibrated_s42/waypoint.pt \
  --base-replay ml/data/replay/jev_rl_replay_64d_v2.jsonl \
  --out ml/data/replay/v9_real_visual.jsonl

# 第一阶段冻结主干仅训练零初始化 10D 视觉残差层，第二阶段可选联合微调
python3 ml/train_jev_v9_temporal.py --dataset ml/data/replay/v9_real_visual.jsonl \
  --encoder gru --algo bc --visual-goal-branch \
  --backbone ml/artifacts/v9_real_visual_r2/gru_bc_base/policy.pt --freeze-backbone --epochs 15

# Android Kotlin <-> Python 数值一致性验证（V5 < 1e-5，V9+10D < 1e-4）与实机热力图验收
./gradlew :app:testDebugUnitTest -PdeviceFrames=ml/artifacts/waypoint_real_v5_r2/E_calibrated_s13 \
  --tests "*OverlandPilotTest.optionalExportedHeatmapMatchesPython" --offline
./gradlew :app:testDebugUnitTest --tests "*AgentUpgradeVerificationTest" --offline
cp ml/artifacts/waypoint_real_v5_r2/E_calibrated_s13/jev_waypoint_v5.json app/src/debug/assets/models/jev_waypoint_v5.json
./gradlew :app:assembleDebug --offline
./tools/run_overland.sh --serial farmer-pad:5555 --steps 60 --waypoint-mode SHADOW --heatmap --run
./tools/run_overland.sh --serial farmer-pad:5555 --steps 60 --waypoint-mode ACTIVE --heatmap --run
```

---

## 8. JEV-MoE V1 统一稀疏混合专家模型训练入口

完整架构、Colab Tesla T4 同活跃参数量 MoE vs Dense 对比结果、三域专家路由矩阵、INT8 量化误差与端侧延迟详见 [JEV_UNIFIED_MOE.md](JEV_UNIFIED_MOE.md)。

```bash
# 本机三域数据校验与打包 dry-run（导航 64D + 战斗 combat_v2 64D + 3D 空间采集视觉）
python3 ml/colab_job.py --unified-moe \
  --moe-nav build/device-audit/jev_rl_replay_64d_v2.jsonl \
  --moe-combat build/device-audit/jev_combat_replay.jsonl \
  --moe-spatial build/spatial-data/clean_spatial.jsonl \
  --moe-arch moe --moe-experts 6 --moe-top-k 2 --epochs 35 --seed 42 --dry-run

# 提交 Colab T4 GPU 正式训练并下载 FP32/FP16/INT8 Android JSON 及三域一致性探针
python3 ml/colab_job.py --unified-moe \
  --moe-nav build/device-audit/jev_rl_replay_64d_v2.jsonl \
  --moe-combat build/device-audit/jev_combat_replay.jsonl \
  --moe-spatial build/spatial-data/clean_spatial.jsonl \
  --moe-arch moe --moe-experts 6 --moe-top-k 2 \
  --epochs 35 --batch-size 48 --seq-len 8 --seed 42 --out-dir build/moe-models

# 运行 Android 三域 PyTorch<->Kotlin 数值一致性（<1e-4）与 INT8 延迟回归测试
./gradlew :app:testDebugUnitTest --tests "*JevUnifiedMoETest" --offline
```
