# Proposal

Depends on: the archived changes through 124.15. Until 2026-11-15 this draft was 133 and
depended on `151-select-kernel-flavors-per-batch` (then 132), and its encoded-value predicates
on the per-chunk codec facts of `149-publish-encoding-facts` (then 130); both now come after it.

**Scope (maintainer, 2026-11-15).** This change keeps filter predicates evaluated inside the scan
with late materialization of the other columns, cheap predicates before expensive ones, and
zone-map skipping, none of which needs the two later changes. The comparisons on encoded values
moved to `149-publish-encoding-facts`, which publishes the per-chunk codec facts they need.

**Evidence from change 124.15** (its design, "Session report"): LDBC q20 (`c.content CONTAINS
... AND c.length > 1000`) takes 225 ms at SF1 against native's 3.4 ms; native's scan evaluates
both predicates and emits 4 rows, while Ladybug4j decodes every comment's text and runs
`CONTAINS` before the cheap `length` test. q29 scans the whole Post table under a semi-mask with
`CONTAINS(browserUsed)` outside the scan. Copying string columns row by row
(`Column::scanStrings` -> `copyRun`, with a per-row validity check) is about 13 % of CPU samples
in the night's profiles of the ten worst queries.

## Why

Filters applied after full decode waste decode work on rows that fail. Lowering filters into scan and decode (late materialization) is a candidate win, to be justified by measurement like every codegen extension. Temporal predicates are the main target: timestamps are stored with frame-of-reference and bit-packing codecs, and a range predicate on them can be tested on the still-encoded values.

## What Changes

- Filter predicates over scanned columns are pushed into the scan. The predicate
  column decodes first, and the other projected columns decode only for surviving
  rows.
- Zone-map or statistics skipping, where native metadata provides min/max.
- **Cheap predicates first:** within a scan, predicates run in increasing estimated cost per row
  (fixed-width comparisons before string functions), so expensive ones see only survivors.
- Comparisons on still-encoded values are not part of this change (moved to change 149).
- Applies to node scans and to relationship property columns that extend reads,
  for change 152.
- The operator boundary stays visible in `EXPLAIN`. Generated code fuses only within
  the scan's straight-line block, and CSR extend still ends a block.
- Kept only with a decision record from the change 27 harness on the change 47
  dataset and the change 103 class A queries. Otherwise the change is closed with the negative result recorded.

## Non-goals

Cross-operator fusion beyond scan+filter.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `storage/native-node-scan`, `codegen/query-specific-simd`.

## Impact

`storage`, `processor`, `codegen`.
