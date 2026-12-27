# Proposal: Accept TRAIL and WITH-alias forms in the time-respecting rewrite

Status: draft stub from the FinBench gap analysis after change 378 (2026-12-27); scope to be
designed. Beyond native.

## Why

FinBench tcr1 and tcr2 ask for `TRAIL` paths with strictly increasing `createTime`, written in a
following part: `WITH p, ..., properties(rels(p), 'createTime') AS ts WHERE all(i IN range(1,
size(ts) - 1) WHERE ts[i] < ts[i + 1])`. The time-respecting rewrite recognizes only the form in
the `MATCH` predicate over `length(p)`, and declines `TRAIL` ("TRAIL keeps path enumeration"). A
strict increasing order over one relationship property already rules out a repeated relationship,
so `TRAIL` adds nothing there. A local measurement before change 378 (laptop, SF0.1, tcr1 rewritten
without `WITH p`, 40 + 30 executions, one session) gave 43.8 ms with `TRAIL` (enumerate, then
filter) against 9.9 ms with walk semantics and the rewrite applied (4.4x); all five official
bindings return 0 rows either way, so the gain at SF0.1 is small and grows with wider windows and
scale.

tcr5 and tcr8 also read path nodes or relationship values, which the walk search (which merges
walks) cannot return; they stay out of scope.

## What Changes

- Accept `TRAIL` when the recognized form holds a strict increasing (or decreasing) order over a
  relationship property that no null can pass; keep declining otherwise.
- Recognize the pairwise and window forms in the predicate of the next `WITH` when that `WITH`
  carries the path or an alias of `properties(rels(p), 'x')`, with `size(alias)` for `length(p)`,
  and nothing between the match and that predicate aggregates, deduplicates, orders or limits.
- Needs draft 398, so that the carried path no longer forces path tracking.

## Capabilities

### Modified Capabilities
- `graph/time-respecting-expansion`

## Impact

`planner` (`TimeRespectingRewrite`).
