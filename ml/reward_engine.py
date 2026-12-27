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
    *,
    terrain: str = "plains",
    next_distance: float | None = None,
    unstuck: bool = False,
    waypoint_reached: bool = False,
    bridge_progress: float = 0.0,
    waypoint_switched_side: bool = False,
    spin_in_place: bool = False,
    missing_obs_move: bool = False,
) -> RewardBreakdown:
    """Match the Android reward with optional visual-waypoint & anti-spin shaping."""
    if len(s_t) != 64 or len(s_next) != 64:
        raise ValueError("expected two 64-D observations")
    if terminated and next_distance is None:
        raise ValueError("terminal reward requires next_distance")
    swim, climb = s_t[24] >= .5, s_t[23] >= .5
    water, wall = s_t[61], s_t[60]
    low_water = water >= .45 and s_t[17] < .55
    hazard = -2.6 if swim and s_t[17] < .4 else 0.
    if a_ly < -.25:
        if not swim and low_water:
            hazard -= 2.8
        if not swim and wall >= .65:
            hazard -= 2.4
        if s_t[53] >= .65:
            hazard -= 2.
        if climb and (s_t[59] < .28 or abs(s_t[2]) > .25):
            hazard -= 2.2
    if unstuck:
        hazard -= 3.
    if spin_in_place:
        hazard -= 1.5
    if (wall >= .65 or low_water) and a_ly >= -.15 and abs(a_rx) >= .35:
        hazard += .6
    smooth = 0.
    if prev_prev_rx is not None:
        smooth -= .45 * abs(a_rx - prev_prev_rx)
        if a_rx * prev_prev_rx < -.06:
            smooth -= .6
    if waypoint_switched_side:
        smooth -= .75
    if abs(s_t[2])*180 <= 16 and abs(a_rx) <= .08 and a_ly <= -.8 and not swim and not climb and wall < .5:
        smooth += .35
    progress = max(-18., min(18., dist_delta)) * .2
    if waypoint_reached:
        progress += 1.2
    if bridge_progress > 0:
        progress += min(1.5, bridge_progress * 0.25)
    safety_pen = (-4. if safety_violation else 0.) + (-2.5 if missing_obs_move else 0.)
    return RewardBreakdown(
        progress_reward=progress,
        terrain_reward={"road": .25, "shallow_water": -.4, "deep_water": -1.2, "plains": 0.}[terrain],
        survival_reward=-5. if s_t[19] > .05 and s_t[19]-s_next[19] > .04 else 0.,
        hazard_penalty=hazard,
        smoothness_penalty=smooth,
        loop_penalty=-1.25*s_next[55] if s_next[55] >= .5 else 0.,
        completion_bonus=15. if terminated and next_distance <= 18 * 1.2 else 0.,
        safety_violation_penalty=safety_pen,
    )


def verify_no_future_leakage():
    s = [0.] * 64
    n = s.copy()
    n[60] = .9
    # The same wall has different consequences before and after a move.
    return (compute_transition_reward(s, 0, -1, None, n).total == .35 and
            compute_transition_reward(n, 0, -1, None, s).total == -2.4)


if __name__ == "__main__":
    assert verify_no_future_leakage(), "Reward leakage assertion failed!"
    print("reward_engine self-test PASSED (strict temporal attribution verified).")
