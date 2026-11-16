# Proposal

Depends on: 135-generate-hash-and-aggregate-stages and every change of the batch from 125 on
(the round measures the fixes of the change 124.15 findings); 125-harden-checkpoint-kit (the kit); 124-15-run-third-performance-checkpoint
(the comparison baseline and its lessons).

## Why

One full round must show what the fixes of the change 124.15 findings (125 to 135 in the
order table) did together, and must fill what change
124.15 left unmeasured or could not compare:

- **Cells never run in 124.15:** memory budgets at typed `large` (`memory-large`), the
  micro-benchmarks (`micro-jmh`), the typed `large` repeat, the per-query recordings on instance B
  (`recordings-b`), and idle-state sensitivity on per-row work for Ladybug4j (`idle-b`'s shallow
  interpreted cell was cut).
- **SF1 at one worker after 124.11 (124.15 H2):** about 12 % slower over 124.12 and 124.13 by
  the best of two forks, size uncertain because of the fork spread; the round runs the tree after
  124.11 against HEAD at SF1 one worker with three forks each, so the loss is attributed or
  dismissed.
- **Host drift:** instance A's native times moved 9-18 % from 124.10, so every A comparison with
  124.10 was noisy; only the same-session tree ladder held.

## What Changes

- **Profiles `checkpoint4-a`, `checkpoint4-b` and `checkpoint4-c`** on three instances, each
  session within 12 hours: the 124.15 profiles with B's phases split over B and C (design D1),
  the cells above added, and the 125 kit (process-group steps, datasets per profile, equal
  windows).
- **Same-session baselines:** every family the decision needs runs the 124.15 tree (the archived
  124.15 working tree, packed) and HEAD interleaved in the same session, so its ratio does not
  depend on another session's host; the cross-session comparison stays as context.
- **Session report and decision** in design.md, as changes 124.10 and 124.15 do.

## Non-goals

- Engine changes; SF3 and SF10 unless the maintainer adds them.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `benchmark/perf-harness`: decision families compared within one session.

## Impact

- `benchmark/harness/remote` (profiles), no engine code.
