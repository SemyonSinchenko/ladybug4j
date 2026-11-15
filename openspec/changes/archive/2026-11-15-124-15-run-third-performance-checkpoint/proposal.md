# Proposal

Depends on: 124-14-evaluate-fork-join-scheduler, 124-13-cut-scheduler-hand-offs,
124-12-batch-extend-per-bound-node-costs, 124-11-stabilize-kernel-compilation (the changes this round
measures); 124-10-run-second-performance-checkpoint (the kit, the profiles, the comparison baseline).

## Why

Changes 124.11-124.14 each run a gate of at most one hour on one instance, which answers their own
question and nothing else. Before the plan from change 125 on is reordered again, one full round must
show what the four changes did together, against the 124.10 numbers, on every workload and family,
and must fill the cells change 124.10 lost to overruns and drops (the tree ladder at SF1, coverage of
typed `small` and the ladder, adaptive-mode thresholds, LSQB and temporal gaps, and the B follow-up).

## What Changes

- **A third checkpoint on two instances**, profiles `checkpoint3-a` and `checkpoint3-b`, 15 hours
  each, derived from `checkpoint2-a` and `checkpoint2-b` with the 124.10 lessons:
  - phase bounds and contents recalibrated from the 124.10 phase times (coverage, codegen,
    lsqb-temporal and trees overran);
  - temporal `medium` native moves from coverage to `lsqb-temporal`;
  - one-worker typed cells run two forks so the fork spread is visible;
  - the 124.10 follow-up cells (idle states on per-row work, memory budgets at typed `large`, the
    `large` repeat) and the adaptive-threshold cells join the main profiles;
  - the tree ladder: the 124.10 tree and the trees after 124.11, 124.12, 124.13 and 124.14 (HEAD).
- **Cross-session comparison:** `checkpoint3.py report --previous <124.10 results>` lists, per family
  and cell, the ratio to the 124.10 value, labelled noisy when either session's calibrations or shared
  cells fail the noise rule.
- **Session report and decision** in this change's design.md, as change 124.10 does.

## Non-goals

- Engine changes or defaults. LDBC SF3 and SF10 stay out unless the maintainer adds them.
- Committing raw results; they go to `.agents-memory/124-15/`.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `benchmark/perf-harness`: cross-session comparison in the checkpoint report; fork spread of
  one-worker cells.

## Impact

- `benchmark/harness/remote/`: profiles `checkpoint3-a` and `checkpoint3-b` (in `checkpoint2.py` or a
  thin `checkpoint3.py` on top of it), the comparison report, `remote.sh` result directories.
- No engine code. `openspec/README.md`: row 124.15.
