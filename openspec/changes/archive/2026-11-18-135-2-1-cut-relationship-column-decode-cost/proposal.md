# Proposal

Depends on: 135-2-add-extend-step-kernels (owned extend predicates, survivor compaction; its
design D2 holds the attribution this change starts from); 135-1-batch-extend-over-bound-nodes (the
decoded window). Added by the maintainer on 2026-11-18 from change 135.2's question D4.4.

## Why

After changes 135.1 and 135.2, decoding relationship property columns is the largest gap left on
edge-predicate queries. On temporal medium `a01` (a 1 % time window and an amount threshold, one
worker, AWS) the stage decode of the predicate columns is about 55 % of 527 ms, about 290 ms, while
native's `SCAN_REL_TABLE` emits all 10,036,794 edges with their properties in 46 ms (its
`PROFILE`, change 135 session): our decode of the same columns is about six times native's scan.
Change 135.2's profiles (design D2) split the decode:

| Part | `a01` | `a02` | `d1024-filter-10` |
|---|---|---|---|
| `Column.decodeRun` / `Segment.decodeValues` (codec unpack, per-run setup) | 29.4 % / 49.8 % incl. | - | 41.4 % incl. |
| validity writes for columns without nulls (`Column.writeValidity`) | 13.8 % | 10.5 % | 7.4 % |
| FFM bounds and session checks, VarHandle plumbing | 17.1 % | 17.4 % | 27.2 % |
| page pins (`PagePins.pin`, `lookup`) | 10.8 % | 9.1 % | 6.6 % |

The CSR lists of a window are contiguous row runs, yet `Column.scan(rows, count, vector)` treats
them as a row list: per run it resolves the segment, opens the codec and writes validity row by
row. Change 135.1 design D4 step 5 ("native span refill") left this open.

## What Changes

- **Attribution first:** per-run and per-value costs of `Column.scan` over CSR windows for INT64,
  DOUBLE, DECIMAL, TIMESTAMP and STRING relationship properties, with and without nulls; native's
  decode of the same columns (its `perf record` of change 135's session) for comparison; the
  ranked causes and the chosen steps recorded in `design.md` before any code.
- **Candidate steps**, each measured and revertible:
  - validity: a column chunk without nulls writes its window's validity with one fill, not per
    row, and a column whose statistics prove no nulls skips the validity buffer reads;
  - runs: one segment resolution and one codec setup per contiguous run of rows, and a bulk unpack
    of whole runs (the CSR window's runs, not per row);
  - checks: bounds and lease checks once per run, then raw loops (AGENTS.md "Validate once per
    batch, then loop raw");
  - pins: one pin lookup per page run of a window.
- **Evidence:** instructions and time per decoded value for Ladybug4j and native on the edge
  columns, before and after; allocation-budget tests for the touched hot paths; differential tests
  of every decode path against the current one (nulls, sliced pages, runs crossing segments and
  node groups, codecs at the tag).
- **Measurement:** temporal medium a01-a03 and a06, the fan-out filter cells, typed `extend`, LDBC
  SF0.1 and SF1 as controls, on AWS in one session against the tree before it, recorded in
  `design.md`. Each step is kept only with a measured win.

## Non-goals

Zone maps or page skipping on relationship columns (native skips none here); window-bounded decode
over time-ordered adjacency (change 149); node-column decode beyond what shares the same code.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `storage/native-csr-scan`: decode of projected relationship property columns over a window.
- `storage/native-node-scan`: column decode shared with node scans (`Column.scan`), where a step
  changes it.
- `storage/page-access`: page pins per window, if the pin step is chosen.

## Impact

`storage`, `common` (validity helpers), `benchmark` (per-value instruction counts).
