# Proposal

Depends on: 135-run-fourth-performance-checkpoint (its kit, `checkpoint4.py`, and its numbers as
the previous session); 135.1-135.9 (the changes whose effect against native this measures);
135-5-1-measure-jit-compile-tail, 135-6-1-measure-steady-state-over-time and
135-8-1-warm-up-past-overlapping-compilations (the runner rules every cell now uses).

## Why

Change 136 (generated hash, aggregate and top-k stages) is the largest code-generation change left
in the runtime-model block, and its proposal says it is "aimed by [change 135's] measurements". The
numbers behind it no longer hold:

- **Motivation numbers are older than the fixes.** 136 cites change 124.15: grouping 2.2-2.6x,
  aggregation 3.9x and top-k 3.3-3.7x native. Change 135.3 has since brought typed grouping from
  2.06x to 1.21x native.
- **The method behind every native ratio was flawed.** Changes 124.15 and 135 measured with the old
  warm-up rule. Change 135.5.1 found the one-worker medians 15-59 % too slow, and change 135 found
  that warm-up length alone moved its ten worst LDBC queries from 4.17x to 2.44x native.
  Changes 135.6.1 and 135.8.1 then changed the measured window and the warm-up again. The typed and
  fan-out cells of the kit still use `TYPED` (2-5 s warm-up, no minimum measurement time), so no
  typed ratio was ever taken under the current rules.
- **Native ratios after the fixes are unknown.** Every gate of changes 135.1-135.9 compared the
  tree with its own base, not with native. The extend, lookup and per-execution fixes also change
  how much of a real query aggregation and top-k take.

Designing generated stages from these numbers risks building them where the gap is gone, or where
the time lies outside the loop being generated. A full checkpoint (3 x 15 h) is not needed for that
question; a short same-session native comparison under the current runner rules is.

## What Changes

- **Native re-baseline** (design D1, D2): native and interpreted cells, interleaved on the same
  host, with the current runner rules (`MEASURE`) for every timing cell, typed and fan-out
  included:
  - LDBC SF0.1 and SF1 at one worker (two forks) and four workers (one fork);
  - typed `medium`, one worker, a 62-query subset covering scan, filter, expressions, grouping,
    aggregation, distinct, top-k and extend over nine column types;
  - temporal `medium`, one worker;
  - the fan-out ladder, one worker.
- **Profiles that aim change 136** (design D3): CPU recordings of the grouping, aggregation,
  distinct and top-k queries, interpreted, with native's per-operator profile of the same queries.
- **Open items from change 135** (design D4):
  - 16 forks each of q10 (interpreted) and q12 (adaptive), so the whole-fork states of change 135.6.2
    are counted under the current warm-up;
  - the string `CONTAINS` and `EQUALS` kernels re-measured against `StringKernelPolicy`'s measured
    table, which change 135 found stale.
- **A scope recommendation for change 136** (design D5): per operation, the ratio to native and
  the share of profile time in its loops, with the rule that decides whether the operation stays in
  136's scope. The maintainer decides; 136's proposal is updated with the outcome.
- **Kit:** `rebaseline.py` with the profiles `rebaseline-a`, `-b` and `-c` on the change 135 kit;
  `remote.sh` entries; the report's cross-session comparison against change 135's session.

## Non-goals

- Engine changes. A finding that needs one becomes a proposed change.
- Eager and adaptive modes, cold start, memory budgets, LSQB, temporal `large` and typed `large`:
  change 135 measured them, and nothing since targets them. The next full checkpoint follows
  change 136.
- Updating `StringKernelPolicy`: if the re-measurement contradicts its table, a small follow-up is
  proposed.

## Capabilities

### Modified Capabilities

- `benchmark/perf-harness`: every timing cell of a checkpoint session uses the current warm-up and
  measuring windows, and the report flags a ratio from a cell that does not.

## Impact

- `benchmark/harness/remote` (new `rebaseline.py`, `remote.sh`), kit tests.
- One AWS session of about 3-3.5 h on each of the three hosts.
