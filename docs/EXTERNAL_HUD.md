# JEV External-Display Tactical HUD (`ExternalHudActivity` + `JevTacticalHudView`)

## 1. Design Scope

- **No in-app navigation tab**: `MainActivity` stays untouched. The Tactical HUD is rendered **exclusively** on connected external displays (`displayId != Display.DEFAULT_DISPLAY`).
- **Background automatic takeover**: When TeyvatCompanion runs in the background (with the Floating Ball active and Genshin Impact foregrounded on the primary screen), `DisplayManager.DisplayListener` detects external displays (USB-C DP, HDMI, Wireless Display, or simulated secondary displays) and automatically claims the external monitor without stealing focus or UHID gamepad control from Genshin Impact.
- **Floating Ball controls**: Inside the expanded Floating Ball panel (`FloatingAgentOverlayService`):
  - **Auto-takeover toggle**: Shows live projection status (`✓ 外屏已投射 (1920×1080)` / `外屏HUD: 待机(未接外屏)` / `外屏HUD: 关 (点击开启)`) and toggles automatic background takeover on/off.
  - **One-tap Force Grab (`🖥 抢占外屏` / `↻ 重抢外屏`)**: Immediately re-scans connected displays and forces takeover (useful if another app or system launcher reclaimed the external monitor).

---

## 2. Takeover Architecture & Safety Invariants

| Component | File | Responsibility |
|---|---|---|
| Telemetry Snapshot & Layout Math | [JevHudTelemetry.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/JevHudTelemetry.kt) | Immutable telemetry state (`JevHudTelemetry`), 3-tier layout classifier (`HudLayoutTier`), calibrated map projection (`TeyvatMapViewport`), and display selector (`ExternalDisplaySelector`). |
| Hardware-Accelerated HUD Renderer | [JevTacticalHudView.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/JevTacticalHudView.kt) | Pure Android `Canvas` renderer with zero per-frame allocations and background-thread Teyvat atlas decoding (`assets/map/teyvat_minimap_atlas.jpg`). |
| Secondary-Display Host Activity | [ExternalHudActivity.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/ExternalHudActivity.kt) | Hidden (`exported=false`, `excludeFromRecents=true`, `singleInstance`, dedicated `taskAffinity`) Activity launched via `ActivityOptions.setLaunchDisplayId(displayId)`. |
| Takeover & Lifecycle Controller | [ExternalDisplayHudController.kt](../app/src/main/java/com/teyvat/companion/core/shizuku/ExternalDisplayHudController.kt) | Watches `DisplayManager`, debounces hot-plug events, retries at `350 ms` / `1000 ms` while display modes settle, and falls back to a `DisplayContext`-bound `TYPE_APPLICATION_OVERLAY` window if a display refuses Activities. |

### Why `ExternalHudActivity` + Full-Bleed Promotion?
- On Android 12–15, `WindowManagerService` intentionally excludes `TYPE_APPLICATION_OVERLAY` from `LogicalDisplay.mHasContent` so floating bubbles do not interrupt screen mirroring.
- Launching `ExternalHudActivity` directly onto `displayId != 0` with `ActivityOptions.setLaunchBounds(Rect(0, 0, realW, realH))`, `MATCH_PARENT × MATCH_PARENT`, `FLAG_LAYOUT_NO_LIMITS`, `LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS`, and hidden `statusBars | navigationBars | captionBar` claims 100% of the external display while keeping Display 0 focused on Genshin Impact.
- **Freeform / PC-Mode Shrunk-Window Auto-Promotion**: If an OEM desktop/PC-mode ROM still traps `ExternalHudActivity` inside a smaller floating window (`< 94%` of real physical monitor width/height), `ExternalWindowFitCheck` detects it and `ExternalDisplayHudController` automatically stretches an exact `realW × realH` full-bleed `TYPE_APPLICATION_OVERLAY` layer edge-to-edge across 100% of the external monitor (leaving `ExternalHudActivity` underneath so mirroring never resumes).
- **Resolution-Driven Proportional Scaling (`HudScaleMetrics`)**: Every card, font, radar, bar, joystick, and sparkline scales from actual external display pixels (`1280×720 → 1.0×`, `1920×1080 → 1.5×`, `2560×1440 → 2.0×`, `3840×2160 → 3.0×`) instead of unpredictable HDMI `densityDpi`, budgeting 100% of width and height with zero dead voids.
- **Zero Residual Display Guarantee**: The app NEVER creates simulated displays (`overlay_display_devices`) or extra Display 0 overlays — the HUD only activates when a real external display is connected.
- **Default-Display Guard**: If any OEM ROM ignores `setLaunchDisplayId` and routes `ExternalHudActivity` to `Display.DEFAULT_DISPLAY`, `onCreate()` immediately calls `finish()` so it can never cover Genshin Impact.

---

## 3. Adaptive Layout Tiers (`HudLayoutTier`)

The HUD classifies the external display dimensions dynamically:

1. **`WIDE_COCKPIT`** (`widthDp >= 900` and `aspect >= 1.25`, e.g., 1920×1080 monitor / portable screen):
   - **Left (47%) — Real-Time Teyvat Tactical Map**: Calibrated `teyvat_minimap_atlas.jpg` background + world coordinate grid + dynamic scale bar (`50u`/`100u`), auto-zooming viewport fitting player & target, 160-point cyan GPS trail, golden A* planned polyline, red target beacon (with edge bearing indicator for distant targets), learned green safe corridors (`UnifiedSpatialExperienceMemory`), red obstacle hotspots, and player heading + camera view cone.
   - **Center (28%) — JEV Live Perception Inputs & MoE Routing**: 5-sector front clearance radar, `V3D` spatial freshness gate, posture & combat danger readout, HP / stamina (swim/climb feasibility) / optical `MotionFlow` / revisit density bars, 6-expert MoE routing bars (`E0 巡航 .. E5 脱困`) with online `MoERouterBandit` bias ticks & inference latency (`µs`), 12D self-supervised traversability bar, and map legend.
   - **Right (24%) — Dual Joysticks & Self-Evolution**: Raw model output (dashed cyan) vs arbitrated executed stick commands (solid gold) for Left & Right sticks, `RB / RT / A / B / X / Y` live LEDs, gather receipts / spatial cell count / experience tuple count / `ui_routes` counter, 40-step intrinsic reward sparkline, and width-fitted live brain log tail.
2. **`STACKED_MEDIUM`** (`widthDp >= 520` or portrait external screens):
   - Top 52% Tactical Map + Bottom 48% side-by-side JEV Inputs/MoE and Dual Sticks/Evolution panels.
3. **`COMPACT_MINI`** (small secondary displays, e.g., 720×480 or handheld mini-screens):
   - Left 58% Tactical Map + Right 42% core HP/Stamina, Dual Sticks, and Top-2 MoE bars.

---

## 4. Verification Summary

- **JVM Unit Tests** ([JevExternalHudTest.kt](../app/src/test/java/com/teyvat/companion/core/shizuku/JevExternalHudTest.kt)):
  - Verified `HudLayoutTier.classify` across `1920×1080`, `2560×1080`, `1080×1920`, `1024×768`, and `720×480`.
  - Verified `TeyvatMapViewport` auto-zoom framing, world-to-atlas calibration, and grid spacing (`20u..500u`).
  - Verified `ExternalDisplaySelector` strictly excludes `DEFAULT_DISPLAY` and invalid/tiny displays while preferring `FLAG_PRESENTATION` and largest resolution.
  - Full `:app:testDebugUnitTest :app:assembleDebug --offline` suite passed (`BUILD SUCCESSFUL`).
- **Real Device Verification (`farmer-pad:5555`, Android 14/15)**:
  - Confirmed `ExternalDisplayHudController` automatically detected simulated `1920×1080 / 240 dpi` external display (`overlay_display_devices` with `own_content_only`) while `TeyvatCompanion` remained in the background and Genshin Impact remained foregrounded on Display 0.
  - Visually verified the rendered `WIDE_COCKPIT` 3-column Tactical HUD (`TeyvatMapViewport` centered at Windrise `(-174, 476)` with coordinate grid, radar fan, HP/stamina bars, `E0..E5` MoE routing card, dual sticks, reward sparkline, and live brain logs).
  - Identified and fixed two real-device edge cases during testing: (1) switching from overlay-only to `ExternalHudActivity` to break external display mirroring; (2) adding `1500 ms` launch debouncing plus `350 ms` / `1000 ms` hot-plug settle retries for Android 14/15 displays whose mode initializes asynchronously after `onDisplayAdded`.
  - Note: `farmer-pad:5555` disconnected from Wi-Fi during the final hot-swap re-capture (`No route to host`); re-verify compact/physical HDMI hot-plug once the tablet reconnects (and run `adb -s farmer-pad:5555 shell settings delete global overlay_display_devices` if any simulated overlay remains visible).
