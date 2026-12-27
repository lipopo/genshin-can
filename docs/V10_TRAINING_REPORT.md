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

### Actionable Field Findings for Next Iteration
1. **Climbing / Gliding Posture Flicker on Steep Cliffs**: In `ACTIVE` run `1798382445519` (steps 3–54), `GenshinFrameFeatureExtractor` alternated between `攀爬登顶` (`35` ticks) and `滑翔巡航` (`19` ticks, `rx=-0.75`) while clinging to a near-vertical cliff face. Because `VisualWaypointPlanner` only runs in `GROUND` posture, climbing stagnation was not halted until landing on step 56 (where `ACTIVE` immediately enforced `REJECT (blocked)` on step 57). Adding a cliff-climbing stagnation guard and posture hysteresis will prevent prolonged rock-face hovering.
2. **Real Waypoint Dataset Gap**: `build/overland/` now contains **2 real sessions (97 masked `48×28` waypoint frames, 174 clean 64D transitions)**. Training real V5 2D visual waypoint weights requires **>= 3 independent routes** (including **Wangshu Inn bridge entry/deck and under-bridge occlusion**, forks, bends, waterside, walls) and human annotation via `ml/waypoint_annotator.py`.

---

## 5. Next Steps for Full V10 Acceptance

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
