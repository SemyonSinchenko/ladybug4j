# Proposal: Run many-source recursive extends in parallel

Status: draft stub, from the review of the published benchmark run `aws-all8-main` (2026-12-29).
Needs investigation and AWS measurement; not implemented; unplaced.

## Why

A recursive extension that starts from every node runs its sources one at a time and dispatches a
level to the workers only when it is large. On temporal-medium (10 M transfers, laptop, 12 workers)
`custom/temporal` c01_ctl (`(a:Account)-[:Transfer*2..2 ...]->(b)`) shows
`recursive_source_runs=1000000`, `levels_inline=1333567`, `levels_dispatched=265`, and the pipeline
takes 4,714 ms of wall time for 1,306 ms of CPU: the workers are mostly idle. The decision of change
044 left "C14 parallel multi-source search" unbuilt and re-opens it "for many sources or deep
bounds"; this is that case. Draft 439 removes the recursion for short walk-only paths, but every
recursive extension that keeps its path (`length(p)`, `rels(p)`, the time-respecting twins c01-c08,
trails, deep bounds) still runs its sources serially.

## What Changes (candidate)

Partition the sources of a recursive extension over the workers by node morsel, each worker running
its own sources with its own frontier state (worker-local, bounded under the memory governor), and
merge outputs as any parallel source does. Level dispatch stays for single large sources. The
attribution first: how much of the wall time is the serial source loop, and what each source run
costs in fixed setup (state reset, frontier allocation) against its edges (draft 395 reuses runtimes
and builds degrees lazily; the two may meet).

## Gate

AWS temporal-sf1 and sf10 (every `custom/temporal` query, twins included), LDBC ic/bi with
variable-length paths, 1 and 8 workers: no cell worse beyond noise.

## Capabilities

processor recursive extension (runtime scheduling); decided in the design.
