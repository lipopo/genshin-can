# TeyvatCompanion ML Training & Parity Engineering (`ml/`)

Independent, reproducible Python / PyTorch offline training, dataset auditing, reward re-computation, and Android inference parity toolchain.

## Directory Structure

| File | Dependencies | Purpose |
|---|---|---|
| `data_validator.py` | Python stdlib only | Validates JSONL replay files (schema, NaN/Inf, timestamp monotonicity, cross-session stitching, termination flags) and slices into clean episodes |
| `reward_engine.py` | Python stdlib only | Exact Python mirror of Kotlin `JevRlReplayLogger.computeTransitionReward` with strict `(s_t, a_t, s_{t+1})` attribution (zero future-action leakage) |
| `eval_parity.py` | Python stdlib only | Exact forward-pass parity check against production Android JSON weights (`jev_traversal_policy.json` & `jev_visual_traversability_cnn.json`) |
| `train_jev_v9_temporal.py` | PyTorch + NumPy | Next-gen Jev V9 temporal policy trainer (`GRU` / `TCN` / `MLP` × `BC` / `IQL` / `AWR` / `CQL`), episode-isolated train/val/test splits, hard-example weighting, candidate export |
| `train_tiny_cnn_v5.py` | PyTorch + Pillow | Next-gen Tiny-CNN V5 multi-frame 2D traversability & confidence-calibrated trainer |

## Safety & Production Weight Rollback Rules

1. **Never overwrite production weights directly**: Candidate models export only into `ml/artifacts/`. Production weights in `app/src/main/assets/models/jev_traversal_policy.json` and `jev_visual_traversability_cnn.json` remain untouched until a candidate passes:
   - Python ↔ Android JVM numerical parity (`max_abs_err < 1e-4`),
   - Identical-seed Evaluation Lab A/B benchmarks (`AgentBenchmarkRunner`), and
   - Zero regressions across all P0/P1/P2/P3 JVM tests.
2. **Honest hardware & data note**: Local Linux dev environments without CUDA/PyTorch can run `data_validator.py`, `reward_engine.py`, and `eval_parity.py` directly; GPU training (`train_jev_v9_temporal.py`, `train_tiny_cnn_v5.py`) is designed to run on Google Colab T4/L4 or a local PyTorch GPU machine.

## Quick Commands

```bash
# 1. Validate & inspect real replay data (zero third-party deps)
python3 ml/data_validator.py path/to/jev_rl_replay_64d.jsonl --clean-out ml/artifacts/clean.jsonl

# 2. Verify reward temporal attribution self-test
python3 ml/reward_engine.py

# 3. Run Python <-> Android JSON weight parity check
python3 ml/eval_parity.py

# 4. Train Jev V9 Temporal IQL candidate on Colab / GPU
pip install -r ml/requirements.txt
python3 ml/train_jev_v9_temporal.py --dataset ml/artifacts/clean.jsonl --encoder gru --algo iql --epochs 40
```
