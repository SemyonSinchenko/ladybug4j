# Proposal

Depends on: 134-analyze-generated-stage-gains and every change of the batch from 125 on
(the round measures the fixes of the change 124.15 findings); the generated hash, aggregate and
top-k stages follow this round (maintainer, 2026-11-16); 125-harden-checkpoint-kit (the kit); 124-15-run-third-performance-checkpoint
(the comparison baseline and its lessons).

## Why

One full round must show what the fixes of the change 124.15 findings (125 to 136 in the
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
- **Absorbed checks (maintainer, 2026-11-16):** the measurement questions of four former drafts
  are answered in this round, and their implementation scope becomes a new change only where the
  round shows a win (design D4):
  - former 146 (scan-predicate gate): interpreted, eager and adaptive per query, cold and warm, at
    1 and 4 workers, on the LDBC regression set and the change 103 class A queries that run; the
    per-operator attribution and the Amdahl ceiling outside expression regions; the change 104
    kill criteria; the default-mode rule of change 107 D9; the continue, re-aim or narrow decision;
  - former 148 (SIMD kernels): every Vector API kernel and SIMD block against a plain scalar loop
    under C2, by JMH at the smoke preset over the observable batch facts, and end to end;
  - former 149 (encoding facts): how many string rows could take the ASCII paths, and the share of
    decode time in the integer, date and timestamp codecs that encoded-domain comparisons could
    skip;
  - former 150 (dictionary predicates): the string-predicate share per workload and the
    dictionary repetition of every filtered string column.

## Non-goals

- Engine changes; SF3 and SF10 unless the maintainer adds them.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `benchmark/perf-harness`: decision families compared within one session.

## Impact

- `benchmark/harness/remote` (profiles), no engine code.
