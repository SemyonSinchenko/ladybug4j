# Proposal: Drop constant keys and hash IN lists

Status: draft stub from the SNB BI gap analysis against DuckPGQ (2026-12-28); scope to be designed.

## Why

bi4 (SNB SF0.1, laptop about 670 ms; DuckPGQ 22.4 ms on AWS, where ladybug4j failed at commit
7ec36e8 and runs now) collects the top 100 forum IDs into `topForums` with a keyless aggregate,
so the list is one constant value for the rest of the query. The plan still:

- deduplicates `WITH DISTINCT topForums, person` keyed by the list and the person;
- keys the correlated `LEFT` join by `[topForums, person._ID]`, hashing the 100-element list per
  row (256,804 probe rows, the most expensive pipeline);
- filters `topForum1.id IN topForums` on those rows by a linear scan of the list.

DuckPGQ's SQL joins the 100 forums as a relation and counts thread messages once.

## What Changes

- A value from a keyless aggregate (one row) is constant: drop it from aggregate, distinct and
  join keys where other keys remain, carrying it as a payload (extends change 418's dependency
  rule; native keeps a global collect as a key because an empty key set crashed).
- `x IN <list>` over a list that is constant for the query (a keyless collect, a parameter, a
  long literal) probes a hash set built once, instead of a per-row scan; or rewrite it as a
  semi-join against the unwound list.
- Measure bi4, ic12, ic5 and every corpus query whose plan changes.

## Capabilities

### Modified Capabilities
- `optimizer/rules`, `processor/expression` (constant-list membership)

## Impact

`optimizer`, `function` / `processor` (membership kernel). Related: draft 424.
