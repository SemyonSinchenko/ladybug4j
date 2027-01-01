# Proposal: Plan filters after a pass-through WITH in the match before it

Status: draft stub, from the phrasing probe of draft 500 (2026-12-31). Not implemented; unplaced.

## Why

`MATCH … WITH * WHERE c` returns what `MATCH … WHERE c` returns, but the `WITH` starts a new query
part, so the match is join-ordered without `c` and filtered afterwards. Scratch probe (laptop,
one process, interpreted, default rules): LSQB q9 at SF1 39 ms → 4.3 s (110x); at LDBC SF0.1
q27 115x, q10 90x, q26 80x; 42 of 44 applicable corpus queries change plan. The same happens with
a `WITH` that lists every variable, and with any `WITH` that only passes variables through.

## What Changes (candidate)

When a `WITH` projects variables only (no aggregation, `DISTINCT`, `ORDER BY`, `SKIP`, `LIMIT`,
no new expressions the predicate reads, or only renames), move the conjuncts of its `WHERE` into
the preceding match's predicate before join ordering, so the match plans as if they had been
written there. Optional matches keep the current semantics (the filter cannot move into an
`OPTIONAL MATCH`). Decide whether this belongs in the binder (normalizing the bound statement)
or the planner; check what native `v0.22.1` does (a native limit is not a reason to keep it).

## Evidence to collect

Plans and rows of the 44 corpus variants; the phrasing workload of 500 at 1 and 8 workers.
