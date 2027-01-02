# JEV External-Display Tactical HUD V2

## 1. Design Scope

- **No in-app navigation tab**: `MainActivity` stays untouched. The Tactical HUD renders **exclusively** on connected external displays (`displayId != Display.DEFAULT_DISPLAY`).
- **Title-bar-less full-bleed layout**: No pure-display top title bar; 100% of vertical space goes to the interactive HD map and numeric feature cockpit, while automatically respecting persistent bottom taskbar docks (e.g. Lenovo ZUI PC Mode).
- **Floating Ball controls**: Inside the expanded scrollable Floating Ball panel (`FloatingAgentOverlayService`):
  - **Auto-takeover toggle**: Shows live projection status (`✓ 外屏已满屏投射 (1920×1080)`) and toggles automatic background takeover on/off.
  - **One-tap Force Grab (`🖥 抢占外屏` / `↻ 重抢外屏`)**: Immediately re-scans and takes over the best connected external display.
- **Zero Residual Display Guarantee**: The app NEVER creates simulated displays (`overlay_display_devices`) or extra Display 0 overlays.

---

## 2. Core Modules

| Component | File | Responsibility |
|---|---|---|
| HD Tile Cache (`1u/px` & `2u/px`) | [HudHdTileCache.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/HudHdTileCache.kt) | Fetches MiHoYo official `map/info` manifest once and lazily caches `256×256` WebP OSS tiles (`1u/px` & `2u/px`, 4× sharper than offline `4u/px`) into app-private `cacheDir/hud_hd_tiles/` + 96-tile LRU RAM cache, with instant offline fallback to `teyvat_minimap_atlas.jpg` and `gather_tiles.bin`. |
| Official Map Icon Cache | [HudMapIconCache.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/HudMapIconCache.kt) | Parses MiHoYo official `map/label/tree` and disk/LRU-caches real PNG icons (`七天神像`, `传送锚点`, `秘境`, and all 91 materials) in `cacheDir/hud_icons/`. |
| Side-Key Shortcut Mapper | [HudShortcutMapper.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/HudShortcutMapper.kt) | Maps default keyboard/HID shortcuts and learned custom `(keyCode, scanCode)` bindings from external display side keys (with SharedPreferences persistence and Linux `getevent` `EV_KEY` key-down parsing). |
| Resource Catalog & Box Planner | [HudMapResourceCatalog.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/HudMapResourceCatalog.kt) | Spatial-indexed (`512u` grid) loader for all **18,435** surface nodes (`gather_surface.csv`, 91 materials) and surface teleport anchors (`teyvat_world_meta.json`); powers drag box-selection auto-planning (`Nearest-Neighbor + 2-opt + A*`) and per-stop tap toggling (micro-tweak). |
| Telemetry & Scale Math | [JevHudTelemetry.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/JevHudTelemetry.kt) | Immutable `JevHudTelemetry` carrying exact numeric JEV input features, long-range macro & short-term local targets, `HudSceneMode` (`OVERLAND_TACTICAL`, `COMBAT_TACTICAL`, `STORY_DIALOG`), `HudScaleMetrics`, `TeyvatMapViewport`, and `ExternalWindowFitCheck`. |
| Interactive V2 HUD Renderer | [JevTacticalHudView.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/JevTacticalHudView.kt) | Pure hardware-accelerated `Canvas` HUD with touch/mouse zoom (`+`/`-`/wheel/pinch), pan, follow toggle, material filter cycling, drag box-selection route planning, and scenario-adaptive feature panels. |
| Secondary-Display Host & Controller | [ExternalHudActivity.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/ExternalHudActivity.kt), [ExternalDisplayHudController.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/ExternalDisplayHudController.kt) | Launches non-focusable `ExternalHudActivity` with full-monitor `launchBounds` to break mirroring; detects Freeform/PC-Mode offset/shrinking and promotes a `fitInsetsTypes = 0` `(0,0)–(realW,realH)` full-bleed layer while keeping Display 0 focus on Genshin Impact. |
| All-Teyvat Passive GPS & Capture | [GatherAtlas.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/GatherAtlas.kt), [MinimapLocalizer.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/MinimapLocalizer.kt), [ShizukuShellUserService.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/ShizukuShellUserService.kt) | Pins `screencap -d <HWC display 0>` on multi-display setups, runs 1 Hz read-only passive GPS/feature sync in standby across all 138 Teyvat chunks (Mondstadt, Liyue, Inazuma, Sumeru, Fontaine, Natlan), and renders extended map tiles outside the mainland atlas. |

---

## 3. HUD V2 Layout & Features

### Left Panel (62% in `WIDE_COCKPIT`) — Interactive HD Big Map
- **Multi-tier tiles**: Immediate offline `4u/px` backdrop overlaid seamlessly with cached **`1u/px` / `2u/px` HD WebP tiles**.
- **Clean Default Markers & Official Icons**: Defaults to `资源:关` (renders only official MiHoYo PNG icons for `七天神像`, `传送锚点`, `秘境`). Enabling resources cycles materials with official MiHoYo material PNG icons and screen-space decluttering (`minSpacing = 2.15 × pinR`).
- **Right-Edge Vertical Control Dock (below ZUI's top `0..52px` caption bar)**: `＋ 放大` · `－ 缩小` · `⌖ 跟随 / ✋ 自由` · `🌿 资源:关 / 材料` · `▢ 框选` · `⌨ 键位` (with double-buffered hit targets, exact-first hit detection, instant feedback toast, and Floating Ball quick-zoom backup buttons).
- **External Monitor Side-Key Capture & Mapping (`⌨ 键位`)**: Captures hardware keys via both `ExternalHudActivity.dispatchKeyEvent` and one-shot Shizuku `getevent` scanning (strictly ignoring touchscreens, pens, and Xbox gamepads), then binds any captured `(keyCode, scanCode)` to Zoom In / Zoom Out / Follow / Resource / Box-Select / Emergency Stop and persists across restarts.
- **Goal Hierarchy**:
  - **Long-Range Macro Target**: magenta-gold diamond + dashed guide line + offscreen distance arrow.
  - **Short-Term Local Target**: pulsing coral-red reticle.
  - **Full Planned Path**: golden A* / 2-opt polyline + numbered stops (`1, 2, 3...`).
- **Box-Selection Auto-Planning**: Enable `▢框选` -> drag any rectangle -> system automatically solves **Nearest-Neighbor + 2-opt + A*** across matching resources in the box -> tap any numbered stop to toggle on/off (micro-tweak) -> tap **`▶ 执行规划`** to dispatch directly to `AgentWorkflowBrain` (or **`清除`**).

### Right Panel (38% in `WIDE_COCKPIT`) — Scenario-Adaptive JEV Feature Cockpit
1. **`OVERLAND_TACTICAL`** (Open-world / Gather / Standby):
   - Compact 1-line status + MoE Top-2 / latency summary.
   - **8-Cell Navigation & Kinematic Feature Matrix**: `Heading`, `Bearing`, `MotionFlow`, `WallImm`, `Prog10s`, `StuckScore`, `Revisit`, `CorrConf`.
   - **3D Vision & Terrain Matrix**: 5-sector clearance radar with exact 5 floats (`FL/L/C/R/FR`) + `UpperWall`, `Dropoff`, `Water`, `RoadAhead`, `3D Wall/Drop/Ground`, `V3D Gate / ObsAhead`.
   - **Vitals & Execution**: HP%, Stamina% (swim/climb feasibility), compact raw-vs-executed Dual Joysticks, button LEDs, 40-step Reward Sparkline, and live logs / active box-route stop summary.
2. **`COMBAT_TACTICAL`**: Automatically switches when enemy engagement is detected — prioritizes active + 3 party HP bars, enemy bearing, Skill E / Burst Q readiness, stamina, dual sticks, and combat logs.
3. **`STORY_DIALOG`**: Automatically switches during NPC dialogs/rewards/loading — hides nav/terrain clutter and displays clean story progress, GPS anchor, UI route verifier status, and event timeline.

---

## 4. Telemetry, Combat & Respawn Accuracy Fixes

- **HP Calibration (`GenshinFeatureExtractor.readActiveHpRatio`)**: Calibrated stride-1 core-row scan (`y ∈ [0.916..0.940]`, vivid lime-green `#8CE258` / low-HP red, bridges center `"HP/Max"` text, median of top-3 core rows divided by `max(0.313·h, 0.196·w)` + 3-frame median smoothing). Eliminates green-grass flicker and reduces error on `16751/19467 (86.05%)` from `93%` to `86.6%`.
- **Stamina Calibration (`GenshinFeatureExtractor`)**: Dense stride-1 thin-stroke arc scan (`y ∈ [0.36..0.64], x ∈ [0.540..0.620]`) rejecting wide golden foliage + 3-frame median smoothing.
- **Combat False-Positive Rejection (`GenshinScreenStateClassifier.detectCombatSignals`)**: Excludes Paimon's top-left red `!` badge (`x < 0.075, y < 0.05`) from `mmRed`, requires an actual enemy cue (`barX != null || chevron || (mmScore >= 0.72 && hpDrop > 0)`), and applies 2-frame combat hysteresis on the HUD.
- **Post-Teleport Minimap Sync (`AgentWorkflowBrain`)**: Entering `LOADING_SCREEN` / `WORLD_MAP` / `DEATH_REVIVE` or missing 2 consecutive local minimap fixes immediately resets stale GPS state and triggers All-Teyvat global minimap localization on the next gameplay frame (no need to open the World Map).
- **Death/Respawn Path Replanning (`AgentWorkflowBrain`)**: On `DEATH_REVIVE`, `LOADING_SCREEN`, or any trusted GPS jump `> 120u`, discards stale pre-death `waypoints`, resets `OverlandPilot` / `UnifiedNavigationCore` / `GatherRuntime`, and replans fresh routes directly from the new respawn location.

---

## 5. Verification Summary

- **JVM Unit Tests** ([JevExternalHudTest.kt](../app/src/test/java/com/teyvat/companion/core/shizuku/JevExternalHudTest.kt)):
  - Verified `OfficialMapIconCatalog.parseLabelIcons`, `HudShortcutMapper` (defaults, custom `(keyCode, scanCode)` bind/persistence, Linux `EV_KEY` key-down parser), `HdTileScheme`, `HudMapResourceCatalog` (`Nearest-Neighbor + 2-opt + A*` + `toggleStop`), `HudLayoutTier`, `HudScaleMetrics`, and `ExternalWindowFitCheck`.
  - Full `:app:testDebugUnitTest :app:assembleDebug --offline` suite passed (`BUILD SUCCESSFUL`).
- **Real Device Verification (`farmer-pad:5555` + `CD160FH` 1920×1080 HDMI)**:
  - Verified full-bleed `(0,0)–(1920,1080)` projection on `CD160FH` with ZUI PC-mode promotion, `HD 1u` official tiles, clean official MiHoYo icons (`七天神像`, `传送锚点`, `秘境`, `风车菊`), and live Display-2 touch interaction (`＋ 放大` -> `420u → 302u` + toast, `🌿 资源` -> official decluttered material PNGs, `⌨ 键位` -> key-capture binding bar).
