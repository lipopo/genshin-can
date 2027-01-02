# 提瓦特自用助手 (TeyvatCompanion)

纯本地直连的 Android 原生（Kotlin + Jetpack Compose）原神个人数据助手。无后端服务器、无第三方中转，所有登录凭据通过 Android Keystore (`EncryptedSharedPreferences`) 加密保存在本机，业务数据存储在本地 Room SQLite 数据库。

## 决策系统与模型训练

**Android 自主采集** · [安装、单点试跑和结果核对](docs/WORLD_GATHER.md) · [已知限制](docs/KNOWN_LIMITATIONS.md#world-gather) · [后续任务与验收条件](docs/REPAIR_PLAN.md#world-gather)

建议先在蒙德开阔地测试一个地面材料点。悬浮球的「全域采集」允许传送，候选目录覆盖 91 种材料。真机已验证部分地面和墙面材料、指定神像跨区传送、回血和重新选点。屋顶及连续自主跨区采集仍待验证。

[采集近场设计 · 3D 视觉标注与轻量坐标控制](docs/GATHER_3D_VISION.md) 现已实现端侧与训练闭环（详见[空间架构](docs/GATHER_SPATIAL_ARCHITECTURE.md)、[轻量坐标与平滑运动控制](docs/GATHER_MOTION_CONTROL.md)、[空间数据集规范](docs/GATHER_SPATIAL_DATASET.md)、[Colab T4 训练与量化报告](docs/GATHER_SPATIAL_TRAINING.md)及[测试与实机验收报告](docs/GATHER_SPATIAL_FIELD_REPORT.md)），提供 `LEGACY`（默认基线）、`SPATIAL_SHADOW`、`SPATIAL_ASSIST`、`SPATIAL_FULL` 四档渐进控制开关。生产环境默认继续加载稳定 Jev V8 与 Tiny CNN v4，实验 INT8 空间候选模型隔离存放在 Debug 资源目录。

[战斗队伍配置和单模型训练](docs/COMBAT_POLICY.md) 介绍四人队伍绑定、开盾和技能顺序、目标对齐、脱战确认及 Colab 验收。

[自主徒步实测与调试入口](docs/OVERLAND_FIELD_TEST.md) 记录了风起地至须弥路线的现场问题、停滞预测、训练过滤和安全停机方法。

[方向引导与视觉航点实验](docs/JEV_VISUAL_WAYPOINTS.md) 包含七扇区对照、旁路采集、V5 二维落点训练、Android 数值校验和主动控制开关。默认关闭。

[JEV-MoE V1/V2 统一稀疏混合专家与自进化闭环](docs/JEV_UNIFIED_MOE.md) 完成三阶段架构升级：**阶段 A** 声明式 UI 路由图与操作前后核验（`UiRouteGraph` + `TransitionVerifier` + 漂移熔断）；**阶段 B** JEV-MoE V2 统一单模型（低频 3D 视觉 Token 缓存 + 高频 16D 运动学/空间记忆注入 + 自监督 12D 可通行性头，INT8 仅 619 KB）；**阶段 C** 局内持久化走廊/障碍记忆 + 有界在线 `MoERouterBandit` + 无监督/自监督离线 IQL RL 与防遗忘冻结专家续训。默认 `UnifiedMoEMode.OFF`，支持 `--es moe_mode SHADOW`。

[外接显示器战术 HUD 仪表盘](docs/EXTERNAL_HUD.md) 在 App 后台运行且接入外接屏时自动抢占副屏渲染提瓦特实时大地图（坐标网格、GPS 轨迹、A* 路径、目标信标与空间记忆网格）、JEV 实时输入与 MoE 六专家路由、双摇杆直通/规则接管对比及自进化趋势，并支持通过悬浮球开关与一键抢占（不新增 App 内入口，不影响主屏游戏焦点）。

第一次使用请从[项目运行与验收指南](docs/PROJECT_GUIDE.md)开始。训练前先读[数据采集、训练和模型验收](docs/MODEL_TRAINING.md)，再进入 [ML 工程](ml/README.md)。默认应用加载仓库自带的 Jev V8 与 Tiny CNN v4，离线实验室无需连接游戏。训练入口使用 [Colab CLI](ml/colab_job.py)，发布前请查看[回归报告](docs/PERFORMANCE_REPORT.md)和[已知限制](docs/KNOWN_LIMITATIONS.md)。

## 核心功能

1. **单手机「点一点」扫码登录（国服全自动闭环）**
   - 调用官方二维码接口生成登录码，支持**一键保存二维码到相册并拉起米游社 App**（单台手机即可在相册识别确认）。
   - 自动完成 `GameToken → SToken (v2) → LToken v2 / CookieToken v2`（`ma-cn-session/app/exchange`，兼容旧版兜底）。
   - 自动拉取设备指纹 (`device_fp`) 与绑定角色列表，无需手输 UID。
2. **抽卡记录分析与 UIGF v4 互通**
   - **一键同步（SToken）**：直接调 `binding/api/genAuthKey` 签发 `webview_gacha` 专用 `authkey`，分页限频（400ms）拉取 `getGachaLog`，按流水号 `id` 在本地 Room **增量秒更**。
   - **粘贴链接**：兼容国服与国际服包含 `authkey` 的 URL 或脚本输出文本。
   - 自动合并 `400 -> 301` 双 UP 池，计算当前垫抽、大/小保底、平均出金与不歪率，支持 **UIGF v4.0 JSON 导入/导出**（通过系统文件选择器 SAF）。
3. **角色、武器与圣遗物面板（双源融合）**
   - **Enka.Network 展柜（仅需 UID 免登录）**：拉取展柜角色的精确战斗面板（`fightPropMap`）、武器精炼、圣遗物主副词条及综合评分（`ACE / SS / S / A / B / C`），并遵守 `ttl` 冷却时间。
   - **米游社战绩**：拉取账号下全部已拥有角色、命座、等级与武器佩戴，与展柜数据智能合并保留更细的圣遗物词条。
4. **深境螺旋历史配队归档 + 实时树脂便笺**
   - 同步当期与上期深渊每层每间上下半 4 人出战配队并永久保存在本地（突破官方仅保留 2 期的限制）。
   - 实时便笺显示原粹树脂、回满倒计时、每日委托、周本减半、派遣与洞天宝钱；触发 `1034` 风控时自动弹出内置 `WebView` 人工过验证。
5. **免发版热更新 & 一键全部同步**
   - 「我的」页面提供 **「一键全部同步（树脂 · 角色圣遗物 · 深渊 · 抽卡）」**，且每次打开 App 自动静默刷新实时便笺。
   - 「我的 → DS 盐值设置」支持直接修改 `x-rpc-app_version`、`K2`、`LK2`、`4X` 盐值。
   - 「我的 → 更新角色字典」支持 jsDelivr 国内镜像自动回退，拉取最新 `characters.json` 与 `loc.json` 缓存在私有目录。
6. **纯本地无后端「战术推演实验室」（兵棋推演 & 战斗模拟）**
   - **兵棋推演（4 人小队战斗模拟）**：直接调用本地已同步的真实角色面板与圣遗物（支持一键导入最新深渊上下半配队），自动识别元素共鸣、圣遗物 4 件套（风套/草套/宗室/绘卷/猎人/黑曜/绝缘/剧团等）与辅助 Buff，在深渊单 Boss / 三波次群怪 / 高抗精英 / 地方传奇等棋盘环境下推演逐秒战报、击杀耗时（TTK）、满星判定、4 人伤害占比与充能循环体检。
   - **单人精确伤害 & +1 副词条边际收益**：完整原神乘区公式（含蒸发/融化/激化/超绽放等反应），实时排序 +1 标准五星副词条（暴击/爆伤/大攻/大生/大防/精通）的期望提伤百分比。
   - **账号离线数据体检**：本地资产总览与圣遗物练度排行榜 Top 8，详见 [docs/ADVANCED_FEATURES.md](docs/ADVANCED_FEATURES.md)。
7. **基于 Shizuku 的免 Root 系统级自动化中枢（UID 2000 ADB Shell / Root）**
   - 通过官方 `ShizukuProvider` + AIDL `UserService` 运行，仅调用合法 Android 系统接口与文件流，**不注入游戏进程、不读写内存**。
   - **抽卡链接免抓包自动提取 & 同步**：突破 Android 11+ `/sdcard/Android/data` 目录隔离，自动扫描原神客户端（官服 / B服 / 国际服）WebCache 提取最新 `authkey` 并直接增量同步抽卡记录（同时在「抽卡 → 粘贴链接」提供快捷入口）。
   - **跨目录 3D 模型包自动归集 & 游戏截图备份**：自动扫描浏览器 `Download`、QQ 接收目录、微信下载目录中的 `.glb/.gltf/.vrm/.pmx/.zip` 模型包，复制到导入区并自动匹配绑定角色；支持一键归档原神游戏截图到系统相册。
   - **原神满血深渊模式一键启动 / 无损还原**：联动 `cmd game mode performance`、`am kill-all`、临时延长自动息屏（自动记忆原值）与优先勿扰，退出游戏后一键恢复日常环境并可选强制结束残留进程。
   - **大版本更新保活 & 剧情自动推进助手**：下载大版本资源时一键加入 Doze 电池白名单与充电常亮；长支线剧情按真实 `wm size` 分辨率执行可随时急停的周期性 `input tap` 点击。
   - **设备温控内存诊断、安全清缓存与扫码登录辅助**：实时采集电池温度/电量、原神 PSS 内存占用与已安装区服版本；仅安全清理 `cache/` 临时网页缓存（绝不触碰游戏资源包）；米游社单机扫码保存二维码后自动刷新相册索引并极速拉起米游社。

## 构建与安装

```bash
# 运行全部单元测试
./gradlew testDebugUnitTest

# 构建 Debug APK
./gradlew assembleDebug
```

产物路径：`app/build/outputs/apk/debug/app-debug.apk`，通过 `adb install -r app/build/outputs/apk/debug/app-debug.apk` 或传到手机直接安装即可。

## 安全说明

- 所有 `SToken`、`LToken`、`CookieToken` 均仅保存在手机本地 Keystore 加密存储中，**不会上传到任何第三方服务器，也不会写入 Logcat**。
- `usesCleartextTraffic="false"`，所有请求均强制 HTTPS。
- `allowBackup="false"`，防止凭据被系统云备份带出设备。
