# Proposal: Normalize texts and lift literals for the plan cache

Status: draft stub from the maintainer's plan-cache request (2026-12-28); scope to be designed.

## Why

The plan cache (change 323, requirement main/client-session "Plan cache by query text") keys by
the exact query text, then by parameter signature and session zone. `x > 10`, `x > $a` and
`x > $b` are three texts and three plans although they plan the same, and so are texts that differ
only in whitespace, comments, keyword case, variable names or `RETURN` aliases. Clients that inline
literals (the TUI, Bolt drivers used without parameters, generated queries, the benchmark's
literal-inlined runs) miss on every new value. A hit costs about 0.2-0.3 ms against 6-18 ms of
prepare (FinBench SF0.1, laptop, measurements.md row of change 323).

## What Changes

Key the cache by a normalized statement instead of the raw text, in stages that each count their
hits:

1. **Text normalization.** Key by the token stream (no whitespace or comments, keywords in one
   case), so formatting never misses.
2. **Parameter names.** Rename parameters positionally (`$a`, `$b` become `$1` in order of first
   use) and map the supplied names onto the positions at execution.
3. **Variable and alias names.** Alpha-rename query variables to canonical names in the key; keep
   the result column names (aliases, rendered expressions) and error spans per text, bound to the
   shared plan as a small per-text column map.
4. **Literal lifting (auto-parameterization).** Replace a literal by a hidden parameter of its type
   when the plan does not depend on its value, so `x > 10` and `x > $a` (INT64) share one plan.
   Literals the plan reads stay in the key, as values: `SKIP`/`LIMIT` counts (already
   value-dependent), recursive bounds, constant divisors and short `IN` lists (change 420),
   literals folded by `BoolFoldingOptimizer` or constant folding, regex patterns and other
   compile-time arguments, label and property names, list lengths that pick a kernel, primary-key
   equalities that choose an index scan, and constants a rewrite matches (the `0` of `size(s) = 0`
   and the empty string it becomes, change 426). The binder marks every value-sensitive position; the rule
   is "lift only what no pass reads".
5. **Selectivity-sensitive literals.** Range and equality estimates read literal values; a lifted
   literal would plan with the parameter estimate instead. Either keep such literals in the key
   (fewer hits, same plans) or key them by an estimate bucket (for example the decade of the
   estimated selectivity), so values with the same plan share it. Decide by measuring plan changes
   on the corpus with lifted values against literal values.
6. **Signature widening.** Where binding coerces a parameter (an `INT32` value used as `INT64`),
   key by the bound type rather than the supplied one.
7. **Hit counters.** Count hits, misses and miss reasons (new text, new signature, statistics
   changed, value-dependent) in the profile and the client session, so the hit rate is visible.

## Measurements to take

- Hit rate and prepare time over the corpus (SNB Interactive and BI, FinBench, LSQB, custom) run
  three ways: with parameters, with literals inlined per binding (as `plans.py` does), and with
  reformatted texts; before and after each stage.
- Every plan from a shared entry equals the plan its own text would get (stages 1-3, 6), or
  differs only where stage 5 allows; rows equal in every case (differential test over the corpus
  and seeded texts).

## Capabilities

### Modified Capabilities
- `main/client-session`: "Plan cache by query text" (normalized key, lifted literals, counters)
- `binder/query-binding`: value-sensitive literal positions, hidden parameters
- `main/observability`: cache hit and miss counters

## Impact

`parser` (token stream key), `binder` (literal lifting, canonical names), `main` (`PlanCache`,
`Connection`, `PreparedStatement` column map), `optimizer` (marking value-reading rules).
Related: change 402 (warm planner time), draft 406 (cold start).
