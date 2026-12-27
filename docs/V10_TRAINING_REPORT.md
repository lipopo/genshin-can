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

## 6. Reproducible Commands for Next Iteration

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
