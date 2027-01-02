# Proposal: spread fan-out from tiny sources across workers

Status: draft stub, from the benchmark analysis of 2027-01-02 (ladybug4j 53a9826); not implemented; unplaced.

## Why

Profiles of the benchmark-schema SNB queries (laptop, SF0.1, `--profile`, warm) show pipelines
whose source holds one or a few rows and whose operators then expand it by two to four orders of
magnitude, all on one worker:

- bi4 p3: `TABLE_FUNCTION_CALL`(1) > `UNWIND`(100) > probe(18,383) > aggregate, one worker;
- ic6 p6: a one-row `CROSS_PRODUCT` source expanding to 8K rows;
- ic7 p2: a primary-key scan of 1 row expanding to 2K;
- ic8 p0: primary key 1 → 1,918 → 1,072 rows, 2.6–4.6 ms on one worker;
- ic12 p4, ic3 p13, bi13 p1/p14 and ic10 p14 run with one worker despite expanding operators.

The worker rule ("Source-owned morsels and worker count" in
`openspec/specs/processor/pipeline-runtime/spec.md`) gives `min(threads, ceil(work / W))` workers,
with W/128 after an expanding operator, but a source of one row has one morsel and cannot split, so
the pipeline stays on one worker whatever it produces. At SF1 these pipelines dominate bi4
(650 ms against DuckDB's 41 ms; draft 492 owns its estimates) and weigh on ic6/ic12 (drafts 423,
455).

## What Changes (candidate)

1. Let a pipeline re-split after its first expanding operator: publish the expanded chunks (or
   ranges of CSR lists) as morsels of a second source, or split at the expansion's list boundaries,
   choosing from exact batch facts.
2. Keep the one-worker path when the expanded count stays small (a threshold measured, not assumed).
3. Measure bi4, ic6, ic7, ic8, ic12 at SF1 with 16 workers against a noise cell; allocation-budget
   test for the split path.

## Capabilities

### Modified Capabilities
- `processor/pipeline-runtime` (source-owned morsels and worker count)

## Impact

`processor` scheduling; short SNB interactive queries and BI queries that start from one row.
