# 战斗队伍配置与单模型训练

## 本版能做什么

以 `2adbaf1` 为基线，原来的战斗专家按帧数轮换角色，换人后默认释放 E，普攻一次连续发送三次 B。它没有用上仓库中的战斗策略网络。清场确认期间还可能触发巡逻转向。新版本按截图重新判断，每个动作结束后回中，切人、释放技能和清场分别等待后续画面确认。

推荐先通过队伍规则验收，再评估一个共享 GRU。目标提取复用 HUD 扫描，地形复用已有的行走视觉模型。没有额外部署锁敌网络。战斗 GRU 同时预测动作和摇杆，规则保留队伍顺序、角色绑定、按压时长、技能可用性和危险地形的最终决定权。仓库没有可直接用于该队伍的实战 V2 权重。

## 配置一支队伍

[farmer-pad 星扩散示范分析](STAR_SWIRL_ROTATION.md) 给出了实录时间表、派生 E 的条件和一份四角色候选轴。

[双布局标定与触屏识别实验](COMBAT_HUD_CALIBRATION.md) 记录了图标裁剪、切人时间窗、离线训练和安卓回放方法。触屏感知权重只用于离线分析。

复制 [配置样例](combat_team.example.json) 为 `combat_team.json`。样例中的角色、时长、阈值只用于演示文件格式。先核对实际手柄方向绑定和技能机制，再换成自己的配置。每次启动任务时读取一次。

| 入口 | 配置、权重和回放所在目录 |
| --- | --- |
| 默认 Android 应用 | `/sdcard/Android/data/com.teyvat.companion/files/` |
| Android 实测版（`-PfarmerPad=true`） | `/sdcard/Android/data/com.teyvat.companion.field/files/` |
| 调试入口 CampRun | 当次指定的 `/data/local/tmp/jev_camp_<数字>/` |

原版签名不可用时，可在 Windows 用 `.\gradlew.bat -PfarmerPad=true :app:assembleDebug` 构建独立的“提瓦特助手·实测”。该包有独立的悬浮窗与 Shizuku 授权，用同一调试签名更新即可保留配置。首次安装后将 [星扩散配置](combat_team.star_swirl.json) 放到实测版目录并命名为 `combat_team.json`。确认另一版已经停止控制，再启动任务。日志应显示 `战斗策略 RULES · 18 步连招`。

- `members` 必须包含上、右、下、左四个方向，键值分别为 1、3、5、7。`name` 只用于显示。程序通过三名后台队友不同的方向键反推当前角色。换队或调整位置后要更新文件。单靠方向键无法发现配错角色。
- `eCooldownMs` 和 `qCooldownMs` 是每个角色各自的冷却下限。只有图标也显示就绪才允许按键。短按 100 ms，长按由 `holdMs` 指定，支持 300 到 1500 ms。只支持单键按压，不含蓄力瞄准和特殊派生操作。
- `shieldMs` 大于零表示该角色的 E 提供护盾，最多配置一位。长按开盾需要同时填写 `holdMs`，并将技能步写成 `HOLD_E`。无护盾队伍应省略 `shieldMs`。当前不识别实际盾量、破盾或治疗效果。
- `rotation` 支持 `E`、`HOLD_E`、`Q`、`ATTACK`。每个普通攻击步发送三次 B。技能图标未就绪时，可选步直接跳过，必选步最多等 900 ms 再复核。队友血条短时读不到时先普攻，随后重新观察，不能据此盲切。
- `alignX` 是首次对准的水平偏差上限，中心为 0，左右边界为 −1 和 1。已锁定的相邻血条样本可多容忍 0.05 偏差。连续三次同向校正无明显改善后，如目标仍在前方且地形和体力允许，斜向短步接近，随后重看画面。此处无法区分重叠敌人的身份。
- 可选的单步 `minBarY` 表示敌方血条中心附近在屏幕上的最低纵向比例，从上到下为 0 到 1。例子为 `{"key":1,"move":"E","minBarY":0.4}`。仅在相同镜头俯仰和类似敌人体型的录像中标定后使用。它是画面条件，无法换算成游戏米数。目标偏高时，只有地面可走、无明显水域或断崖、无明显阻挡且体力充足才短步靠近。每次 190 ms，最多三次，纵向进展少于 0.008 时停步。默认值 0 关闭这一功能。

缺少有效配置时保留观察、转向、普攻、受击闪避及可验证的紧急换人，禁用角色专属技能。方向键不全、重复或角色不稳定时也会限制技能。

## 现场决策与脱战

1. 先处理游泳、低血量和换人确认。低于 38% 时仅切到方向明确且血量更高的队友。换人后通过后台三名队友的方向键反推上场角色。超过 1.1 秒未确认，计划内换人可重试一次，仍失败则暂时禁用该方向 4.5 秒。
2. 同一角色单帧掉血超过 4.5 个百分点，或血量低于 `shieldBelow` 时，优先检查盾辅与冷却。技能图标从就绪变成未就绪后开始估计护盾窗口。紧急防护可以在目标偏离中心时触发。跨角色血量不作为受伤反馈。
3. 每次按键完成后松开，再取新帧。失去交战信号后停止攻击和巡逻，清营需连续六帧有效安静画面，还要有营地附近的战斗记录、有效距离和落地证据。掉帧、菜单、弱敌情指示都会打断计数。一次脱战不等同于击杀成功。
4. 红色特效、残血短条、重叠血条和复杂地形仍会影响检测。目前没有敌人身份跟踪、元素附着、韧性、无敌阶段和伤害数字识别。画面变化较大时先检查录像和回放，再调整阈值。

在 `TeyvatBrain` 日志中，`combat=CAST_...` 只代表决策。核对后续同角色的 `cast_check`。E 观察图标变暗或派生图标变化（`dim`、`glyph`）。Q 通常需要相隔 80 至 750 ms 的两次变暗观测，若中途 HUD 消失并在按键至少 900 ms 后回到同角色，则可用恢复后的暗图标确认（`hud_return`）。`timeout`、`slot_changed` 表示缺少释放证据，不记完整冷却。以上都不能证明伤害命中或实际盾量。回放训练时不要把所有按键直接标成成功释放。

## 从规则采集到模型接管

| mode | 行为 |
| --- | --- |
| RULES | 默认。用规则收集基线，任务不加载战斗权重 |
| SHADOW | 加载同目录 `jev_combat_policy.json`，只记录模型建议，按规则操作 |
| ACTIVE | 置信度至少 0.55 时可微调转向和接近力度、提前防护或侧闪、等待或插入普攻。推迟输出最多连续两次，不允许越过技能顺序或自行生成方向键 |

权重缺失、结构不匹配、动作顺序错误均回退规则。旧 20 维 V1 仍可离线训练，不能驱动 V2。新回放为 `jev_combat_replay.jsonl`，和导航数据分开。采集前移走同名旧版日志。遇到人工干预、误锁、切错人或无效动作时把对应行标成 `overridden: true`。仅模仿自动规则日志会复制规则的局限，改善时机需要有经验玩家的校正标签，或经复核的更好动作。

V2 共 64 维。索引 0–19 是旧版血量、威胁、就绪、地形和节奏，20–31 是当前角色、后台方向、目标横向误差、血条长度和对齐，32–43 是计划角色、护盾、待确认动作、阶段、目标纵向位置和接近条件等，44–47 是计划动作，48–63 是按方向排列的盾时长、长按时长和剩余冷却。动作顺序以 [combat_schema.py](../ml/combat_schema.py) 为准。`prediction` 是建议动作编号，−1 表示未推理，`source` 标记本次实际控制来源。`terminated` 表示本段结束。

训练器至少要求两个独立任务、八条有效样本，这是管线检查的最低要求。按任务拆分训练和验证，按交战段、终止标记、无效行和时间缺口切断序列。游泳、被覆盖和未执行的动作不作为示范。训练使用分类和摇杆回归损失，回放中的 reward 不参与行为克隆。

在项目根目录使用已配置 ADC 的 Colab CLI 环境。先运行打包检查，确认数据正确后去掉 `--dry-run` 发起训练。

```bash
python ml/colab_job.py --auth adc --combat-data data/jev_combat_replay.jsonl \
  --encoder gru --hidden-dim 48 --seq-len 8 --epochs 30 --batch-size 64 --seed 42 --dry-run
```

本地训练和 Android 导出校验可使用以下命令。

```bash
python ml/train_combat_policy.py --data data/jev_combat_replay.jsonl \
  --out-dir build/combat-policy --arch gru --hidden-dim 48 --seq-len 8 --epochs 30
./gradlew :app:testDebugUnitTest -PcombatPolicyDir=build/combat-policy \
  --tests '*CombatSafetyTest.optionalExportedCombatPolicyMatchesPythonParity'
```

48 隐层 GRU 加 11 类动作头和 3 维摇杆头共有 17,918 个参数，纯 FP32 参数约 70 KiB。JSON 解析和运行时内存另计。端侧每个战斗观察帧最多推理一次，任务切换、掉帧和画面中断时重置记忆。训练只看有限窗口，部署连续保留状态，长遭遇需单独检查漂移。

## 真机验收

同一队伍、营地和镜头设置下分别复跑 RULES、SHADOW、ACTIVE。分开统计方向误差、由发现目标到首次有效命中的耗时、切人确认失败率、空放 E/Q、错序、续盾间隔、敌人消失后的多余输入、退出耗时与误清场次数。对照逐帧视频检查实际效果，不能只看动作分类准确率。

在 farmer-pad 上分别量取抓帧、HUD 提取、地形网络、战斗推理、门禁与手柄写入的 p50/p95，记录长时间发热和掉帧。优先比较 48 隐层 GRU 与同宽 MLP。只有实战收益稳定且端侧开销可接受才启用主动控制。若主要错误来自目标漏检，优先改进视觉证据和标注。

## 下一步实战指导

截至 2026-12-30，`jev_combat_replay.jsonl` 已自动累积 **1,326 条 `combat_v2` 样本（20 个独立会话）**，Colab T4 上 48 隐层 GRU 达 `val_loss=0.8144 / val_acc=71.37% / stick_mae=0.1055`（Kotlin 对齐 `4.92e-7`），但核心技能样本（`CAST_SKILL_E=15`、`SHIELD_OR_HEAL_SKILL=4`、`CAST_BURST_Q=3`）仍偏稀缺，`FACE_TARGET + WAIT_OBSERVE` 占 85%。按以下四步高效攒高质量战斗经验并平滑升级：

1. **定向高密度清营采样（提高 E/Q/闪避占比）**：满血状态下使用 `CLEAR_CAMP` 轮换近战营地、远程丘丘人、木盾/岩盾怪与水边营地，每次运行自动追加至 `/sdcard/Android/data/<包名>/files/jev_combat_replay.jsonl`；
2. **定期拉取并云端复训对照**：
   ```bash
   adb -s farmer-pad:5555 pull /sdcard/Android/data/com.teyvat.companion/files/jev_combat_replay.jsonl build/device-audit/
   python3 ml/colab_job.py --combat-data build/device-audit/jev_combat_replay.jsonl \
     --out-dir build/colab-combat --encoder gru --hidden-dim 48 --epochs 40 --seed 42
   ./gradlew :app:testDebugUnitTest --offline -PcombatPolicyDir=build/colab-combat/<job>/combat_gru_42 \
     --tests "*CombatSafetyTest.optionalExportedCombatPolicyMatchesPythonParity"
   ```
3. **先 `SHADOW` 后 `ACTIVE` 灰度验证**：把通过数值对齐（`<1e-4`）的 `jev_combat_policy.json` 推到设备目录，先将 `combat_team.json` 中 `mode` 改为 `"SHADOW"` 跑 3–5 个营地核对一致率与护盾/技能建议，确认零误切、零落水且清营更快后再切 `"ACTIVE"`；
4. **突破规则天花板**：后续在 `train_combat_policy.py` 引入基于 `cast_check` 成功、敌方血条掉血速率与低掉血清营的加权/离线 RL（AWR/IQL），并支持旁路录制人工手柄示范，让模型学到超越规则的聚怪、闪避与爆发时机。
