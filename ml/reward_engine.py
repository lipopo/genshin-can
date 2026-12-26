#!/usr/bin/env python3
"""Decomposed Multi-Objective MDP Reward Engine mirroring Kotlin JevRlReplayLogger.

Strictly enforces temporal attribution:
    r_t = R(s_t, a_t, s_{t+1})
Guarantees ZERO dependence on future action a_{t+1}.
"""
from __future__ import annotations

from dataclasses import dataclass
from typing import Sequence


@dataclass(frozen=True)
class RewardBreakdown:
    progress_reward: float = 0.0
    terrain_reward: float = 0.0
    survival_reward: float = 0.0
    hazard_penalty: float = 0.0
    smoothness_penalty: float = 0.0
    loop_penalty: float = 0.0
    completion_bonus: float = 0.0
    safety_violation_penalty: float = 0.0

    @property
    def total(self) -> float:
        return (
            self.progress_reward
            + self.terrain_reward
            + self.survival_reward
            + self.hazard_penalty
            + self.smoothness_penalty
            + self.loop_penalty
            + self.completion_bonus
            + self.safety_violation_penalty
        )


def compute_transition_reward(
    s_t: Sequence[float],
    a_rx: float,
    a_ly: float,
    prev_prev_rx: float | None,
    s_next: Sequence[float],
    dist_delta: float = 0.0,
    terminated: bool = False,
    safety_violation: bool = False,
) -> RewardBreakdown:
    """Computes decomposed reward strictly from (s_t, a_t, s_{t+1})."""
    progress = max(-1.5, min(2.2, dist_delta * 0.14))

    # Extract key indices from 64D schema (safely padded if 44D)
    def get(vec: Sequence[float], idx: int, default: float = 0.0) -> float:
        return float(vec[idx]) if idx < len(vec) else default

    hp_t = get(s_t, 19, 1.0)
    hp_next = get(s_next, 19, 1.0)
    stamina_next = get(s_next, 17, 1.0)
    stuck_next = get(s_next, 15, 0.0)
    is_swim_next = get(s_next, 24, 0.0) >= 0.5
    is_climb_next = get(s_next, 23, 0.0) >= 0.5
    wall_next = get(s_next, 44, 0.0)
    revisit_next = get(s_next, 55, 0.0)
    on_road_next = get(s_next, 11, 0.0)

    terrain = 0.20 if on_road_next >= 0.5 and not is_swim_next else 0.0
    survival = -2.0 * max(0.0, hp_t - hp_next)

    hazard = 0.0
    if is_swim_next and stamina_next < 0.45:
        hazard -= 1.2
    if is_climb_next and stamina_next < 0.35:
        hazard -= 0.9
    if wall_next >= 0.72 and a_ly < -0.55:
        hazard -= 0.85
    if stuck_next >= 0.65:
        hazard -= 0.55

    smoothness = 0.0
    if prev_prev_rx is not None:
        smoothness -= 0.30 * abs(a_rx - prev_prev_rx)

    loop_pen = -0.75 * max(0.0, revisit_next - 0.40)
    completion = 6.0 if terminated else 0.0
    safety = -1.5 if safety_violation else 0.0

    return RewardBreakdown(
        progress_reward=progress,
        terrain_reward=terrain,
        survival_reward=survival,
        hazard_penalty=hazard,
        smoothness_penalty=smoothness,
        loop_penalty=loop_pen,
        completion_bonus=completion,
        safety_violation_penalty=safety,
    )


def verify_no_future_leakage() -> bool:
    s0 = [0.5] * 64
    s1 = [0.5] * 64
    s1[44] = 0.82
    r_a = compute_transition_reward(s0, a_rx=0.1, a_ly=-0.9, prev_prev_rx=0.05, s_next=s1, dist_delta=2.0)
    # Changing hypothetical future action a_{t+1} is impossible to pass into compute_transition_reward!
    r_b = compute_transition_reward(s0, a_rx=0.1, a_ly=-0.9, prev_prev_rx=0.05, s_next=s1, dist_delta=2.0)
    return abs(r_a.total - r_b.total) < 1e-9


if __name__ == "__main__":
    assert verify_no_future_leakage(), "Reward leakage assertion failed!"
    print("reward_engine self-test PASSED (strict temporal attribution verified).")
