# Proposal: Skip predicate-only columns and test nulls by validity

Status: draft stub from the SNB BI gap analysis against DuckPGQ (2026-12-28), widened at the
maintainer's request the same day to every point below; scope to be designed.

## Why

bi12 applies `m.content IS NOT NULL` to all 324K messages (DuckPGQ 18.8 ms on AWS; ours about
360 ms on the laptop). A sweep of single-predicate `count(*)` scans on SNB SF0.1 (laptop, warm,
16 workers, best of 7, working tree after changes 416-420) shows the cost is not specific to
strings, nor to null tests:

| Predicate on `MATCH (m:Post:Comment)` | ms |
|---|---|
| none | 2.5 |
| `m.content = 'abc'` | 3.5 |
| `m.content STARTS WITH 'a'` | 4.7 |
| `m.content = ''` / `m.content <> ''` | 5.9 / 6.0 |
| `m.content IS NULL` (140K pass) | 8.7 |
| `size(m.content) = 0` | 9.6 |
| `m.content IS NOT NULL` (184K pass) | 20.1 |
| `m.locationIP IS NOT NULL` (string, never null) | 21.0 |
| `m.length IS NOT NULL` (INT32) | 4.4 |
| `m.id IS NOT NULL` (INT64 primary key, never null) | 5.6 |
| `m.creationDate IS NOT NULL` (TIMESTAMP) | 9.8 |

| Predicate on `MATCH (p:Person)` (1,639 rows) | ms |
|---|---|
| none | 0.6 |
| `p.birthday IS NOT NULL` | 0.8 |
| `p.firstName IS NOT NULL` | 1.2 |
| `p.email IS NOT NULL` (STRING[]) | 3.1 |
| `size(p.email) = 0` | 3.6 |
| `p.speaks IS NOT NULL` (STRING[]) | 4.0 |

Every predicate above is a scan predicate (`EXPLAIN` lists `predicates=[...]` on
`SCAN_NODE_TABLE`; the list case stays a `FILTER` above the scan). JFR profiles of
`content IS NOT NULL` and `content <> ''` (300 runs each, `ScanNodeTable` samples) attribute the
time to four causes:

1. **A predicate-only column is decoded at survivors.** The scan outputs the predicate column
   (`columns=[-1, 5]`) although nothing above reads it (the projection discards its group), so
   `ChunkedNodeGroup.decodeSlot` → `Column.scanStrings` decodes every passing row after the
   filter: 68% of samples for the null test, 55% for `<> ''`. Every filtered scan of a column the
   query does not return pays this, whatever the predicate.
2. **A null test reads values, not validity.** On dictionary strings it runs through
   `Column.filterByDictionary` (27% of samples), evaluating dictionary entries that can never be
   null; fixed-width and list columns decode their values before the test reads validity. A null
   test needs the null mask only.
3. **No-null statistics only prune, never pass.** `ColumnPredicate.checkNullZoneMap` skips a range
   for `IS NULL` when it has no nulls, and for `IS NOT NULL` when it is all null, but never answers
   "every row passes": `IS NOT NULL` over a range without nulls (`m.id`, `m.locationIP`) still
   reads the column. The symmetric outcome (all pass, read nothing) is missing for both tests.
4. **`size(s) = 0` evaluates a function per row.** It is equivalent to `s = ''` for a string (and
   to an empty-list test for a list), which the dictionary path answers once per entry.

A fifth, unexplained cost: `AbstractMemorySegmentImpl.isAlignedForElement` under
`Column.resolveSegmentRun` takes 33% self time in the null-test profile and 12% in the `<> ''`
profile. The design must explain it (an aligned-layout access on an unaligned segment would be one
cause) before choosing a fix.

## What Changes

- **Predicate-only columns.** A scan does not decode, at survivors, a column only its scan
  predicates read; the column leaves the scan's output (or stays as an unfilled slot) when no
  operator above reads it. Applies to node scans and to extends' relationship scans, every
  predicate kind, every layout.
- **Null tests by validity.** `IS NULL` / `IS NOT NULL` as a scan predicate, as a filter, in the
  interpreter and in fused stages read only the property's validity for every layout (fixed-width,
  string, list, struct, map), never its data, offsets, dictionary or children.
- **Statistics answer null tests both ways.** A range whose null statistics prove no nulls passes
  every row of `IS NOT NULL` and none of `IS NULL` without reading the column; an all-null range
  the reverse. A column the catalog declares non-null (a primary key) drops `IS NOT NULL` at plan
  time and turns `IS NULL` into an empty result.
- **Emptiness rewrites.** `size(s) = 0` and `size(s) <> 0` over a string bind as `s = ''` /
  `s <> ''`; over a list as an empty-list test that reads offsets only. Other comparisons of
  `size(...)` with a constant stay as they are. Null semantics are unchanged (`size(NULL) = 0` is
  NULL, as `NULL = ''` is).
- **Plan cache.** The rewritten constants stay literal under change 425's literal lifting (its
  proposal lists them).
- Explain the alignment-check cost and remove it if it is avoidable.
- Measure: the sweep above, bi12, and every SNB/LSQB/FinBench query whose plan has a scan
  predicate on a non-returned column, against HEAD in the same session.

## Capabilities

### Modified Capabilities
- `storage/provider-contract` ("Scan predicates with late materialization": predicate-only
  columns; null tests by validity; statistics outcomes for null tests)
- `processor/relational-operators` (scan output columns), `codegen/fused-stages` (null tests read validity only)
- `binder/query-binding` (emptiness rewrites)
- `optimizer/rules` (non-null columns drop `IS NOT NULL`)

## Impact

`storage` (`Column`, `ChunkedNodeGroup`, `ColumnPredicate`), `processor` (scan output),
`binder`, `optimizer`, `codegen`. Allocation-budget tests for the changed decode paths.
