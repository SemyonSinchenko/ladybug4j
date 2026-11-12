# Proposal

Depends on: 124-4-harden-benchmark-harness-limits-and-typed-data (the per-query limit option the
verification uses); the archived optimizer (native cost model, cardinality estimation, join-order
enumeration).

## Why

The main spec `optimizer/graph-aware` requires the native `v0.22.1` cardinality estimation, cost
model and cost-based join order. Change 124.1 and its follow-up attribution found three queries
where Ladybug4j chooses a different join order than native, on the same estimates. Each costs
memory or time by orders of magnitude.

1. **LSQB q3 fails at the 4 GiB per-query limit; native runs it in 2.4-3.9 s.**
   - Ladybug4j's pipeline 0 builds `#26 HASH_JOIN_BUILD keys=[person1, person3]` over every
     two-hop `knows` path: 72,042,796 rows, about 11 GB by the hash-table layout. Ladybug4j's own
     estimate for that subplan is 18,621,280.
   - Native first joins `person1` and `person3` through their shared country (99,447 city pairs).
     Its largest build is 14,115,338 rows of three IDs, under 1 GB.
2. **LSQB q6 is 74x slower than native** (55.9 s against 0.76 s at 1 worker).
   - Native builds a hash table on `person2←person1` (10,491 rows) and reads `hasInterest` once per
     `person3` (244,722 rows).
   - Ladybug4j plans a linear chain and runs `hasInterest` once per path, 71.6 M times: 110 s of
     124 s CPU.
   - With native's order the remaining gap would be about 8x, which is per-row cost.
3. **Temporal `b02_fan_in_window_ctl` fails at the 4 GiB limit at `medium`.**
   - Ladybug4j and native have the same estimates (10,073,133 and 1,007,313).
   - Native scans `m` with `m.id` and joins only the two 100,000-row property tables.
   - Ladybug4j builds the whole `s→m←o` pattern keyed by `m._ID` (`#13`), then probes it with a
     scan of `m` to fetch `m.id`. That build is 465 MB at `small` and about 10x larger at `medium`.

The native plans, Ladybug4j plans, and profiles are in `.agents-memory/124-1/analysis-b/lsqb/` and
`/tmp/q3n` (scratch). The diverging step in enumeration or costing is not yet identified.
Candidates:
- the hash-join build penalty applied to `getJoinKeysFlatCardinality`;
- the cost of a join that closes a cycle;
- the start-node choice when a node property is projected;
- the retention of hash-join candidates in `JoinOrderEnumerator.java:407-456`.

## What Changes

- **Diagnosis.** For q3, q6 and b02, dump every enumerated subplan with its estimate and cost, in
  Ladybug4j and native, and find the first step where they differ.
- **Fix.** Correct that step so the chosen plans equal native's, within the existing tie rule of
  "Cost-based join order".
- **Golden tests.** Optimizer tests over small in-memory sources and fixed statistics shaped like q3
  (triangle with location), q6 (two-hop with an interest hop) and b02 (fan-in with an endpoint
  property). Each asserts native's join order, captured once with `liblbug` as a compatibility
  expectation.
- **Verification.** q3, q6 and b02 run at their target scales under an explicit 4 GiB per-query limit (the old default, kept as a regression bound), and
  match native results.

## Non-goals

- Spilling (changes 138-141).
- Count-chain rewrites for q1 and q9 (change 124-6).
- The aggregate's per-entry footprint (change 124-7).
- Per-row speed.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `optimizer/graph-aware`: a new requirement that join order matches native on the recorded
  LSQB and temporal shapes.

## Impact

- `planner/.../JoinOrderEnumerator.java`, the cost model and estimator, the `FlattenRules` cost
  inputs as diagnosed, and the optimizer fixtures and manifest.
- No `support-matrix.json` entry changes status.
