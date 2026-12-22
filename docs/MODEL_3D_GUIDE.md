# 原神 3D 模型获取与本地接入指南

`TeyvatCompanion` 内置了 **100% 纯本地离线 Three.js 3D 渲染引擎**（位于 `app/src/main/assets/viewer3d/`），无需任何后端服务器或外网 CDN，原生支持 **`.glb` / `.gltf` / `.vrm` / `.pmx` / `.pmd`** 以及**含贴图的 `.zip` 模型压缩包**。

---

## 一、从哪儿获取 3D 模型？（合法 & 免费渠道）

### 1. 米哈游官方「模之屋 (APlayBox)」—— 最推荐
- **地址**：[https://www.aplaybox.com/u/680828836/model](https://www.aplaybox.com/u/680828836/model)
- **说明**：米哈游官方账号定期免费公开原神全角色高精度 3D 模型（MMD 格式 `.zip`，内含 `.pmx` 模型与 PNG/TGA 贴图）。
- **如何接入 App**：
  - **方式 A（手机直导，零转换）**：在手机下载官方 `.zip` 包后，打开 App →「角色」→ 点击对应角色 →「3D 检视」→「导入 GLB / PMX / ZIP」，直接选择该 `.zip` 文件即可自动解压识别 `.pmx` 与贴图并渲染！
  - **方式 B（电脑批量转轻量 GLB）**：如果角色数量多或希望手机加载更快，可使用本仓库自带的 Blender 转换脚本 `tools/pmx_to_glb.py` 批量转为 `.glb`。

### 2. Sketchfab / 社区开源 `.glb` / `.vrm`
- **地址**：[https://sketchfab.com/search?q=genshin+impact&type=models&features=downloadable](https://sketchfab.com/search?q=genshin+impact&type=models&features=downloadable)
- **说明**：筛选支持下载的 glTF/GLB 模型（注意遵守作者的 CC 授权条款，仅限个人非商业使用），可直接本地导入或通过「URL 直链」下载绑定。

### 3. 开箱即用内置模式（无需外部文件）
- **全息 3D 立牌舞台**：未绑定外部模型时，每个角色均可直接打开 3D 舞台，基于角色元素属性与头像生成实时可旋转的 3D 全息展台。
- **内置标准 GLB 示例**：点击 3D 舞台底部的「内置示例 GLB」，可一键加载内置的 `demo_vision_crystal.glb`（带 PBR 材质与关键帧旋转动画的神之眼 3D 晶石），立即体验完整 GLB + 动画播放管线。

---

## 二、电脑端批量转换 & ADB 一键推送到手机

如果你在电脑上从模之屋下载了多个角色模型压缩包，可以一键转换并批量推送到手机自动匹配绑定：

```bash
# 1. 使用 Blender + mmd_tools 批量将 .zip / .pmx 转为轻量 .glb
blender --background --python tools/pmx_to_glb.py -- \
  --input ./mmd_packs \
  --output ./models_glb

# 2. 按角色名（如 芙宁娜.glb）或角色 ID（如 10000089.glb）命名后推送到手机
adb push ./models_glb/. /sdcard/Android/data/com.teyvat.companion/files/models3d_drop/
```

推送完成后，在手机端打开 **「角色」→「3D 模型库」→「扫描批量目录」**，App 会自动按文件名匹配所有角色并完成本地绑定。

---

## 三、版权与合规提醒
- 米哈游官方发布的 MMD 模型仅供**非商业、个人学习与同人展示**，请勿将官方模型文件直接打包提交到公开 Git 仓库或用于商业用途。
- 本 App 所有导入的 3D 模型均仅保存在你的手机本地私有存储目录 (`filesDir/models3d/`) 中，不会上传至任何服务器。
