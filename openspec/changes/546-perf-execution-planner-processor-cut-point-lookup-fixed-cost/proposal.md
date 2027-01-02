# Proposal: cut the fixed cost of point-lookup queries

Status: draft stub, from the benchmark analysis of 2027-01-02 (ladybug4j 53a9826); not implemented; unplaced.

## Why

The goal is to be reasonably good on point lookups. In the benchmark run (`aws-all10-main`,
FinBench SF1, 18 queries) ladybug4j already beats native and DuckDB (geomean 0.57x of Neo4j against
0.43x and 0.39x) but trails Neo4j (1.75x slower) and relate (4.4x slower): tcr1 10.5 ms against
relate 0.6, tcr10 6.5 against 0.2, tcr4 3.4 against 0.1, tcr9 3.0 against 0.2. The SNB interactive
short reads sit in the same band. On the laptop, fully warm (more than 600
executions each), ic8 takes 5.7 ms and is7 3.5 ms against 0.1–0.2 ms in neug and relate:

- is7 runs eight pipelines for 20 result rows, at about 0.2–0.5 ms fixed cost per pipeline;
- ic8 plans hash joins with masked node scans for about 1K rows, where index-nested extends from the
  bound primary key would touch only those rows.

Drafts 461/462 (fetch properties by ID, late by measured cost) and 528 (adaptive cost per execution)
own parts of this; none owns the pipeline count or the per-pipeline fixed cost.

## What Changes (candidate)

1. Break down is7's and ic8's warm time: planning and plan-cache lookup, pipeline setup, scheduling
   hand-offs, per-pipeline governor and scope registration, result export.
2. For plans whose source is a primary-key lookup and whose estimates stay small, prefer extend and
   property-fetch chains over hash joins with builds, and fuse pipelines that exist only to feed a
   small build.
3. Run single-morsel pipelines inline on the calling thread.
4. Measure tcr1–tcr12 and is1–is7 at SF1 warm against a noise cell; keep the analytic gates neutral.

## Capabilities

### Modified Capabilities
- `planner` cost model for small bound sources; `processor/pipeline-runtime`

## Impact

`planner`, `processor`, `main`; FinBench and SNB interactive short reads.
