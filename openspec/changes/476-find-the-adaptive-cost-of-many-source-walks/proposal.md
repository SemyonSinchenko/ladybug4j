# Proposal: Find the adaptive cost of many-source walks

Status: draft stub, from change 440 (2026-12-30). Not investigated; unplaced.

## Why

The `custom/temporal` walk controls run slower in adaptive mode than interpreted. AWS c7i.4xlarge,
temporal-medium (10 M transfers), 8 workers, one session, the recursive form (`UnrollShortWalks`
off):

| query | interpreted, single-process probe, warm | adaptive, matrix cell, warm median |
|---|---|---|
| c02_paths_k2_count_ctl, serial sources | 5.8 s | 8.0-8.1 s (gates of 438-441 and 440) |
| c02_paths_k2_count_ctl, source-parallel (440) | 1.1 s | 2.8 s |
| c05_paths_k3_count_ctl, source-parallel (440) | 3.0 s | 4.3 s |

The walks run one million sources with small frontiers, so the step predicate
(`r.amount >= 15000.00`) is evaluated in about 1.7 M edge-step calls of a few rows each. A per-call
cost of the adaptive path (the measured choice between the interpreted and generated step, its
timing, or warm-up quanta) would show exactly there. The two harnesses also differ (probe vs
runner), so the first step is a like-for-like measurement.

## What Changes (candidate)

Attribute the gap (JFR, the per-region path-choice counters) on the same runner in both modes; then
either batch the choice per source run or per morsel of sources instead of per edge-step call, or
fix whatever the attribution shows.

## Gate

AWS temporal-medium walk controls in both modes, 1 and 8 workers; LDBC-shaped variable-length
queries unchanged.
