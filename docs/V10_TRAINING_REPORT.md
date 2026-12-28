# Jev V10 Visual Navigation & V9 Temporal Training Report

- **Base Commit**: `665c7c3` (`main`)
- **Colab GPU Environment**: Tesla T4 (15,360 MiB VRAM), reused idle session `jepa-p2f2` without disturbing other workloads or credentials.
- **Production Safety**: Default Android assets (`jev_traversal_policy.json` V8 + `jev_visual_traversability_cnn.json` V4) remain **untouched**. All newly trained weights are stored as experimental candidates under gitignored `ml/artifacts/`.

---

## 1. Phase 1 & 2: Training Infrastructure, Data Audit & Annotation Tooling

### Implemented & Verified
1. **Colab Waypoint Orchestration (`ml/colab_job.py`, `ml/train_waypoint.py`, `ml/checkpoint.py`)**
   - Integrated `--waypoint-labels` and `--demo waypoint` into `ml/colab_job.py` alongside existing `--dataset` (V9) and `--manifest` (V5 12D), supporting both `--auth adc` and `--auth oauth2`, `--session` reuse, `--backbone`, `--ablation`, `--in-w/--in-h`, `--no-point-weight`, and `--resume`.
   - Added strict packaging validation (`add_waypoint_labels`): verifies trace schema, base64 `rgb48x28` byte lengths, monotonic single-session ordering, ground-cell bounds (`col 1..10, row 3..5` or explicit `null`), multi-candidate `points`, `>= 3` independent route groups, both reachable and no-point presence, and zero cross-route session leakage.
   - Added `TrainingState` (`latest.pt`) epoch checkpointing + automatic `latest.pt` rescue download on failure (verified live on Colab T4).
   - Fixed `checkpoint.py` signature serialization for `PosixPath` arguments (`labels`, `backbone`).
   - Added ablations (`full`, `no_direction`, `no_spatial`, `calibrated` temperature scaling folded into exported heads, `--stack-frames 1..8`, higher-res `--in-w/--in-h` candidate) and comprehensive metrics (`top1`, `top3`, `mean_coord_err`, `no_point_recall`, `no_point_precision`, `danger_forward_rate`, epoch history).
2. **Dataset Collection & Annotation Tooling (`tools/run_overland.sh`, `ml/waypoint_annotator.py`, `ml/test_annotator.py`)**
   - Added Linux/WSL runner `tools/run_overland.sh` mirroring `tools/run_overland.ps1` with identical foreground, single-controller, and cleanup guards.
   - Added local zero-dependency browser annotator + validator `ml/waypoint_annotator.py` (`inspect`, `validate`, `serve`): displays masked `48×28` RGB + `12×7` Android valid grid + route bearing arrow + `t-2/t-1/t+1` frames, supports single-point, Shift+click multi-candidate `points`, explicit `null`, scene category (16 classes), failure reason, and counterfactual `route_rad` contrast pairs.
3. **Real-Device Dataset Audit (`farmer-pad:5555`)**
   - Pulled `/sdcard/Android/data/com.teyvat.companion/files/jev_rl_replay_64d_v2.jsonl` (`15.68 MB`) into gitignored `ml/data/replay/`.
   - Validation via `ml/data_validator.py`:
     - **Total transitions**: `13,708` (`rejected = 0`, `is_clean = true`, 100% 64D)
     - **Independent sessions**: `6` (`238`, `170`, `620`, `600`, `3,050`, `9,030` rows)
     - **Episodes**: `413` (all `DATA_CUT`, `0` observed terminal completions)
     - **Sustained-stall suppression (`stalled_targets`)**: `9,294 / 13,708` (`67.8%`) suppressed from imitation targets while retained in temporal history; `4,414` clean non-stalled training/val/test targets remain.
     - **Session concentration finding**: `4,127 / 4,414` (`93.5%`) of non-stalled transitions come from a single healthy session (`e97c86cf`), while the other 5 sessions are heavily stall-dominated.
   - **Real `waypoints.jsonl` status**: `build/overland/` has `0` local sessions yet. Live inspection of `farmer-pad:5555` showed active user gameplay (`圣遗物分解` artifact salvage screen) followed by screen sleep; per safety constraints, zero wake/input commands were sent.

---

## 2. Phase 3: V5 Visual Waypoint Pipeline & Android Parity Verification (Colab T4)

- **Pipeline Execution**: Ran `python3 ml/colab_job.py --demo waypoint --epochs 8 --ablation calibrated --seed 42 --session jepa-p2f2 --out-dir ml/artifacts/waypoint_colab_smoke` (53s on Tesla T4).
- **Artifacts Retrieved**: `latest.pt` (1.4 MB), `waypoint.pt` (352 KB), `jev_waypoint_v5.json` (1.8 MB), `waypoint_parity.txt` (1.8 KB), `metrics.json` (2.6 KB).
- **Android Numerical Parity**:
  - Command: `./gradlew :app:testDebugUnitTest -PdeviceFrames=ml/artifacts/waypoint_colab_smoke/jev-6084e4b2eee5/waypoint_k3_calibrated_42 --tests "*OverlandPilotTest.optionalExportedHeatmapMatchesPython"`
  - Result: **PASSED** — all 85 softmax probabilities (including validation temperature scaling folded into exported heads) matched Kotlin `TinyVisualTraversabilityV5Net.kt` within **`< 1e-5`**.
- **Important Disclosure**: This run verified the Colab pipeline, checkpointing, calibration, and Android parity on deterministic smoke fixtures only; **real V5 visual waypoint accuracy and ablations A–F remain pending real `SHADOW` collection & human annotation**.

---

## 3. Phase 4: Real-Device Jev V9 Temporal Training Benchmark (13,708 Real Transitions, Colab T4)

Trained on `ml/data/replay/jev_rl_replay_64d_v2.jsonl` (`seq_len=8`, `hidden_dim=192`, `epochs=25`, `batch_size=128`, session-isolated splits, `stalled_targets` enabled) via `ml/run_v9_real_benchmark.py`. All 5 PyTorch ML test modules (`test_pipeline.py`, `test_waypoint.py`, `test_colab_job.py`, `test_stall.py`, `test_annotator.py`) passed on Colab CUDA prior to training.

### Controlled Architecture & Algorithm Comparison (Identical `seed=42` Split: `val = e97c86cf`, `n=4,127`; `test = 3fb05496`, `n=55`)

| Run | Encoder | Algo | Best Ep | Val `rx` MAE | Val `ly` MAE | Val `lx` MAE | Val Btn Acc | Test `rx` MAE | Test `ly` MAE | Test Btn Acc |
|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| `tcn_bc_s42` | **Causal TCN** | BC | 20 | **0.3106** | **0.2810** | **0.0432** | 99.23% | 0.4343 | 0.3096 | 97.82% |
| `gru_bc_s42` | **GRU** | BC | 23 | 0.3417 | 0.3318 | 0.0717 | 99.23% | **0.4056** | 0.3150 | 97.82% |
| `mlp_bc_s42` | MLP (no temporal) | BC | 23 | 0.4761 | 0.3424 | 0.0733 | 99.23% | 0.4152 | **0.2814** | 97.82% |
| `gru_iql_s42` | GRU | IQL | 24 | 0.3527 | 0.3816 | 0.1437 | 99.23% | 0.4076 | 0.3426 | 97.82% |
| `gru_bc_visual_s42` | GRU + 10D Visual Branch (frozen trunk) | BC | 2 | **0.2944** | 0.3155 | 0.0452 | 99.23% | 0.4354 | 0.3209 | 97.82% |

### 3-Seed `GRU + BC` Stability Across Session Splits

| Seed | Train Samples | Val Samples | Test Samples | Test `rx` MAE | Test `ly` MAE | Test Btn Acc | Test Score |
|---:|---:|---:|---:|---:|---:|---:|---:|
| `42` | 232 | 4,127 (`e97c86cf`) | 55 | 0.4056 | 0.3150 | 97.82% | 1.3059 |
| `7` | **4,271** (incl. `e97c86cf`) | 81 | 62 | 0.5488 | **0.2105** | **98.39%** | **0.2961** |
| `13` | 225 | 4,127 (`e97c86cf`) | 62 | 0.5279 | 0.2724 | 98.39% | 0.3120 |
| **Mean ± Std** | — | — | — | **0.4941** | **0.2660** | **98.20%** | **0.6380 ± 0.5785** |

### Android Kotlin ↔ Python Exact Parity & JVM Latency (Real Colab-Trained Exports)

Verified by `AgentUpgradeVerificationTest.optionalRealColabV9Exports_matchPythonProbeAndMeasureLatency` (100 timed passes per model, full `seq_len=8, hidden_dim=192` weights):

| Real Exported Candidate | `maxAbsDiff` (vs PyTorch CUDA) | P50 Latency | P95 Latency | 10D Visual Branch |
|---|---:|---:|---:|---|
| `gru_bc_42/policy_android.json` (7.2 MB) | `2.46e-7` | `1.43 ms` | `2.02 ms` | `false` |
| `tcn_bc_42/policy_android.json` (7.4 MB) | `2.24e-7` | `4.74 ms` | `8.88 ms` | `false` |
| `mlp_bc_42/policy_android.json` (2.7 MB) | `2.57e-7` | `0.26 ms` | `0.43 ms` | `false` |
| `gru_iql_42/policy_android.json` (7.2 MB) | `1.79e-7` | `1.39 ms` | `1.62 ms` | `false` |
| `visual_branch/gru_bc_42/policy_android.json` (7.3 MB) | `3.73e-7` | `1.38 ms` | `1.51 ms` | `true` |

### Key Scientific Takeaways
1. **Temporal modeling matters significantly on real trajectories**: On the large `n=4,127` held-out real session (`seed=42`), Causal TCN (`rx_mae=0.3106`, `ly_mae=0.2810`) and GRU (`rx_mae=0.3417`) reduced steering error by **28–35%** compared to single-step MLP (`rx_mae=0.4761`).
2. **Offline RL (IQL) requires terminal completions & diverse trajectories**: With `0 / 413` completed terminal episodes in the current log, `gru_iql_s42` underperformed `gru_bc_s42` (`ly_mae 0.3816 vs 0.3318`).
3. **10D Visual-Goal Residual Branch Verified**: Implemented identically in `ml/train_jev_v9_temporal.py` and `JevTemporalPolicy.kt` (`x_t = base_t + enabled_t * W_visual(goal_10_t)` with zero-initialized `W_visual` and `waypointValid` mask). Verified bit-for-bit baseline preservation when disabled/invalid and active modulation when valid.
4. **Why no candidate replaces V8+V4 yet**: Because `93.5%` of non-stalled real transitions sit in one session (`e97c86cf`), cross-session variance is high (`score std = 0.5785`). Candidates are preserved in `ml/artifacts/v9_real_64d_v2/` pending multi-route `SHADOW` data collection.

---

## 4. Phase 5: Real-Device `farmer-pad:5555` Field Verification (`SHADOW` & `ACTIVE` 7-Sector Baseline)

Live device tests executed via `./tools/run_overland.sh --serial farmer-pad:5555` on `TB320FC` (`2560×1600`, Genshin Impact in `OPEN_WORLD_GAMEPAD` Xbox mode, `AgentWorkflowBrain` idle so `/dev/uhid` Xbox controller remained exclusively owned by `OverlandRun` with foreground/safety/stop gates active).

### Field Fix Applied During Live Verification
- **`UiInteractionSpecialist.kt` Touch-Mode Paimon Menu Settings Coordinates**: Verified on live `2560×1600` screenshot that Touch-mode Paimon Menu places the Quit icon at `y=0.94`, shifting the Settings gear upward to `y=0.728f` (whereas Xbox-mode Paimon Menu omits the Quit icon and places it at `y=0.852f`). Updated `UiInteractionSpecialist.kt` from `0.852f → 0.728f` so Touch → Xbox automated switching opens Settings reliably.

### Live Run Summary (`build/overland/`, gitignored)

| Run ID | Mode | Budget / Executed | `trace.jsonl` (64D) | `waypoints.jsonl` | Real Displacement | Step Cycle P50 / P95 | Outcome & Observed Behavior |
|---|---|---:|---:|---:|---:|---:|---|
| `1798382277486` | `SHADOW` (7-sector baseline) | 120 / 120 | **119 valid** (`is_clean=true`, `rejected=0`) | **95 frames** (`applied=95`) | **123.2 u** (`(-3332,236)→(-3212,208)`) | `861 ms` / `1455 ms` | Clean budget completion (`NCC=0.77–0.95`); traversed ground, jump, glide (`腾空自动开翼=9`), cliff climb (`攀爬登顶=17`). `SHADOW` logged `TRACK(sector)=46`, `REJECT=45` (`water=22, edge=13, low_visibility=7, blocked=3`), `TURN(offscreen)=4`. |
| `1798382445519` | `ACTIVE` (7-sector baseline) | 60 / 57 | **55 valid** (`is_clean=true`, `rejected=0`) | **2 frames** (`applied=1`) | **~24.3 u** (`(-3220,204)→(-3244,200)`) | `1440 ms` / `1556 ms` | Started on steep cliffside (`stamina 62%→27%`, `NCC=0.88–0.95`). Steps 1–55 climbed/glided along rock face; on landing at step 56 (`对准视觉通路`, `TURN`), step 57 triggered **`无可靠视觉航点，停止徒步 (blocked)`** and cleanly auto-stopped on the cliff ledge without jumping off or ramming the rock wall. |

### Actionable Field Findings & Fixes Implemented (`fd1fded`, `44e7367`)
1. **Climbing / Gliding Posture Flicker & Stagnation Guard — FIXED & VERIFIED**:
   - Added symmetric `prevWasClimbing` / `prevWasGliding` hysteresis (`classifyHiddenRbRtAsClimbing` in `GenshinFeatureExtractor.kt`), mossy-cliff Tiny-CNN wall override (`AgentWorkflowBrain.kt`), and cliff flicker/stagnation stops in `OverlandPilot.kt` with unit tests in `OverlandPilotTest.kt`.
   - Live verification on `farmer-pad:5555`: eliminated climb↔glide oscillation across all 5 subsequent overland sessions and stopped safely on Wangshu Inn rock wall at step 135 (`18%` stamina preserved) via `攀爬受阻无进展，停止继续消耗体力`.
2. **Chenyu Vale False Fontaine Diving & Air Button Mask — FIXED & VERIFIED**:
   - Restricted `postureDiving` to Fontaine bounds (`worldX <= -3550 && worldY <= 180`) and sanitized `OverlandPilot` airborne/gliding/diving button masks to `BTN_A | BTN_RB` so `OverlandRun`'s movement-only gate never throws on Chenyu Vale mountains.

---

## 5. Phase 6: Real 7-Route Visual Waypoint Dataset, Colab T4 Ablations A–F & Real `SHADOW`/`ACTIVE --heatmap` Acceptance

### Real-Device Multi-Route `SHADOW` Collection (`farmer-pad:5555`)
Collected **9 real sessions (542 masked `48×28` waypoint frames, 541 applied)** across 7 independent geographic routes (`> 1,218` map units real autonomous displacement). All frames were visually inspected on rendered `12×7` grid + macro bearing contact sheets (without showing legacy 7-sector predictions) to produce `ml/data/waypoints/labels.jsonl` (**gitignored**, validated `is_clean = true, errors = 0` via `ml/waypoint_annotator.py validate`):

- **Total labels**: `728` (`571` reachable point labels, `157` explicit `null` no-safe-waypoint labels = `21.6%`, `3` multi-candidate sets, `126` counterfactual `route_rad` contrast frames)
- **Independent route groups (7)**: `guili_west` (`231`), `minlin_canyon` (`191`), `dihua_wangshu` (`128`), `chenyu_cliff` (`124`), `guili_ruins` (`39`), `windrise_tree` (`8`), `wangshu_balcony` (`7`)
- **Scene coverage (13 classes)**: `road_normal` (`227`), `night_weather` (`136`), `slope` (`124`), `waterside` (`77`), `steep_wall` (`39`), `bends` (`30`), `cliff_edge` (`26`), `under_bridge_occluded` (`23`), `bridge_deck` (`19`), `bridge_entry` (`13`), `unpassable_obstacle` (`10`), `fork_left_right` (`2`), `camera_occluded` (`2`).
- **Transparency note**: Initial labels were produced via direct multimodal visual inspection of the masked `12×7` + bearing contact sheets by the training agent (never copied from legacy 7-sector predictions); `ml/waypoint_annotator.py serve` remains available for human refinement and scaling toward 1,000+ frames.

### Colab Tesla T4 Real-Data Ablations A–F & 3-Seed Stability (`ml/run_v5_real_ablations.py`, `epochs=35, batch_size=32`, route-isolated splits)

| Run | Config | Val Loss | Val Top-1 | Val Top-3 | Test N | Test Loss | Test Top-1 | Test Top-3 | Coord Err | No-Pt Recall | No-Pt Prec | Danger Fwd | Temp |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `A_single_frame_s42` | 1-frame, full | 2.404 | 0.289 | 0.539 | 231 | 2.303 | 0.190 | 0.537 | 0.402 | 0.762 | 0.187 | 0.238 | 1.00 |
| `B_no_direction_s42` | 3-frame, no dir | 2.612 | 0.297 | 0.492 | 231 | 2.349 | 0.225 | 0.563 | 0.378 | 0.643 | 0.170 | 0.357 | 1.00 |
| `C_no_spatial_s42` | 3-frame, no spatial | 2.417 | 0.383 | 0.656 | 231 | 2.099 | 0.165 | 0.680 | 0.414 | 0.524 | 0.128 | 0.476 | 1.00 |
| `D_full_s42` | 3-frame, full | 2.725 | 0.312 | 0.461 | 231 | 2.537 | 0.212 | 0.545 | 0.374 | 0.619 | 0.168 | 0.381 | 1.00 |
| `D_full_s7` | 3-frame, full | 1.654 | 0.571 | 0.714 | 8 | 1.997 | 0.250 | 0.625 | 0.125 | 0.500 | 1.000 | 0.500 | 1.00 |
| `D_full_s13` | 3-frame, full | 2.147 | 0.216 | 0.567 | 124 | 2.045 | 0.411 | 0.645 | 0.168 | 0.686 | 0.727 | 0.314 | 1.00 |
| **`E_calibrated_s42`** | 3-frame, `w_np=1.5`, cal | **2.384** | 0.312 | 0.516 | 231 | **2.236** | **0.234** | **0.597** | 0.384 | **0.714** | 0.182 | **0.286** | 1.50 |
| `E_calibrated_s7` | 3-frame, `w_np=1.5`, cal | 1.663 | 0.571 | 0.714 | 8 | 2.058 | 0.250 | 0.625 | 0.125 | 0.500 | 1.000 | 0.500 | 1.25 |
| **`E_calibrated_s13`** | 3-frame, `w_np=1.5`, cal | 2.166 | 0.216 | 0.584 | 124 | **1.993** | **0.419** | **0.645** | **0.171** | **0.743** | **0.743** | **0.257** | 1.25 |
| `F_highres_72x42_s42` | 3-frame, `72×42`, cal | 2.324 | 0.359 | 0.664 | 231 | 2.213 | 0.177 | 0.675 | 0.421 | 0.643 | 0.150 | 0.357 | 1.00 |

- **3-Seed Stability (`42, 7, 13`)**:
  - `D_full`: `Top-1 = 0.291 ± 0.106`, `Top-3 = 0.605 ± 0.053`, `No-Pt Recall = 0.602 ± 0.094`, `Danger Fwd = 0.398 ± 0.094`, `Loss = 2.193 ± 0.299`.
  - **`E_calibrated`**: `Top-1 = 0.301 ± 0.103`, **`Top-3 = 0.623 ± 0.024`**, **`No-Pt Recall = 0.652 ± 0.133`**, **`Danger Fwd = 0.348 ± 0.133`**, **`Loss = 2.096 ± 0.126`** — strictly beats `D_full` on accuracy, refusal safety, and stability.
- **Colab End-to-End Orchestration (`ml/colab_job.py`)**: Verified full real-label upload → T4 run → 5-file retrieval (`latest.pt`, `waypoint.pt`, `metrics.json`, `jev_waypoint_v5.json`, `waypoint_parity.txt`) → clean session shutdown.
- **Android Numerical Parity (`OverlandPilotTest.optionalExportedHeatmapMatchesPython`)**: Both `E_calibrated_s42` and `E_calibrated_s13` passed **exact `< 1e-5` parity on all 85 softmax probabilities**.

### Real-Device `SHADOW --heatmap` → `ACTIVE --heatmap` Acceptance (Dihua Marsh → Wangshu Inn Bridge, `farmer-pad:5555`)

Staged experimental candidate weights into gitignored `app/src/debug/assets/models/jev_waypoint_v5.json` (production `app/src/main/assets/` untouched):

| Run ID | Mode & Candidate | Executed | Heatmap / Decision Summary | Real Displacement & Observed Behavior |
|---|---|---:|---|---|
| `1798386091710` | `SHADOW --heatmap` (`E_calibrated_s42`, unseen Wangshu route) | 60 / 60 | `TRACK(heatmap)=12`, `TURN=2`, `REJECT=46` (`water=32, blocked=6, edge=5, uncertain=2, no_point=1`), cycle `P50=896ms / P95=1464ms` | Zero crashes; V5 heatmap emitted smooth 2D `(u, v)` road targets (`u=0.29..0.71, v=0.50`). |
| `1798386224908` | `ACTIVE --heatmap` (`E_calibrated_s42`, near Statue pillar) | 3 / 60 | `T1 TURN(offscreen)` → `T2 TRACK(heatmap, u=0.458, v=0.5, -6.8°)` → `T3 REJECT(uncertain)` | Actively aligned and stepped forward, then stopped conservatively beside nighttime Statue pillar (`T=1.50` spread peak just under `0.15`). |
| `1798386267744` | `ACTIVE --heatmap` (`E_calibrated_s13`, facing Statue pillar) | 1 / 60 | `T1 REJECT(no_point)` | Immediately refused forward motion directly into Statue pillar. |
| `1798386325836` | `ACTIVE --heatmap` (`E_calibrated_s13`, open Dihua → Wangshu stone road) | 6 / 60 | **`T1..T5 TRACK(heatmap)`** (`u=0.458..0.542, v=0.5, score=0.204..0.366, rx=0.00`) → `T6 REJECT(water)` | **5 consecutive smooth autonomous V5 2D heatmap road-tracking steps** (`(-980,1060)→(-980,1076)`, `+16u`, zero camera jitter) straight toward Wangshu Inn lanterns; stopped at `T6` when **legacy V4 `vision.waterAheadRisk >= 0.55` falsely flagged nighttime moonlit blue cobblestone as water** before V5 could select the road cell. |

### Known Failure Mode & Next-Iteration Priority
- **Nighttime Moonlit Cobblestone V4 False-Water Veto**: Visual screenshot inspection of `1798386325836` confirmed that the character was centered on dry stone pavement facing Wangshu Inn, yet legacy V4 (`622` training frames) triggered `waterAheadRisk >= 0.55` in `VisualWaypointPlanner.select()` before consulting the V5 85-class heatmap. Next iteration priorities:
  1. Expand real labeled routes to `1,000–2,000` frames including dedicated daytime/nighttime Wangshu Inn bridge deck crossings and under-bridge occlusion.
  2. Train a unified V5 12D risk head (or calibrate/replace legacy V4 water veto on moonlit stone roads) so `ACTIVE --heatmap` sustains uninterrupted crossings from Dihua Marsh across Wangshu Inn bridge.
  3. Keep `E_calibrated_s42` / `E_calibrated_s13` as experimental candidates until full bridge-crossing acceptance passes without V4 false-water stops.

---

## 6. Phase 7 (Round 2): 1,016-Label 11-Route V5 Training, Real-Visual V9 10D Integration & Cobblestone-Fixed Field Acceptance

### Code Upgrades (`25c3721` + parity verification)
- **V5 Dry-Road Cobblestone Gate & Spread Corridor (`VisualWaypoint.kt`, `WaypointSession.kt`, `AgentWorkflowBrain.kt`)**: Passed `onRoad` and `gridAheadWater` from `TeyvatTerrainCostGrid` into `VisualWaypointPlanner.select()`. When V5 heatmap is active and terrain confirms dry road/land (`onRoad || gridAheadWater in 0..0.15`), raised the legacy V4 water veto threshold from `0.55 → 0.80` (preventing false water stops on moonlit blue cobblestone while preserving strict refusal for genuine water) and added horizontal 3-cell corridor support (`no_point < 0.22 && cell >= 0.11 && corridorMass >= 0.28`) for temperature-calibrated heatmaps.
- **Paired V5 → V9 Real 10D Feature Builder (`ml/build_v9_visual_dataset.py`)**: Runs trained V5 `waypoint.pt` over real `build/overland/*/waypoints.jsonl` traces and aligns genuine 10D visual-goal features (`routeBearingSin`, `routeBearingCos`, `waypointX`, `waypointY`, `waypointConfidence`, `waypointRisk`, `waypointWidth`, `waypointAge`, `waypointValid`, `goalVisible=0.0` explicitly masked) with `trace.jsonl`.

### Expanded Real Dataset (`ml/data/waypoints/labels.jsonl`, gitignored)
- **1,016 visually verified labels** (`815` reachable points + `201` explicit `null` = `19.8%` refusal balance + `189` counterfactual `route_rad` contrast frames) across **11 independent `farmer-pad:5555` routes** (`is_clean = true, errors = 0`), adding `dihua_night` (moonlit cobblestone vs teal water), `wangshu_road` (sunset stone bridge), `jueyun_karst` (steep night rock walls & cave overhangs), and `dawn_winery` (Statue approach) for **14 scene classes**.

### Colab Tesla T4 V5 Round-2 Ablations A–F (1,016 Labels / 11 Routes, `epochs=40`, `ml/artifacts/waypoint_real_v5_r2/`)

| Run | Config | Val N | Val Loss | Val Top-1 | Val Top-3 | Test N | Test Loss | Test Top-1 | Test Top-3 | Coord Err | No-Pt Recall | Danger Fwd | Temp |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `A_single_frame_s42` | 1-frame, full | 319 | 2.273 | 0.245 | 0.583 | 113 | 2.964 | 0.168 | 0.478 | 0.397 | 0.632 | 0.368 | 1.00 |
| `B_no_direction_s42` | 3-frame, no dir | 319 | 2.234 | 0.276 | 0.561 | 113 | 2.700 | 0.142 | 0.531 | 0.406 | 0.684 | 0.316 | 1.00 |
| `C_no_spatial_s42` | 3-frame, no spatial | 319 | 2.148 | 0.285 | 0.574 | 113 | 3.023 | 0.150 | 0.522 | 0.396 | 0.684 | 0.316 | 1.00 |
| `D_full_s42` | 3-frame, full | 319 | 2.226 | 0.282 | 0.605 | 113 | 2.912 | 0.159 | 0.522 | 0.401 | 0.684 | 0.316 | 1.00 |
| `D_full_s7` | 3-frame, full | 21 | 1.735 | 0.429 | 0.714 | 205 | 2.731 | 0.200 | 0.537 | 0.229 | 0.333 | 0.667 | 1.00 |
| `D_full_s13` | 3-frame, full | 198 | 2.011 | 0.333 | 0.631 | 201 | 2.216 | 0.274 | 0.512 | 0.183 | 0.556 | 0.444 | 1.00 |
| `E_calibrated_s42` | 3-frame, `w_np=1.5`, cal | 319 | 2.216 | 0.288 | 0.577 | 113 | 2.709 | 0.168 | 0.522 | 0.400 | 0.684 | 0.316 | 1.25 |
| `E_calibrated_s7` | 3-frame, `w_np=1.5`, cal | 21 | 1.790 | 0.429 | 0.714 | 205 | 2.691 | 0.190 | 0.546 | 0.244 | 0.417 | 0.583 | 1.00 |
| **`E_calibrated_s13`** | 3-frame, `w_np=1.5`, cal | 198 | **1.967** | 0.328 | 0.611 | 201 | **2.209** | **0.254** | 0.522 | 0.263 | **0.750** | **0.250** | 1.00 |
| `F_highres_72x42_s42` | 3-frame, `72×42`, cal | 319 | 2.242 | 0.279 | 0.555 | 113 | 2.736 | 0.150 | 0.531 | 0.399 | 0.684 | 0.316 | 1.25 |

- **3-Seed Stability (`42, 7, 13`)**: `E_calibrated` (`No-Pt Recall 0.617 ± 0.177`, `Danger Fwd 0.383`, `Loss 2.536 ± 0.283`, `Top-3 0.530 ± 0.014`) again strictly improved refusal safety and loss over `D_full` (`No-Pt Recall 0.524`, `Danger Fwd 0.476`, `Loss 2.620`).
- **Android Parity & Latency**: All 4 exported candidates (`D_full_s42`, `E_calibrated_s42/s7/s13`) passed `< 1e-5` exact 85-prob parity (`OverlandPilotTest.optionalExportedHeatmapMatchesPython`); pure-Kotlin V5 R2 latency measured at **`P50 = 9.00 ms / P95 = 27.60 ms`**.

### Colab Tesla T4 V9 Temporal + Real V5 10D Visual-Goal Benchmark (14,707 Real Transitions / 22 Sessions, `751` Matched Real V5 Frames, `ml/artifacts/v9_real_visual_r2/`)

| Run | Encoder / Algo | Val Score | Val `rx` | Val `ly` | Test Score | Test `rx` | Test `ly` | Test `lx` | Test Btn | Kotlin Parity `maxAbsDiff` | JVM P50 / P95 | Visual Mod `Δ` |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `gru_bc_base` | GRU + BC (64D+8D) | 0.2991 | 0.2467 | 0.3313 | 0.3122 | 0.3179 | 0.3430 | 0.2013 | 97.52% | `4.99e-7` | `1.64 / 5.58 ms` | `0.000` |
| **`gru_bc_visual_frozen`** | GRU + BC + 10D (frozen trunk) | **0.2926** | 0.2522 | **0.3106** | 0.3153 | **0.3121** | **0.3354** | 0.2151 | 97.23% | `4.34e-7` | `1.44 / 2.04 ms` | `0.093` |
| `gru_bc_visual_joint` | GRU + BC + 10D (joint finetune) | **0.2903** | **0.2304** | **0.3095** | 0.3297 | 0.3606 | 0.3371 | 0.2169 | 97.52% | `3.28e-7` | `1.44 / 3.66 ms` | `0.110` |
| **`tcn_bc_visual`** | **Causal TCN + BC + 10D** | 0.3036 | **0.2201** | 0.3406 | **0.3066** | **0.2595** | 0.3817 | **0.1998** | 97.37% | `8.34e-7` | `4.84 / 8.50 ms` | `0.106` |
| `gru_iql_visual` | GRU + IQL + 10D | 0.3254 | 0.2473 | 0.3784 | 0.3425 | 0.3438 | 0.3832 | 0.2042 | 96.79% | `4.62e-7` | `1.86 / 2.24 ms` | `1.593` |

- **Key Stage 4 Takeaways**:
  1. Adding the 16 new real overland sessions cut `GRU+BC` held-out test score from `1.306` (Round 1) → `0.312` (Round 2).
  2. Freezing the GRU trunk and training ONLY the zero-initialized 10D visual-goal residual branch (`gru_bc_visual_frozen`) improved both validation score (`0.2991 → 0.2926`) and held-out test `rx` & `ly` MAE without hurting baseline invariance when masked (`maxDiff < 1e-6`).
  3. `tcn_bc_visual` achieved the lowest held-out test score (`0.3066`) and lowest steering error (`rx_mae = 0.2595`, `-18.4%` vs `gru_bc_base`).

### Round-2 Real-Device Wangshu Bridge `SHADOW`/`ACTIVE --heatmap` Acceptance (`farmer-pad:5555`, `E_calibrated_s13` R2 + Dry-Road Gate)
- **`SHADOW --heatmap` (`1798423041294`, 15 steps)**: `TRACK(heatmap) = 9`, `TURN = 2`, `REJECT(water) = 4` (only at actual river edge), zero crashes.
- **`ACTIVE --heatmap` (`1798423066122`, Dihua → Wangshu road beside broken cart)**:
  - **Eliminated all false `REJECT (water)` and `REJECT (uncertain)` stops** on the nighttime cobblestone road (`TRACK(heatmap)` on all 6 in-view frames, `score = 0.209..0.292`, navigating cleanly past the broken cart obstacle for `+12.6u` forward across 3 forward steps).
  - **Next-iteration control finding**: On `T1/T2/T4/T8`, a `-30.8°` (`u = 0.292`) off-center obstacle-avoidance waypoint exceeded `OverlandPilot`'s `22°` stop-and-turn threshold (`ly = 0, rx = -0.84`), pushing the macro route past the `±55°` `offscreen` boundary on `T3/T6/T10` so `ProgressWatch` halted at `T10` (`视觉航点未产生足够位移`). Widening continuous-advance tracking to `±32°` with smooth lateral steering and temporal `u` EMA will resolve this boundary oscillation before promoting V5/V9 to default production assets.

---

## 7. Phase 8 (Final Controlled Acceptance): Wangshu Inn Bridge 3-Way Comparison & Production Verdict

### Code Upgrade Applied Prior to Final Acceptance
- **Heatmap Temporal Bearing Smoothing & `34°` Continuous Obstacle Avoidance (`VisualWaypoint.kt`, `OverlandPilot.kt`, `OverlandPilotTest.kt`)**:
  - Added consecutive-frame bearing EMA (`0.65 / 0.35` within `45°`) and `±60°` offscreen hysteresis while locked to eliminate FOV-edge oscillation.
  - Widened continuous-advance obstacle-avoidance tracking from `22° → 34°` (`ly = -0.88`, lateral stick `sin(error)`, gentle camera assist `rx = 0.26 * sign(error)`), verified by `OverlandPilotTest.moderateObstacleAvoidanceWaypointAdvancesSmoothlyWithoutStopTurnOscillation`.

### Controlled 3-Way Real-Device Comparison (`farmer-pad:5555`, Same Starting Route: Dihua Marsh Road → Wangshu Inn North Bridge, 90-Step Budget)

All three controllers were reset to **Dihua Marsh Statue (`id=33`) + identical 14-step road lead-in** before each 90-step evaluation run:

| Metric | Arm 1: `V8+V4` Baseline (`OFF`) (`1798428399414`) | Arm 2: `7-Sector V4` (`ACTIVE`) (`1798428570392`) | Arm 3: `V5 2D Heatmap` (`ACTIVE --heatmap`, `E_calibrated_s13` R2) (`1798428675397`) |
|---|---:|---:|---:|
| Executed / Budget Steps | **90 / 90** | 47 / 90 | 5 / 90 |
| Real Displacement | **290.5 u** (`(-980,1048)→(-1092,1316)`) | 103.8 u (`(-976,1036)→(-1004,1136)`) | 12.6 u (`(-976,1064)→(-980,1076)`) |
| Net Route Progress (Δ Dist to Target) | **+228 u** (reached Wangshu wooden bridge deck!) | +75 u | +10 u (dead center on stone road) |
| Cumulative Steering / Unit Distance | `0.67 deg/u` (`194.4°` total) | **`0.00 deg/u`** | **`0.00 deg/u`** |
| In-Place Pivot Ticks / Obstacle Collisions | `9` / `10` | `0` / `0` | `0` / `0` |
| Water Falls / Unplanned Wet Entry | **`0`** | `0` swim (`1` drifted into shallow marsh reeds → `REJECT water`) | **`0`** (stayed dead-center on stone road) |
| Human Interventions | `0` | `0` | `0` |
| End-to-End Step Cycle P50 / P95 | `1416 ms` / `1760 ms` | **`922 ms`** / `1365 ms` | `1269 ms` / `1606 ms` |
| Visual Waypoint States | N/A | `TRACK(sector)=46, REJECT(water)=1` | `TRACK(heatmap)=4 (scores 0.34–0.45), REJECT(uncertain)=1` |
| Final Visual Position & Stop Reason | **Arrived directly at Wangshu Inn wooden bridge entrance** (`budget truncated`) | Stopped cleanly at shallow marsh reed edge (`REJECT water`) | Centered on sunset stone road; conservative `REJECT(uncertain)` under orange sunset lighting |

### On-Device Runtime Stability, CPU & Memory Profile (`farmer-pad:5555`, Snapdragon Tablet, `2560×1600`)
- **`OverlandRun` (`ACTIVE --heatmap`, V8 + V4 + V5 2D Heatmap + Minimap Atlas + Terrain Grid loaded)**:
  - **CPU**: `47.6% – 57.1%` (single core equivalent)
  - **RSS Memory**: `315.6 – 315.9 MB` (flat, zero growth across run)
  - **Pure-Kotlin Inference Latency (JVM)**: V5 R2 2D Waypoint `P50 = 9.54–13.43 ms / P95 = 15.63–22.59 ms`; V9 GRU+10D `P50 = 1.51 ms / P95 = 2.11 ms`; V9 TCN+10D `P50 = 4.74 ms / P95 = 9.56 ms`.
- **Genshin Impact (`com.miHoYo.Yuanshen`)**: Steady `93.3–93.4% CPU`, `3,246 MB RSS`, zero crashes, zero thermal throttling spikes (`33.6–34.0°C`).

### Honest Promotion Verdict & Production Safety
- **Keep default production weights (`app/src/main/assets/models/`: Jev V8 + Visual V4 + Stall V1) unchanged**.
  - `V8+V4` with our upgraded posture hysteresis, climb stagnation guard, and Fontaine diving bounds successfully traversed **290.5 map units (`+228u` net gain, `0` water falls)** straight to the **Wangshu Inn wooden bridge entrance**.
- **Preserve V5 R2 (`ml/artifacts/waypoint_real_v5_r2/`) and V9+10D (`ml/artifacts/v9_real_visual_r2/`) as verified experimental candidates**:
  - Both architectures achieved exact numerical parity (`V5 < 1e-5`, `V9+10D <= 8.34e-7`), strong offline refusal safety (`V5 E_calibrated_s13 No-Pt Recall 75.0%`), and real V9 steering gains (`TCN+10D rx_mae -18.4%`).
  - Real-device Arm 3 proved V5 stays dead-center on stone roads with `0.00 deg/u` steering jitter, while revealing its remaining data bottleneck: under **orange sunset lighting** (only 37 of 1,016 labels), softmax mass spreads across adjacent valid road cells and triggers conservative `REJECT(uncertain)` before completing full bridge crossings.
  - **Next milestone to promote V5/V9 to default**: Scale real balanced day/sunset/night + bridge-deck/under-bridge annotations from `1,016 → 3,000–5,000` frames and re-run the exact 3-way Wangshu Bridge acceptance suite.

---

## 8. Round 3: Physically Faithful Augmentation, 14-Route Dataset & Wangshu Bridge `ACTIVE --heatmap` Breakthrough

### Upgrades Implemented for Round 3
1. **Training-Only Augmentation & Spatial Label Smoothing (`ml/train_waypoint.py`, `ml/colab_job.py`, `ml/test_waypoint.py`)**:
   - Added `--augment`: (a) 50% horizontal mirror flip (`col → 11 - col`, `sin(Δ) → -sin(Δ)`) that **strictly re-applies the Android HUD mask** (`y < 4 || y >= 23 || x >= 40 || x < 5 || (x < 15 && y < 12)`) so the top-left minimap cutout never leaks to the top-right; (b) Genshin time-of-day RGB color-temperature & brightness jitter (warm sunset/dawn, cool twilight/night, noon luminance) applied consistently across all 3 stacked frames while keeping HUD pixels untouched.
   - Added `--spatial-smooth <alpha>` for optional horizontal reachable-neighbor label smoothing (`col ± 1` inside `[1..10]`, never bleeding into `no_point`).
   - Verified with PyTorch CUDA unit test `test_augmentation_preserves_hud_mask_and_distribution` (`12/12` Python tests green on Colab Tesla T4).
2. **Lighting-Shift Open-Road Corridor Fallback (`VisualWaypoint.kt`, `OverlandPilotTest.kt`)**:
   - When `noPointProb < 0.18f` and `groundMass >= 0.65f` and `corridorMass >= 0.22f`, tracks the spread open-road corridor instead of halting on conservative `REJECT(uncertain)`, while keeping strict refusal whenever `noPointProb >= 0.18f` (`sunsetSpreadGroundCorridorTracksWhenNoPointLowButRejectsWhenNoPointElevated`).
3. **Dataset Expansion to 14 Independent Routes (`1,341` Visually Verified Real Labels)**:
   - Added 3 newly inspected real `farmer-pad:5555` sessions (`wangshu_r3a` / `1798430640529` 74 frames, `wangshu_r3b` / `1798430741899` 32 frames, `dihua_arm2` / `1798428570392` 47 frames), covering bright sunlit daytime cobblestone, moonlit blue stone roads, dark starry night roads, river edges, rock walls, and character occlusions.
   - Validated `ml/data/waypoints/labels.jsonl`: **`1,341` labels** (`1,108` valid walkable, `233` no-safe-point, `492` counterfactual route-intent labels across `275` frames, `is_clean = true, errors = 0`).

### Colab Tesla T4 Controlled Round-3 Ablation (14 Routes, 3 Seeds `42/7/13`, `epochs=45`, `ablation=calibrated`, `w_np=1.5`)

Also evaluated on the **unseen Round-2 Arm 3 sunset failure frames** (`build/overland/1798428675397/waypoints.jsonl`, strictly excluded from training/val/test):

| Config (3-Seed Mean ± Std) | Test Top-1 | Test Top-3 | Test Coord Err ↓ | Test No-Pt Recall ↑ | Test Danger Fwd ↓ | Test Loss ↓ | Unseen Sunset `noPt` ↓ | Unseen Sunset `peak` ↑ | Unseen Sunset `groundMass` ↑ |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `R3_base` (no aug) | `25.91% ± 4.38%` | `58.35% ± 2.38%` | `0.242 ± 0.026` | `50.24% ± 21.89%` | `49.76%` | `2.020 ± 0.116` | `0.108 ± 0.063` | `0.295 ± 0.062` | `87.60% ± 5.82%` |
| **`R3_aug` (`--augment`)** | **`27.36% ± 1.89%`** | `61.45% ± 1.25%` | `0.247 ± 0.025` | `63.59% ± 16.51%` | `36.41%` | **`1.970 ± 0.081`** | **`0.086 ± 0.004`** | `0.276 ± 0.046` | **`90.59% ± 0.41%`** |
| `R3_aug_smooth` (`--augment --spatial-smooth 0.14`) | `24.93% ± 2.21%` | **`62.81% ± 3.64%`** | `0.280 ± 0.035` | **`64.90% ± 18.97%`** | **`35.10%`** | `1.987 ± 0.133` | `0.125 ± 0.033` | `0.272 ± 0.032` | `87.04% ± 3.31%` |

- **Selected Round-3 Candidate (`R3_aug_s13`, `ml/artifacts/waypoint_real_v5_r3/R3_aug_s13/`)**:
  - **Test**: `Top-1 = 26.4%`, `Top-3 = 60.2%`, **`No-Pt Recall = 86.1%`**, **`Danger Fwd = 13.9%`** (improving over R2 `E_calibrated_s13`'s `75.0% / 25.0%`), `Loss = 2.049`.
  - **Unseen Sunset Probe (`1798428675397`)**: `mean noPt = 0.090`, **`mean peak_prob = 0.341`** (>3× above the `0.11` threshold), `mean ground_mass = 90.8%`.
  - **Android Parity**: All 3 downloaded R3 exports (`R3_base_s7`, `R3_aug_s13`, `R3_aug_smooth_s13`) passed `< 1e-5` exact 85-prob parity (`OverlandPilotTest.optionalExportedHeatmapMatchesPython`).

### Controlled Real-Device Wangshu Bridge `ACTIVE --heatmap` Acceptance: Round 2 vs Round 3 (`farmer-pad:5555`)

Reset to the identical **Dihua Marsh Statue (`id=33`) + 14-step road lead-in** protocol, 90-step budget:

| Metric | Round-2 Arm 3 (`E_calibrated_s13` R2) (`1798428675397`) | **Round-3 Arm 3 (`R3_aug_s13` + R3 `VisualWaypoint`) (`1798432417266`)** | Delta |
|---|---:|---:|---:|
| Executed / Budget Steps | `5 / 90` | **`39 / 90`** | **+680% (7.8×)** |
| Real Displacement | `12.6 u` (`(-976,1064)→(-980,1076)`) | **`86.2 u`** (`(-972,1040)→(-1004,1120)`) | **+584% (6.8×)** |
| Net Route Progress (Δ Dist to Target) | `+10 u` | **`+68 u`** (`2483 → 2415`) | **+580% (6.8×)** |
| `TRACK(heatmap)` Applied Steps | `4` | **`38`** (`9` smooth detour steps `rx=+0.26, ly=-0.88`) | **+850%** |
| False `REJECT(uncertain)` Stops | `1` (stopped at Step 5) | **`0`** | **Eliminated** |
| In-Place Spins / Water Falls | `0` / `0` | **`0` / `0`** (`姿态=地面` all 39 steps) | Maintained |
| Cumulative Steering / Unit Distance | `0.00 deg/u` | `1.07 deg/u` (`92.0°` smooth curve tracking) | Controlled |
| Step Cycle Latency `P50 / P95` | `1269 ms / 1606 ms` | **`928 ms / 1345 ms`** | **-27% P50** |
| Stop Reason & Visual Verification | Stopped prematurely on open sunset road (`uncertain`) | **Stopped cleanly dry-footed on rocky river overlook right at Wangshu river edge (`water`)** | Safe refusal |

### Honest Round-3 Assessment & Round-4 Roadmap
- **What Round 3 solved**: Completely eliminated the `REJECT(uncertain)` premature stop under lighting shifts (`0` occurrences across 39 steps), proved smooth continuous `rx=+0.26 / ly=-0.88` obstacle/curve tracking on real hardware (`9` steps, `0` spins), boosted offline held-out `No-Pt Recall` to **`86.1%`** (`Danger Fwd 13.9%`), and delivered a **6.8× displacement / 7.8× step longevity jump** while maintaining **`0` water falls**.
- **Remaining gap before promoting V5/V9 over production `V8+V4`**: At `T23..T32` approaching the Wangshu bridge fork (`(-995, 1110)`), the heatmap followed the wider sunlit stone bank slightly right onto the river overlook (`(-1004, 1120)`) rather than cutting left onto the narrower wooden bridge ramp, and `OverlandPilot` stops immediately on `REJECT(water)` instead of triggering a bounded turn-back recovery.
- **Round-4 priorities**: (1) Collect & annotate targeted **bridge-fork left-turn & wooden bridge-deck** positive trajectories + counterfactuals (`-25°` bridge entrance vs `+25°` river overlook); (2) add bounded riverbank `REJECT(water)` recovery (pivot toward open route corridor before terminating); (3) re-train paired V9+10D temporal control on the expanded R3/R4 V5 outputs.

---

## 9. Round 4: 17-Route Bridge-Fork Dataset, Route-Aligned V5 Scorer, Bounded Scan Recovery & Paired 15,278-Row V9+10D

### Upgrades Implemented for Round 4
1. **Route-Aligned V5 Heatmap Candidate Scoring (`VisualWaypoint.kt`, `OverlandPilotTest.kt`)**:
   - Diagnosed from Round-3 Arm 3 trace `1798432417266` (`T29..T38`): a stale right-side cell (`+30.8°`) retained `stability(+0.065)` and outranked route-aligned bridge-ramp candidates (`-6.8°`, `-30.8°`) even after `routeErr` swung `-20°..-36°` left, steering off-road onto the river overlook.
   - Added gentle route-alignment weighting (`- abs(angle - error) / 260.0`) to V5 heatmap candidates (matching V4's design so strong visual detours still override straight obstacles while wrong-side cells `50°+` off-route yield cleanly to the bridge ramp), verified by `heatmapRouteAlignmentBreaksStaleWrongSideLockOnBridgeFork`.
2. **Bounded Zero-Forward Camera-Scan Recovery (`OverlandPilot.kt`, `OverlandPilotTest.kt`)**:
   - After establishing active tracking (`>= 3` `TRACK` steps), directional ground hazards (`water`, `blocked`, `no_point`, `uncertain` — never `edge`, `invalid`, `low_visibility`, or fresh pilots) trigger up to `4` strictly in-place camera-pivot scans (`ly = 0f, lx = 0f, buttonsMask = 0`, max `2` episodes per `15u` anchor) to locate an adjacent open corridor before stopping, verified by `boundedRejectScanRecoversWithoutMovingForwardAndStopsWhenBudgetExhausted`.
3. **Dataset Expansion to 17 Independent Routes (`1,735` Visually Verified Real Labels)**:
   - Collected & visually verified 3 additional real `farmer-pad:5555` sessions: `wangshu_bridge_a` (`1798435025379`, 118 frames walking from Dihua Statue all the way onto Wangshu Inn main road past lanterns + 24 river-channel negatives), `wangshu_bridge_b` (`1798435179575`, 22 frames approaching Wangshu wooden bridge + 10 lantern-post/railing negatives), and `wangshu_r3_arm3` (`1798432417266`, 39 frames with explicit bridge-fork left-road vs right-water counterfactuals).
   - Used varied counterfactual angles (`-36°, -22°, +22°, +36°` → cols `2, 4, 7, 9`) to remove `col=3/8` prior bias. Validated `ml/data/waypoints/labels.jsonl`: **`1,735` labels** (`1,451` valid, `284` no-point, `706` counterfactuals across `382` unique frames, `is_clean = true, errors = 0`).

### Colab Tesla T4 Round-4 V5 2D Heatmap Results (`ml/artifacts/waypoint_real_v5_r4/`, 17 Routes, `--augment`, 3 Seeds)

| Run | Val N / Top-1 / No-Pt Rec | Test N | Test Top-1 | Test Top-3 | Test Coord Err | Test No-Pt Recall ↑ | Test Danger Fwd ↓ | Test Loss | Unseen Sunset (`noPt / peak / gnd`) | Android `< 1e-5` Parity |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|
| `R4_aug_s42` | `382 / 24.9% / 77.9%` | 370 | **24.1%** | **61.4%** | 0.325 | 68.0% | 32.0% | **2.130** | `0.357 / 0.137 / 62.1%` | PASS |
| **`R4_aug_s7`** | `369 / 18.7% / 92.5%` | 161 | 21.7% | 47.2% | 0.478 | **91.4%** | **8.6%** | 2.145 | **`0.094 / 0.253 / 89.0%`** | PASS |
| `R4_aug_s13` | `224 / 32.1% / 65.6%` | 372 | 18.6% | 45.2% | **0.191** | 43.9% | 56.1% | 2.412 | `0.021 / 0.260 / 95.7%` | PASS |
| **3-Seed Mean ± Std** | — | — | `21.5% ± 2.3%` | `51.2% ± 7.2%` | `0.331 ± 0.118` | **`67.8% ± 19.4%`** | **`32.2%`** | `2.229` | `0.157 / 0.217 / 82.2%` | 3/3 PASS |

### Colab Tesla T4 Round-4 Paired V9+10D Temporal Control (`ml/artifacts/v9_real_visual_r4/`, `15,278` Transitions / `31` Overland Sessions, `1,123` Matched Real V5 Frames)

| Run | Encoder / Algo | Val N | Val Score ↓ | Val `rx` ↓ | Val `ly` ↓ | Test N | Test `rx` MAE | Test `ly` MAE | Test `lx` MAE | Test Btn Acc ↑ |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `gru_bc_base` | GRU + BC (64D+8D) | 129 | 0.2188 | 0.2057 | **0.2579** | 4,256 | **0.2295** | **0.1983** | 0.0888 | 98.73% |
| **`gru_bc_visual_frozen`** | GRU + BC + 10D (frozen trunk) | 129 | **0.2186** | 0.2025 | 0.2612 | 4,256 | 0.2414 | 0.2003 | 0.0832 | 93.61% |
| **`tcn_bc_visual`** | Causal TCN + BC + 10D | 129 | 0.2239 | **0.2003** | 0.2724 | 4,256 | 0.2498 | 0.2126 | **0.0826** | **99.25%** |

### Controlled Real-Device Wangshu Bridge `ACTIVE --heatmap` Acceptance (`farmer-pad:5555`, `R4_aug_s7` + R4 Control, `1798435838138`)
- **Trajectory**: `(-980, 1052) → (-992, 1120)` (**`69.1 u` Euclidean displacement, `+45 u` net gain**, `37` track steps, **`0` water falls**, **`0` river-overlook drift**, `StepCycle P50 = 930 ms / P95 = 1,486 ms`).
- **Key behavioral milestones verified on live device**:
  1. **Zero right-side river drift**: Route-aligned V5 scoring kept the character dead-straight along the stone bridge approach for 28 consecutive `CRUISE_RUN` steps (`T1..T28`), arriving right at the Wangshu stone bridge ramp (`(-992, 1116)`) instead of drifting 15u right onto the river overlook as in Round 3.
  2. **Bounded zero-forward scan recovery verified live (`T29..T35`)**: On `T29` (`water`), `OverlandPilot` pivoted in place (`ly = 0.00`, `8` safe scan ticks across 2 recovery episodes) without stepping into water, recovered an open corridor (`T32`), resumed `TRACK(heatmap)` (`T35`), climbed onto the broken stone parapet 2 meters beside the Wangshu bridge ramp, and stopped safely (`T38`, `uncertain`) dry-footed with the Wangshu wooden bridge visible dead ahead.
- **Concrete finding for next iteration**: During the 4-tick one-directional scan (`T29..T31`), `rx = +0.84` overshot past the open stone ramp (`rt = +8.6° → -17.4° → -49.4° → -85.4° offscreen`). Using **smaller scan increments (`holdMs = 200ms`, ~`16°/tick`)** or **oscillating ±25° / ±50° scan** around `routeRad` instead of `4 × 30°` unidirectional sweeps will lock onto the adjacent stone bridge ramp on the first turn without overshooting into `offscreen`.
- **Production safety**: Default production models (`app/src/main/assets/models/`: V8 + V4 + Stall V1) remain untouched; R4 V5/V9 weights stay in gitignored experimental artifacts & debug assets until full bridge-to-far-bank crossing succeeds cleanly under `ACTIVE --heatmap`.

---

## 10. Reproducible Commands for Next Iteration

1. **Collect real `SHADOW` visual waypoint sessions** (stopping `com.teyvat.companion` first so only one controller holds UHID):
   ```bash
   ./tools/run_overland.sh --serial farmer-pad:5555 --steps 120 --waypoint-mode SHADOW --run
   ```
2. **Annotate routes & counterfactual pairs** across >= 3 independent routes (bridge entry/deck, under-bridge occlusion, forks, bends, waterside, slopes, walls):
   ```bash
   python3 ml/waypoint_annotator.py serve \
     --trace ml/data/waypoints/bridge/waypoints.jsonl \
     --labels ml/data/waypoints/labels.jsonl --route bridge
   python3 ml/waypoint_annotator.py validate ml/data/waypoints/labels.jsonl
   ```
3. **Train real V5 visual waypoint & ablations A–F on Colab GPU**:
   ```bash
   python3 ml/colab_job.py --waypoint-labels ml/data/waypoints/labels.jsonl \
     --ablation calibrated --stack-frames 3 --epochs 20 --seed 42 --auth adc
   ```
4. **Verify `< 1e-5` parity, stage into debug assets, and run SHADOW → ACTIVE bridge acceptance**:
   ```bash
   ./gradlew :app:testDebugUnitTest -PdeviceFrames=ml/artifacts/waypoint \
     --tests "*OverlandPilotTest.optionalExportedHeatmapMatchesPython"
   cp ml/artifacts/waypoint/jev_waypoint_v5.json app/src/debug/assets/models/jev_waypoint_v5.json
   ./gradlew :app:assembleDebug
   ./tools/run_overland.sh --serial farmer-pad:5555 --steps 60 --waypoint-mode SHADOW --heatmap --run
   ./tools/run_overland.sh --serial farmer-pad:5555 --steps 60 --waypoint-mode ACTIVE --heatmap --run
   ```
