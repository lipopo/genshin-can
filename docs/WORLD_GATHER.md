# Android 小地图全域采集

下一阶段的[3D 视觉标注与轻量坐标控制](GATHER_3D_VISION.md)已以渐进灰度模式接入 APK（详见[空间架构](GATHER_SPATIAL_ARCHITECTURE.md)、[平滑运动控制](GATHER_MOTION_CONTROL.md)、[Colab 训练报告](GATHER_SPATIAL_TRAINING.md)与[测试验收指南](GATHER_SPATIAL_FIELD_REPORT.md)），默认保持 `gather_mode=LEGACY` 原有控制器。本文的命令和结果对应已实现的采集流程。

从这里开始可以在 Android 端完成一次有上限的材料采集。助手根据小地图选点，接近后检查选中行，按下 X 后再核对获得提示。电脑只用于可选的安装、启动和读日志。运行采集不需要 Python、Colab 或重新训练模型。

已在 farmer-pad 的蒙德、璃月地表验证部分材料。首次建议选视野开阔、附近能看到薄荷的区域。[已知限制](KNOWN_LIMITATIONS.md#world-gather)列出不适合直接放开的场景，[后续任务](REPAIR_PLAN.md#world-gather)给出验收方法。

## 安装与准备

1. 已安装实测版可直接进入第 2 步。首次构建先按[项目指南](PROJECT_GUIDE.md)配置 JDK 17、Android SDK 35 和 ADB。以下命令在仓库根目录的 PowerShell 中执行。用 `adb devices -l` 第一列中状态为 `device` 的设备标识替换示例值。

   ```powershell
   adb devices -l
   $serial = 'farmer-pad:5555'
   .\gradlew.bat -PfarmerPad=true :app:assembleDebug
   adb -s $serial install -r app/build/outputs/apk/debug/app-debug.apk
   ```

2. 启动 Shizuku，为「提瓦特助手·实测」授权，另在 Android 设置中允许该应用显示在其他应用上层。实测版包名为 `com.teyvat.companion.field`，可与普通版 `com.teyvat.companion` 共存。两版分别保存权限、队伍配置和账本。遇到签名不一致时先确认包名与签名，保留原安装和数据。
3. 切回原神，进入中文大世界，关闭地图、对话和奖励页。确认角色已落地、小地图可见，使用 Xbox 手柄布局。采集期间助手会操作角色，遇敌可能进入战斗。需指定队伍技能轴时先核对[战斗配置](COMBAT_POLICY.md)。接管前先展开 JEV 悬浮球点「急停」。

## 在设备上启动

**首次单点试跑**　在原神前台执行下面的命令。它会从当前坐标选择最近的可用薄荷点，最多巡查 1 点、执行 120 个决策帧，关闭传送。点数限制不限制移动距离。如果目标很远，可随时急停。

```powershell
adb -s farmer-pad:5555 shell am start -W -n com.teyvat.companion.field/com.teyvat.companion.MainActivity --ez start_overlay true --ez move_to_back true --es start_mission WORLD_GATHER --es gather_material 薄荷 --ei gather_stops 1 --ei max_ticks 120 --ez allow_teleport false
```

**直接使用悬浮球**　展开 JEV，点「全域采集」或「采风车菊」。两者均允许传送，默认不限制点数，受决策帧预算限制。只需打开悬浮球时，可使用下面的命令，不会启动采集。

```powershell
adb -s farmer-pad:5555 shell am start -W -n com.teyvat.companion.field/com.teyvat.companion.MainActivity --ez start_overlay true --ez move_to_back true
```

**全目录自主选点**　原神位于前台且手柄模式已就绪时，可以执行下面的指令。省略材料名，助手会从内置地表目录中选择目标。每次完成一个点都会重新定位和评分，允许传送。下面设置了 620 个决策帧，不限制点数。预算用完后可以用同一命令续跑。

```powershell
adb -s farmer-pad:5555 shell am start -W -n com.teyvat.companion.field/com.teyvat.companion.MainActivity --ez start_overlay true --ez move_to_back true --es start_mission WORLD_GATHER --ez allow_teleport true --ei gather_stops 0 --ei max_ticks 620
```

**从指定神像出发**　在上面的全目录命令末尾加 `--ei start_statue_id 13` 可从风起地七天神像开始。保留 `--ez allow_teleport true`。助手先核对小地图位置，必要时传送，确认全队血条后重新选点。起点只处理一次，不会每采一个点都返回神像。未指定时从当前位置开始。此选项不会缩小材料目录。

- `gather_start` 中的 `items=*` 表示启用全目录。目录只包含已收录的地表材料。全目录选点没有保证每次遍历所有国家。
- `gather_plan` 记录本次选点的起始坐标、小地图匹配度和选点耗时（毫秒）。助手对全体待巡点评分，用地图网格查找 28 单位内的邻近材料、160 单位内的传送锚点。选完点会重新读帧后再动作。
- `shizuku_rebind` 表示授权可用但连接超时。助手仅重建自己的连接一次。若仍失败，核对 Shizuku 管理器服务和系统组件状态。曾在设备上观察到管理器的 `ShizukuManagerProvider` 被禁用，表现为已授权、无法连接手柄。助手不会自动改变系统组件设置。

**多材料试跑**　下例允许传送，合计最多巡查 3 个点。以下所有命令都使用示例设备标识。普通版需将组件名改为 `com.teyvat.companion/com.teyvat.companion.MainActivity`，并同步替换账本路径中的包名。

```powershell
adb -s farmer-pad:5555 shell am start -W -n com.teyvat.companion.field/com.teyvat.companion.MainActivity --ez start_overlay true --ez move_to_back true --es start_mission WORLD_GATHER --es gather_material 风车菊,薄荷 --ei gather_stops 3 --ei max_ticks 180 --ez allow_teleport true
```

| 参数 | 含义 |
|---|---|
| `gather_material` | 省略时选择全目录。材料中文全名按半角或全角逗号分隔，未知名称会报错。 |
| `gather_stops` | 本轮巡查点数上限，含空点和受阻点。默认 0，表示没有点数上限。 |
| `start_statue_id` | 可选起点神像，需启用传送。13 为风起地，19 为晨曦酒庄。无效的正整数 ID 会阻止启动。 |
| `gather_account` | 可选账号隔离标识，默认 `default`（兼容根目录旧账本）；非默认账号隔离存储于 `gather_profiles/<id>/`（含独立账本、障碍记忆与区域收益统计）。 |
| `gather_isolated_only` | 可选布尔值，默认关闭。仅在 `SPATIAL_SHADOW` 下筛选独立材料点，按完整目录判断同名邻居，冷却中的邻居仍参与计数。只用于提高无歧义站位数据的采样效率。 |
| `max_ticks` | 决策帧预算，默认 15,000。即使未设点数上限，到达预算仍会停止；若超时前角色正处于攀爬状态，会自动执行最多 4 拍安全下撤（`gather_timeout_descend`）并强制归零手柄。 |
| `allow_teleport` | 命令行默认关闭。开启后由路径规划器决定是否值得传送。 |
| `gather_mode` | 空间与平滑控制灰度档位，默认 `LEGACY`（原有控制器）；可选 `SPATIAL_SHADOW`（旁路记录不控手柄）、`SPATIAL_ASSIST`（仅确认同层地面短段启用五次平滑接近）、`SPATIAL_FULL`（事件驱动 3D + 空间站位记忆复用 + 侧向绕行 + 平滑控制）。也可在悬浮球面板实时切换。 |
| `spatial_debug` | 默认 `false`。设为 `true` 时在可折叠悬浮面板遥测区显示空间状态、附着面、高差、站位距离、缓存剩余 TTL 与 3D 推理跳过率（不遮挡或污染画面采样区）。 |

## 停止、核对与续跑

下面两条命令只读日志和账本。首次结算前设备上可能还没有账本文件。

```powershell
adb -s farmer-pad:5555 logcat -d -s TeyvatBrain:I | Select-String 'gather_|FINISH|定位'
adb -s farmer-pad:5555 shell tail -n 15 /sdcard/Android/data/com.teyvat.companion.field/files/gather_ledger.csv
```

- 展开悬浮球点「急停」。原神离开前台、入口有奖励弹窗或定位恢复失败时，检查 `FINISH` 后的原因，恢复大世界后再启动。采集任务不会替你领取空月祝福。启动命令返回 `Status: ok` 只说明 Android 收到了启动请求。
- 以最近一次 `gather_start` 为起点。按同一个点位 ID 核对 `gather_target`、`gather_press` 和 `gather_result`。相邻的 `gather_receipt` 行记录同名材料的前后数量。看到数量增加（如 `before=0 now=1`）且结果为 `RECEIPT`，才计入自动确认次数。日志可能含上轮记录，账本也会跨轮次累积。
- 重新发起相同任务时，助手按当前坐标和账本重新排序。已结算点按下表的等待时间暂时跳过。未结算点可能再次出现，上一轮剩余步数和操作进度不会延续。

| 遇到的情况 | 排查和处理 |
|---|---|
| 没有 `gather_start` | 核对包名、悬浮窗和 Shizuku 授权、游戏前台状态及启动日志。命令必须包含 `--ez start_overlay true`。 |
| 材料名报错 | 从 [gather_surface.csv](../app/src/main/assets/map/gather_surface.csv) 第二列复制中文全名。名称列表中只要有一个未知项就会被拒绝。 |
| 到达附近没有按 X | 核查选中行、材料名、角色姿态和高差。若只有 NPC、烹饪提示或墙上的闪光，不应手动补按来制造成功样本。 |
| 已按 X，结果为 `UNVERIFIED` | 对照按键前后左侧获得提示，保留证据。该结果不自动计入成功，等待重试即可。 |
| `BLOCKED` 或 `TIMEOUT` | 查看最后的定位、`gather_climb`、界面与预算日志。确认角色是否落地，再选择开阔区域短测。 |

## 如何判断进展

1. `gather_start` 给出材料筛选结果。每次完成一个点，助手按新的小地图坐标选择待巡点，输出 `gather_target`。基础代价是直线距离。如果 100 单位内同一种材料已有两个搜索未果的点，对这种材料增加 75 单位的临时选点代价。只改变顺序，不从目录删除目标。悬崖、隔岸等差异由后续路径规划处理。
2. 首次定位需要足够强的小地图匹配。重启后可以使用最近 15 分钟的可靠位置缩小搜索范围，弱匹配还需要连续两帧一致。失锁时先松开摇杆，必要时打开大地图配准，关闭后重新核对小地图。大地图中心不能单独授权移动。
3. 进入 19 个地图单位范围后改为短步搜索，每一步重新计算距离和朝向。靠近目标后，按以该点为中心、半径为 4 和 7 的两圈位置补查。14 单位内可用四向闪光调整方向，最多接受 8 次闪光观测。闪光短暂消失时可沿用最多 2 帧记忆。闪光只提供方向，无法判断材料种类。计划内材料要求距离不超过 13 且选中行匹配材料名。少于三个字的材料需要连续两次识别。沿途出现其他材料时，只有小地图匹配度至少 0.60、附近 9 单位内存在符合本轮筛选的待巡点、连续两帧精确读到该材料，才允许优先拾取。日志中的 `enroute` 表示原目标，原目标会保留在待巡列表中。通用交互提示、烹饪和 NPC 不能触发采集。战斗优先于拾取。
4. `gather_press` 只记录按键。对比按键前后左侧同名材料和数量，新增数量才记作 `RECEIPT`。两次读数之间失去画面、提示消失或只到达坐标均不能算成功。OCR 使用随应用打包的中文模型。
5. 设备文件 `gather_ledger.csv` 按点位 ID、毫秒时间戳、结果追加。下次启动跳过尚在等待期内的点。同名材料相距很近时仍分开记录。中断时未结算的目标允许重试。正常结算时，全部巡查点有回执才算成功，只有部分点有回执算部分完成，巡查后没有回执判为失败，没有可用目标则报告阻塞。

| 结果 | 证据 | 再试间隔 |
|---|---|---|
| RECEIPT | 看到了新增的同名材料数量 | 48 小时 |
| UNVERIFIED | 发送过 X，缺少新增数量证据 | 10 分钟 |
| EMPTY | 至少两帧接近目标，搜索结束仍未确认材料 | 30 分钟 |
| BLOCKED | 规划失败、无法接近，或墙面材料与鸟蛋无法确认高度 | 5 分钟 |

以上间隔是助手的重试策略。一次 `RECEIPT` 只代表一次可见拾取反馈，无法证明整株、整个区域或整张地图已清空。

### 近点受阻

- 距目标仍有至少 8 个地图单位，连续 4 次未比历史最佳距离缩短超过 2 个单位时，记录 `gather_detour`，最多交还徒步导航 9 次决策。回到 8 单位内恢复短步搜索。
- 距目标 12 单位内，攀爬时连续 4 次观测与首个停滞点相距不超过 6 单位，且角色两侧背景变化均小于 12%，触发 `gather_climb=DESCEND`。每次沿墙下移 550 毫秒，松开摇杆后重看画面。连续两帧脱离攀爬、腾空、滑翔和水中姿态后标记本点受阻。最多尝试 8 次，最后松杆再等 3 帧攀爬动画。体力不足或仍挂在墙上则停止本轮，不主动跳下。
- 目标在 12 单位外时需要连续 8 次停滞观测才下撤。若同一轮任务两次下撤的落地点相距不超过 12 单位，停止任务，避免换点后仍在同一建筑上循环攀爬。

### 跌落与低血量

攀爬结束后助手会松杆观察。在过渡帧识别到明显落差，会把该点记为受阻。小地图不能直接读出高差，这个保护无法排除所有跌落。

采集期间，在非战斗地面移动阶段，若连续两帧可靠读数都显示当前角色血量低于 30%，会暂停移动。开启传送且仍有生命值时，每轮最多尝试一次传送至同图层最近的七天神像。重新定位并确认全队血条后才会恢复选点。关闭传送、重复低血量或无法确认补给时会停止。可查 `gather_health` 和「神像补给检查通过」日志。

## 数据和验收范围

目录取自[米游社提瓦特地图](https://webstatic.mihoyo.com/app/ys-map-cn/index.html#/map/2)的[公开点位列表](https://waf-api-takumi.mihoyo.com/common/map_user/ys_obc/v1/map/point/list?map_id=2&app_sn=ys_obc&lang=zh-cn)。当前快照筛选出 91 种材料、18,435 条地表候选记录。仅覆盖主地图 2 的第 0 层，排除特殊标记、分组点和已知需要额外技能的材料。地图元数据可能未标明山洞、高差、采集条件或角色解锁状态。目录数量不代表真机可达数量。

- `tools/gather_catalog.mjs` 读取 `build/gather/` 内的公开点位、标签树和地图信息响应（`official.json`、`labels.json`、`info.json`），生成 `gather_surface.csv` 和所需图块列表。
- `tools/gather_features.mjs` 使用 Node.js、FFmpeg 和同版本的 `build/gather/tiles/<列>_<行>.webp` 生成 `gather_tiles.bin`。当前版本为 `bd70cde160dbd523926208d9fa8961a1`。APK 内含生成好的文件，设备运行时无需访问地图 API。
- 原有地形成本网格只覆盖部分区域。补充图块扩展了定位范围，无法保证每个点均有可行的地形路线。旧网格外、跨海、树上和崖壁材料应分别做真机验收。
- `GatherRouteTest` 检查点位去重、导航窗口、续跑、计数与交互限制。原底图外的两个冷启动测试直接使用图块合成画面，用于检查坐标换算和跨区域搜索，无法覆盖真实 HUD 遮挡。
- 通过 `-PdeviceFrames=<目录>` 启用 `DeviceFrameProbeTest` 设备回放。可选 `gather.csv` 每行填图片名、界面枚举。五列时另填参考 X、Y 和误差上限，三列时第三列填选中行的纵坐标比例或 `NONE`。回放目录还需含原有的 `frame*.jpg` 或 PNG 样本。
- 真机验收应保留同一轮的目标 ID、提示行、按键、数量变化和账本结果。至少覆盖普通材料、相邻同名材料、非材料交互、战斗中断、失锁恢复和再次启动。单元测试通过不能替代这一步。

## farmer-pad 全目录实测（2026-12-31）

首次在璃月使用全目录运行，启用传送，未指定材料。助手加载 18,435 个点，首轮选点耗时 442 毫秒，实际走访 8 个点，收到 3 次同名数量增长回执，均与设备账本一致。薄荷 #9416、甜甜花 #9398 各 1 件，琉璃袋 #41792 在攀爬时采到 1 件。该轮未发生跨区传送。

首个蘑菇点遇帐篷遮挡，自动下撤并换点。最后在琉璃袋 #1166 处因攀爬停滞终止。该轮之后增加了沿途拾取和导航请求下撤的处理。出现 `gather_climb=REQUEST_RETREAT` 后，按新一帧姿态决定是否下撤。连续两帧确认落地才可结算换点，低体力或未确认落地时保留停止保护。

第二轮从崖壁续跑，小地图匹配度 0.84，读到上轮 3/8 统计。角色翻过崖顶后跌落，生命值降到 621/20082。实测时主动中止采集，单独调用 Android 神像传送，明蕴镇落地后画面确认生命值恢复为 20082/20082。之后接入上述低血量保护。此次回满血由单独的神像指令触发，尚未以真机跌伤验证新加的自动触发路径。

明蕴镇复测时，鸟蛋 #8860、蘑菇 #8811、鸟蛋 #8812 的平面坐标相差不到 4 单位，三点都没有获得回执。随后尝试琉璃袋 #1470，第 145 帧仍在攀爬，任务以 `TIMEOUT` 结束。预算用尽会停止输入，不能保证角色已落地。续跑前先检查姿态。

针对重叠点，连续两个未采获点相距不超过 10 单位时，暂时给后一个点周围 18 单位内的候选增加 75 单位代价。不同材料也参与此判断，候选仍留在目录中。下一次成功采获时清除这项区域降权。小地图仍无法确定垂直高度。

**指定起点跨区测试**　使用全目录指令，保留传送，改用 `--ei max_ticks 180`，分别指定起点与巡查上限。以下两轮由操作员选择起点，传送、回血检查、选材、移动和拾取均由 Android 执行。

- `--ei start_statue_id 13 --ei gather_stops 3`。从明蕴镇传往风起地。准星到目的地的距离从 1,637 缩短至 23 单位后进一步复核，落地定位为 (516, 384)，匹配度 0.927。当前角色从 16280/20082 回满血。助手首次绕行爬上神像，自动下撤后换点。风车菊 #17944、鸟蛋 #7733 受阻，薄荷 #26782 搜索未果，0 回执，结果为 `FAILED`。
- `--ei start_statue_id 19 --ei gather_stops 4`。从风起地传往晨曦酒庄。落地定位为 (-172, 460)，匹配度 0.863。风车菊 #11061 与 #11060 先后触发同名数量增长，分别为 0 → 1 和 1 → 2。#11059 和 #11058 虽多次接近平面坐标，但未出现同名交互，均记为 `EMPTY`。最终 4 点、2 次回执，结果为 `PARTIAL_SUCCESS`。

## farmer-pad 实测记录（2026-12-30）

实测版由 Android 端选择目标和操作手柄。以下均为蒙德地表短程样本。时间来自设备日志，画面观察与应用结果分列保留，避免事后改写账本。

| 轮次 | 现场观察 | 助手结果 |
|---|---|---|
| g9a | 近点停滞，红色场景误触发战斗。角色最终走到薄荷旁，OCR 读成 `>薄荷` | 4 点受阻，最后 1 点在决策预算耗尽时中断 |
| g11a | 画面可见薄荷 ×1、日落果 ×1。设备把数量读成 `薄荷1` 和 `日落果 1` | 9201、9223 标为待核验，9225 搜索未果 |
| g12a | 甜甜花两次实际拾取，按键后分别用 585、586 毫秒读到同名数量从 0 变为 1 | 20060、20058 记为 RECEIPT，9208、20061 搜索未果 |
| g14a | 无缓存启动，遇敌后切入战斗，随后恢复蘑菇 9033 路线。经验和摩拉未计入材料 | 4 点均未确认采集。旧版把零回执标为部分完成，已修正 |
| g15a | 树下拾取蘑菇 ×1，数量分隔符被识别为逗号、顿号或空白 | 9078 记为 RECEIPT，9117、9070、9106 搜索未果 |
| g16a | 白萝卜点前受阻。转向甜甜花时，晚霞误触发战斗 | 11724 受阻，随后中止。已要求疑似血条相对上下两侧有明显红色峰值 |
| g17a | 8090 触发绕障后登上平台，距离从 12.8 缩至约 3.9，随后挂在屋檐下 | 8052 搜索未果，8090 攀爬保护停机。近点距离未能识别高度差 |
| g18a | 重新启动后锁定同一目标，沿墙下撤 8 次，停机后画面确认落地，生命值 19811/19811 | 8090 记为 BLOCKED。旧版在落地动画完成前停止判定，后续增加松杆观察期 |
| g19a | 自动换至第二个慕风蘑菇点。木架下角色手脚仍在运动，中央画面变化较大 | 11717 搜索未果，988 触发攀爬保护，未结算。后续将背景变化与角色动画分开 |
| g21a | 同一木架处中央运动值 0.256，背景变化 4.3%。下撤两次后连续两帧确认落地，自主换点 | 988 记为 BLOCKED。新目标 11720 距离 33 单位，仍在原建筑下受阻，暴露远距离保护缺失 |
| g22a | 重启后仍选中 11720。距离 29.1 单位，背景变化 2.3%，触发 6 次下撤后出现 WAIT、SKIP。画面确认恢复站立，生命值 19811/19811 | 11720 记为 BLOCKED。单点任务 0 回执，以 FAILED 结束 |
| p0-b0 (83045a2) | 清泉镇 4 点地面基线（胡萝卜/蘑菇/松果）。`9050` 蘑菇与 `6051` 松果自动确认；`9048` 真实闪光收敛至 `x=0.289` 撞上限被放弃；`9046` 误闪光拉偏且绕障耗光 28 搜索步 | `9050`、`6051` 记为 RECEIPT，`9048`、`9046` 记为 EMPTY，2/4 自动确认 |
| p0-v1 (`stageA_p0_v1`) | 引入 `VisualTargetTracker` 与 `LocalObstacleMemory`。`6051` 松果立即自动确认；`6058` 松果首帧命中后惯性过冲丢失；`8004` 爬崖体力耗尽触发硬停 | 巡查 8 点，`6051` 记为 RECEIPT，0 误交互；暴露同类聚集换点、仰角看天与爬崖硬停未记账 |
| p0-v4 (`stageAB_p0_v4`) | 补齐同类聚集加权、过冲微回退、低体力提前下撤与障碍落盘。`592` 借 `VISUAL_LOCK+mem` 精准走到墙面慕风蘑菇前；`11721` 连续识别为 `慕凤蘑菇`；`8090→8052` 完整触发安全下撤并写入 `gather_obstacles.csv` 后落地停机 | 巡查 5 点，0 误交互、0 阵亡，暴露 `风↔凤` 单字 OCR 混淆与长名双帧等待 |
| p0-v5 (`stageB_philanemo_v1`) | 上线 ≥4 字单字易混容错、3 字以上选中行首帧确认按 X 与安全攀爬墙面拾取。`988`、`11720` 安全下撤换点；`调查` ×1 与 `蘑菇` ×5 零误按；`11718` 攀爬房墙时实机采到 **慕风蘑菇 ×1**（`climb=true`，585ms 读到 `慕风蘑菇 1`） | 巡查 6 点，**`11718` 慕风蘑菇记为 RECEIPT**（首次真机自主采集墙面材料），`988`/`11720` 记为 BLOCKED |
| p0-v6 (`stageAD_p0_v6`) | 验证 `LocalObstacleMemory` 毫秒时钟落盘与换点重复障碍保护。从房檐攀爬下撤落地站稳，`gather_obstacles.csv` 持久化 `(200,354) count=2` | 巡查 2 点均记 BLOCKED，按重复同区保护安全落地停机，随后补齐 `OverlandPilot` 接入 `flankGoal` |
| p0-v7 (`stageAD_windwheel_v7`) | 风起地神像周边风车菊测试。`#1083` 触发 `gather_detour flank=(489,373)` 实机绕障将距离由 `12.7` 收敛至 `4.7`；遇敌自主切战斗放 E/Q 后，五星爆发动画期过亮帧被误判 `TITLE_OR_DOOR` 中止采集 | 巡查 3 点记 EMPTY，暴露 `CombatRuntime.deferBurstUi` 需放行爆发窗内 `TITLE_OR_DOOR` 假阳性 |
| p0-v8 (`stageAC_windrise_v8`) | 补齐 `deferBurstUi` `TITLE_OR_DOOR` 防护后风起地 8 点连采（薄荷/甜甜花/风车菊）。`#1078` 读到 `风车菊` 即刻按 X 并在 575ms 核验入包并触发同类聚集优先；`#1083` 由 `VisualTargetTracker`（`VISUAL_LOCK + mem=true`）将距离从 `4.55 → 0.86 → 0` 引导后 565ms 核验入包。`gather_probe` 46 样本 `age_p50=131ms / p95=141ms` | **巡查 8/8 点全部完成（`PARTIAL_SUCCESS`），`#1078`、`#1083` 风车菊 2 次按 X 全部 `RECEIPT`（100% 核验转化），0 误按、0 受阻、0 阵亡、35.0°C** |
| p1-t1 (`p1_t1_bg_resume`) | 上线 `GatherAccountScope`、`GatherRegionStats` 与 `GatherRouteScorer`。第一段切至系统设置后 4 秒内触发 `FINISH [BLOCKED] 原神已离开前台，停止采集`；第二段切回原神使用 `account=p1_verify` 续跑 4 点，`#1083` 风车菊借 `VISUAL_LOCK` 于 1099ms 自动核验入包，并独立落盘 `gather_profiles/p1_verify/{gather_ledger,gather_stats}.csv`，`default` 账本行数 34→34 零污染 | **切后台零盲操验证通过 + 账号隔离验证通过 + 4/4 点完成（`#1083` 记为 RECEIPT）** |
| p1-t2 (`p1_t2_cross_region_tp_v2/v3`) | 使用 `account=p1_verify` + `allow_teleport=true` 测试跨区 `小灯草`（751u 外奔狼领）。`GatherRouteScorer` 正确输出 `tp=true` 选中 `#17932`；首测暴露大地图失败退出未等待关图与手柄磁吸偏移，修复 `closeMapToOpenWorld()` 并在 v2 验证失败退图后安全恢复徒步/接战，随后补充 11px 磁吸确认放行；v3 运行中设备前台切至用户语音应用，前台保护再次零干扰停机 | `GatherRouteScorer` 传送折算与安全退图已实机验证；完整跨区落地采获待设备空闲后补跑一轮确认 |
| demo-s1/s2 (`live_demo`) | 两阶段全程端侧自主演示（`account=live_demo`，电池 100%，29.0–35.0°C）：S1（195s）大地图退图后从风起地沿道路徒步抵达清泉镇/晨曦酒庄岔路口，途中自主清理 3 次遇敌且零卡死；S2（225s）多材料连采同步触发动态评分（`ter/cl`）、2 次战斗抢占与爆发切镜保护（`burst_hud_wait`）、5 步收敛 `VISUAL_LOCK`、`#10639` 攀爬受阻下撤并落盘 `gather_obstacles.csv`、相邻材料 `甜甜花×5` 零误按，切换 `#68086` 后 577ms 自动确认 `甜甜花1`（`RECEIPT`） | **独立账号 `live_demo` 全模块联调通过（4 点结算、`#68086` 记 RECEIPT、2 处障碍与 3 组区域统计独立落盘，0 阵亡、0 误交互）** |

## 下一步实战指导

### 1. 日常采集怎么跑最稳（推荐命令）
- **多账号隔离短途连采**（不干扰默认账本与 `.field` 数据）：
  ```bash
  adb -s farmer-pad:5555 shell am start -W -n com.teyvat.companion/com.teyvat.companion.MainActivity \
    --ez start_overlay true --ez move_to_back true \
    --es start_mission WORLD_GATHER --es gather_account main_daily \
    --es gather_material "风车菊,薄荷,甜甜花,蘑菇,松果" \
    --ei gather_stops 10 --ei max_ticks 360 --ez allow_teleport false
  ```
- **墙面特产专项**（清泉镇/蒙德城墙 `慕风蘑菇`）：保持体力充沛且先站在建筑区附近，建议 `gather_stops 6`、`max_ticks 240`、`allow_teleport false`。
- **随时急停与核账**：点击悬浮球「急停」，或切出原神前台（4 秒内自动释放手柄停机）；核对账本与区域收益：
  ```bash
  adb -s farmer-pad:5555 shell "tail -n 20 /sdcard/Android/data/com.teyvat.companion/files/gather_profiles/main_daily/gather_ledger.csv"
  adb -s farmer-pad:5555 shell "cat /sdcard/Android/data/com.teyvat.companion/files/gather_profiles/main_daily/gather_stats.csv"
  ```

### 2. 跨区传送抽屉校准（待补 1 项精准修复）
- 实测中奔狼领锚点磁吸定位已触发按 `B`，但 `isTeleportDrawerVisible` 在该锚点误判未弹出抽屉而退回徒步。下一步在打开奔狼领锚点传送抽屉时抓 1 帧原图，核对右侧抽屉亮度/图标锚点阈值并纳入 `DeviceFrameProbeTest`，即可打通全图无人工跨区传送连采。

### 3. 模型闭环升级节奏（采集 + 跑图 + 战斗）
1. **每次跑图/采集结束后**，拉取最新的 `jev_rl_replay_64d_v2.jsonl` 与 `jev_combat_replay.jsonl`，先跑 `python3 ml/data_validator.py` 确认 `is_clean=true`；
2. **导航策略升级**：当前 16,843 条 64D 实测数据训出的 V9 GRU-BC 测试集误差已较旧基线下降 **68.1%**（`score=0.2038`，Kotlin 对齐 `2.68e-7`），下一步先通过 `SHADOW` 旁路对比 V8+V4，再评估小步长 `ACTIVE` 灰度；
3. **战斗经验积累**：见 [COMBAT_POLICY.md](COMBAT_POLICY.md#下一步实战指导)。

上述 P0+P1 实机迭代合计新增 **6 次独立自动确认回执**（`蘑菇 #9050`、`松果 #6051`、`慕风蘑菇 #11718` 首次墙面攀爬实采、`风车菊 #1078`、`风车菊 #1083` ×2；另含 `stageA_p0_v1` 复测 `松果 #6051`），全程 0 误按非目标提示、0 阵亡、温度 33.0–36.2°C、近点决策中位数 `131 ms`（P95 `141 ms`）。另通过 `tools/desensitize_gather_replay.py` 生成本地脱敏回放包（12 帧脱敏画面 + 22 条提示 + 6 组真实回执），经 `DeviceFrameProbeTest -PdeviceFrames=build/gather-replay-desensitized` 全量通过。离线全量单测增至 **171 项**。

上述轮次的获得提示合计对应 5 件材料，其中 3 件由助手自动确认，另 2 件由画面核对。最后两轮验证的是脱困，未验证慕风蘑菇采集成功。建筑附近仍可能从地面反复接近墙上或屋顶的候选坐标。早期版本只在地面检查选中行，后续版本已支持攀爬拾取。后续需保存候选材料的高度或附着面信息，识别可接近的一侧，并验证绕开同一障碍后能否实际拾取。

最终实测版运行 164 项测试，160 项通过，4 项可选测试跳过，涉及 Colab 导出对照和在线接口。真机验证了下撤及换点。连续两次在同一区域下撤后终止任务的分支只有单元测试覆盖。

在 g9a、g11a、g12a 三轮中，从 `gather_probe` 取样，画面解码前到近点决策的耗时中位数依次为 816、140、132 毫秒。超过 750 毫秒的样本分别为 28/34、0/12、0/21。三轮路线、场景与取样数不同，不能据此推断全地图性能。修复保留输入时限，只在局部定位失败后才进行一次全局搜索。

战斗误触回放可在真机回放目录放入 `gather_bars.csv`，每行填图片名与期望结果，以逗号分隔，不写表头。例为 `g16a-024.jpg,false` 和 `g14a-021.jpg,true`。本地回放使用 7 帧晚霞负例和 8 帧战斗正例。

闪光回放使用同一目录下的可选 `glints.csv`。正样本每行填写图片名、参考像素 X、参考像素 Y，负样本填写图片名和 `NONE`。树叶高光、角色特效、交互文字、获得提示都应作为负样本。

攀爬回放使用 `gather_climb.csv`，每行填写前帧文件名、后帧文件名、背景是否静止，逗号分隔，不写表头。每次比较角色两侧共 560 个采样点，按平均亮度校正天气变化后统计亮度差超过 12 的比例。该检测只用于采集途中的脱困判断，不估计材料所在的高度。

| 前帧 | 后帧 | 背景是否静止 |
|---|---|---|
| g19a-029.jpg | g19a-032.jpg | true |
| g19a-038.jpg | g19a-040.jpg | true |
| g18a-008.jpg | g18a-012.jpg | false |
| g19a-007.jpg | g19a-010.jpg | false |
