# Proposal: Recover LDBC q22 and q27 under adaptive scan predicates

Status: draft stub, from the gate of 411-17 (2026-12-30). Not attributed; not implemented; unplaced.

## Why

The 411-17 gate (g417, AWS c7i host C, cpuidle C1E/C6 disabled, LDBC SF1, adaptive, 1 worker, two
rounds) compared with the 411-32 head cells of the previous gate (g432, host A) gave a geomean of
1.072 over 30 queries, driven by two sub-millisecond queries, both stable in every round:

| query | g432 head (ms, 4 rounds) | g417 head (ms, 2 rounds) | ratio |
|---|---|---|---|
| q22 | 0.16-0.17 | 0.32-0.33 | 1.95 |
| q27 | 0.31-0.33 | 0.77-0.78 | 2.40 |

Both are three-part patterns whose only filters are string equalities on small tables
(`o.name = "Linxair"`; `l.name = "Toronto" AND t.name = "Winston_Churchill"`) followed by
`COUNT(DISTINCT c.ID) > 0`. 411-17 moved those scan predicates in adaptive mode from compile-at-prepare
to the region trigger, the cold claim and the measured path choice. A local A/B on the maintainer's
laptop (LDBC SNB SF1, 1 worker, the 411-32 jar from `git archive HEAD` against the 411-17 jar) showed
no gap (both 0.23-0.32 ms), and the design's same-host base rerun was not taken, so the cause, and
whether it is the host, is open. The maintainer accepted 411-17 with this follow-up.

## What Changes (candidate)

1. On one AWS host, rerun the 411-32 tree and the current tree on q22, q27 and q04 (1 worker, kit
   floor windows) to confirm the gap on one host.
2. If it holds: attribute with the query profile (predicate path per morsel, compile and publication
   time, timing overhead of unpublished bindings) and JFR; candidates are per-execution costs of an
   unpublished adaptive predicate on one-morsel scans (timing every batch, demand accounting) and a
   trigger that never fires on small tables.
3. A narrowed fix with a focused gate on those queries plus the LDBC/LSQB regression cells.

## Scope

Adaptive scan predicates only (`AdaptiveScanPredicate`, `ScanPredicateFilter`, `MeasuredStageTap`).
