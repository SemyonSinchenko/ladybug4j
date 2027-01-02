# Proposal: Share plans across texts that plan the same

Status: draft stub from change 425 (2027-01-02), which delivered the plan cache's hit and miss counters and handed the sharing stages here; scope to be designed.

## Why

The plan cache keys by the exact query text, then by parameter signature and session zone (main/client-session "Plan cache by query text"). Texts that differ only in whitespace, comments, keyword case, parameter or variable names, or inlined literals plan alike but miss. A hit costs about 0.2-0.3 ms against 6-18 ms of prepare (FinBench SF0.1, laptop, measurements of change 323). `Database.planCacheStatus()` (change 425) now counts hits and misses by reason, so the gain of each stage is visible.

## The obstacle change 425 found

A planned form is not text-independent, so no stage can share it as it is:

- **Column names.** A result column without an alias is named by its expression's raw name, which the transformer builds from context text (`getText()`), and that includes `SP` tokens and comments (native rule, `Transformer` class Javadoc). `RETURN a.id+1` and `RETURN a.id + 1` have different column names; keyword case (`IS NULL`, `is null`) and literal values change them too.
- **Evaluation errors.** `ExpressionMapper.sourceOf` puts each expression's span (offsets, line, column) and rendered text into the physical plan, and evaluation errors carry them as structured fields (expression/scalar-engine "evaluation error"). A form shared from another text would report the first text's positions and text. The client error carries no span for execution failures today (`ClientErrors`), so only the structured fields and the message would be wrong, but they would be wrong.
- Binder errors are not affected: a text that tokenizes like a cached one binds like it, and failed preparations are never cached.

So every stage below needs a per-text part next to the shared plan: the column names of the text (cheap: they come from its own parse, the aliases and rendered projection items) and the sources of the physical plan's expressions, either re-mapped per text (map and code-generation preparation again, saving bind, statistics, plan and optimize) or translated on the failure path by token index. Which one is cheaper depends on the prepare phase split (`PreparePhaseEvent`), which should be measured first.

## What Changes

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

## Measurements to take

- Hit rate and prepare time over the corpus (SNB Interactive and BI, FinBench, LSQB, custom) run
  three ways: with parameters, with literals inlined per binding (as `plans.py` does), and with
  reformatted texts; before and after each stage.
- Every plan from a shared entry equals the plan its own text would get (stages 1-3, 6), or
  differs only where stage 5 allows; rows equal in every case (differential test over the corpus
  and seeded texts).

## Capabilities

### Modified Capabilities
- `main/client-session`: "Plan cache by query text" (normalized key, lifted literals)
- `binder/query-binding`: value-sensitive literal positions, hidden parameters
- `expression/scalar-engine`: evaluation error sources of a shared plan

## Impact

`parser` (token stream key), `binder` (literal lifting, canonical names), `main` (`PlanCache`, `Connection`, `PreparedStatement` column names and sources), `processor` (`ExpressionMapper` sources), `optimizer` (marking value-reading rules). Related: change 402 (warm planner time), draft 406 (cold start).
