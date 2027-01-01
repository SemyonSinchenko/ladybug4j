# Proposal: Evaluate string projections and group keys on dictionaries

Status: draft stub, from the review of [SML] §5.2 (2026-12-29). Audit first; not implemented.

Source: [SML] Boehm et al., "On Optimizing Operator Fusion Plans for Large-Scale Machine Learning in
SystemML", PVLDB 11(12), 2018: generated operators over compressed matrices compute once per
distinct value of a column's dictionary and weight by counts (`sum(X^2)` over the dictionary, 7.3-7.4x
compression). Fused operators then match hand-written compressed operators.

## What Ladybug4j has

String scan predicates already evaluate once per dictionary entry, declined from segment metadata
(history/decisions.md: "String scan predicates evaluate once per dictionary entry", and the entries
on dictionary gather windows and in-place evaluation). Projections and group keys over the same
columns still decode and copy every row's string, then evaluate per row.

## What Changes (candidate)

- **Projections.** A deterministic string function of one dictionary-encoded column (`lower`,
  `upper`, `substring`, `trim`, `size`, casts, `CASE` over the column) evaluated once per
  referenced dictionary entry and gathered by code, under the same window rules as predicates. Errors
  are kept per entry and raised only for rows that reference the entry, as the predicate path does.
- **Group keys.** A hash aggregate keyed by a dictionary-encoded string groups by (segment,
  code) within a segment and resolves the string once per group, when the segment's dictionary is
  shared by enough rows (the same `at most half as many entries as rows` test).
- **Count by key.** `count(*)` grouped by such a column counts codes, without decoding.

## Audit first

List the queries in the custom strings, types, temporal, SNB and FinBench suites that project, group
or sort by a dictionary-encoded string column, with that operator's share of the time. The SF0.1
strings `s3` slowdown in the maintainer's run of 2026-12-29 (41 to 58 ms, not seen at SF1) is a
candidate to check, not evidence. Close the change if no query gains beyond noise.

## Gate

The audited queries at SF0.1 and SF1: at most 0.95 on the affected ones, no query above 1.03,
identical results and error outcomes; allocation-budget tests for the gather paths.

## Capabilities

### Modified Capabilities
- `storage/provider-contract` (dictionary evaluation), `processor` (aggregate keys)

## Impact

Storage column scan, `DictionaryVerdicts`, expression evaluation over dictionary vectors, hash
aggregate key path.
