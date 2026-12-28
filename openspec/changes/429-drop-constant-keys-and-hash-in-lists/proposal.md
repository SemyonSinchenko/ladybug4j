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

## Findings (2026-12-28, SNB SF0.1, laptop, warm, 16 threads, one session)

The key hashing is not the main cost. The costliest pipelines carry the 100-element list as a
payload: the person-to-message build (256,804 rows, about 1.3 s summed over workers) stores the
list per row, and the probe that brings it to the reply rows copies it per row again (about 2.6 s
summed). The `LIST_CONTAINS` filter costs about 0.35 s summed, and hashing the list in the
correlated `LEFT` join about 0.35 s summed (build and probe).

Upper bound, measured: the same query with the list passed as a parameter (`UNWIND $tf ...
WITH DISTINCT person ... WHERE topForum1.id IN $tf`, identical rows) runs in 105 ms against
1,094 ms for the original in the same session; the prefix that computes the list alone runs in
89 ms. With a constant, `topForum1.id IN $tf` becomes a scan predicate and nothing carries the
list.

So the first bullet of What Changes (dropping constant keys) removes only the hashing share,
about a tenth. The mechanism worth building hoists a one-row prefix into run-time constants:

- A `WITH` whose items are all aggregates without grouping keys (no `WHERE`, `ORDER BY`, `SKIP`
  or `LIMIT`, so it yields exactly one row) splits the query: the prefix runs first, and the rest
  binds its outputs as synthetic parameters, so planner rules, scan predicates and the plan cache
  treat them as parameters. Candidates first limited to never-null results (`COLLECT`, `COUNT`)
  of parameter-representable types; the rest must start with a reading clause.
- Where the split happens is the open design question: at the connection, as two executions of
  one statement (simplest; one admission or two, profile and `EXPLAIN` show two plans), or as a
  plan operator whose pipeline fills a constant slot before the dependent pipelines start (one
  execution, but every reader of parameter values must then read them only after that pipeline
  ends, and value-dependent planning cannot see the value).
- Not started; the maintainer chooses the route.

## Capabilities

### Modified Capabilities
- `optimizer/rules`, `processor/expression` (constant-list membership)

## Impact

`optimizer`, `function` / `processor` (membership kernel). Related: draft 424.
