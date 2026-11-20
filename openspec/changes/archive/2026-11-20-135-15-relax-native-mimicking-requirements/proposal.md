# Proposal

Depends on: 135-14-reduce-integer-min-max-over-contiguous-batches (its predecessor in the order).
Added by the maintainer on 2026-11-20, after a review of the project's direction.

## Why

The early main specs fixed "do what native `v0.22.1` does" for internals as well as for results.
That was right while native was the only oracle. Ladybug4j now has its own execution model:
- a row reference evaluator as the semantic oracle;
- build-time and fused generated kernels;
- scans and extends that own their predicates, ordered by selectivity;
- its own count rewrites and join-order fixes.

Several requirements now block that model. They copy native behaviour that users cannot observe,
or they copy native defects:
- **Evaluation without short-circuit and native first-error order.** `AND`/`OR` evaluate both
  operands over every row, so `false AND <failing>` must fail. Every predicate that may raise is
  kept out of scans and extends (`PhysicalMapper.errorFree`), which excludes integer and `DECIMAL`
  arithmetic and every `CASE`, the anti-money-laundering scoring case.
- **A native bug copied, then refused.** Upstream accepted issue LadybugDB/ladybug#1549 as two bugs
  and fixed both after the tag:
  - PR #1558 evaluates `CASE` branches only on the rows that take them. Ladybug4j already does
    this.
  - PR #1554 makes `CASE x WHEN NULL` match nothing. Ladybug4j still rejects that query.
- **Native internals pinned as contracts:**
  - optimizer pass order;
  - cardinality estimates equal to native's;
  - join-order transitions offered "only" as native offers them;
  - the plan shape of recursive extend;
  - physical operators mapped one to one;
  - unique-name ID counters;
  - native hash values in execution hash tables;
  - native selectivity constants for Ladybug4j-only predicate stages;
  - relationship statistics forbidden in planning because native has none.
- **Stale decisions written as permanent requirements:**
  - an "8 times native" extend bound;
  - a page-access study to repeat on every rework;
  - a test-tier inventory that no committed file satisfies;
  - per-change "apart from change N" diff scenarios in the contract-surface spec;
  - a noise rule that later gates replaced;
  - a stage-02 codegen boundary that excludes borrowed kernels;
  - an ownership taxonomy without the statement-retained lifetime of change 135.9;
  - an engine-option list without `adaptive`.

## What Changes

The parity contract is restated: rows, values, nulls, types and column names of queries native
answers, plus the native storage format (unchanged and strict). Native internals become documented
defaults and oracles, not ceilings. Native defects are not copied; each divergence is recorded with
the corpus intent `beyond-native`.

- **Evaluation and errors (design D2):**
  - every backend evaluates the planned expression with `AND`/`OR` short-circuit and `CASE`
    branches only on their rows;
  - fallible operations run only at rows whose result depends on them;
  - all backends report the same error, and which of several failing rows is reported is not a
    native contract;
  - native message text stays;
  - only error-free conjuncts move: the planner may reorder them by estimate and push them anywhere;
    a conjunct that may raise stays behind the conjuncts written before it, and may then be owned by
    scans and extends and fused into their kernels. Native is inconsistent here and not an oracle:
    `WHERE t.x <> 0 AND 10 / t.x > 1` works, `WHERE t.x = 0 OR 10 / t.x > 1` fails (upstream issue
    LadybugDB/ladybug#1660);
  - the rules constrain only which errors are raised, not where a backend computes: a fallible
    operation may run speculatively at unneeded rows when a failure there is discarded, so fused
    stages can stay dense.
- **Native defects:**
  - a null `WHEN` in a simple `CASE` matches nothing;
  - floating `MIN`/`MAX` use the order-by total order and no longer depend on input order;
  - a cheaper plan for an already kept join-order key replaces it after the 16-key cap.
- **Internals relaxed to defaults:**
  - optimizer pass order;
  - estimates and cost formulas, including relationship statistics;
  - join-order transitions (native transitions stay the default, and the recorded native plans stay
    as "no worse than native" guards);
  - recursive extend plan shape;
  - physical operator mapping;
  - filter pushdown through deterministic projections;
  - unique names (deterministic and structural, with no native ID order);
  - hash functions outside native index probes;
  - scan predicate estimates;
  - node scans owning error-free predicates;
  - loop flavours chosen once per batch from exact batch facts, including selection counts.
- **Stale decisions removed or rewritten:**
  - the extend bound, the page-access study rule, the test-tier inventory and the per-change
    contract diff scenarios are removed;
  - the noise rule, the codegen boundary, the ownership classes and the engine-option list are
    rewritten.

## Non-goals

- Owned raising predicates in extends with generated kernels: change 135.16.
- Changing the default execution mode: the change 151 gate.
- Native storage format, memory ownership, Arrow C Data Interface, placeholder and read-only rules:
  unchanged.
- The borderline items of design D4: not changed here.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `expression/scalar-engine`
- `codegen/query-specific-simd`
- `codegen/kernel-emitter`
- `processor/hash-table`
- `processor/hash-aggregate`
- `processor/pipeline-runtime`
- `binder/query-binding`
- `optimizer/graph-aware`
- `planner/logical-query`
- `planner/optimizable-plan`
- `storage/native-node-scan`
- `storage/page-access`
- `architecture/ladybug-contracts`
- `project/baseline`
- `common/contract-surface`
- `benchmark/perf-harness`
- `python/embedding`
- `main/client-session`

## Impact

- **Code:**
  - `expression` (row reference, `AND`/`OR`, deferred errors);
  - `codegen` (fused `AND`/`OR` and the error protocol);
  - `binder` (null `WHEN`);
  - `processor` (`MIN`/`MAX` NaN order, `PhysicalMapper.errorFree` replaced by the D2 rule for
    scans);
  - `planner` (key retention);
  - `common/support` (`StateOwnership`).
- **Tests:** the ones that pin native internals are rewritten to the new requirements. The
  corpus marks the changed native outcomes `beyond-native`.
