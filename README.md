# 提瓦特自用助手 (TeyvatCompanion)

纯本地直连的 Android 原生（Kotlin + Jetpack Compose）原神个人数据助手。无后端服务器、无第三方中转，所有登录凭据通过 Android Keystore (`EncryptedSharedPreferences`) 加密保存在本机，业务数据存储在本地 Room SQLite 数据库。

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
5. **免发版热更新**
   - 「我的 → DS 盐值设置」支持直接修改 `x-rpc-app_version`、`K2`、`LK2`、`4X` 盐值。
   - 「我的 → 更新角色字典」直接从 Enka GitHub 拉取最新 `characters.json` 与 `loc.json` 缓存在私有目录。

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
