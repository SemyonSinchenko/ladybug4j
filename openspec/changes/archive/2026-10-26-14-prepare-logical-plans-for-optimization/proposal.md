# Proposal

## Why

Stage 13 delivered native-shaped logical plans, but their representation fights the native optimizer that stage 17 must mirror:

- Every `LogicalOperator` record recomputes its schema in its constructor and throws when an unflattened group is consumed (`LogicalOperator.java`, `OperatorSchemas.java`). Native `Optimizer::optimize` first strips every `Flatten`, runs its rewrite passes on that flatten-free plan, and later re-inserts flattens with `FactorizationRewriter`. The intermediate native plan therefore cannot be constructed in Java.
- No operator carries an estimated cardinality or cost. `CanonicalRetention` keeps alternatives in canonical order and compares whole trees structurally, so a cost-based choice has nowhere to live and nothing cheap to key on.
- `JoinOrderEnumerator` returns only the match-pattern part of a plan. The projection body (aggregate, distinct, order, limit) is attached by the private `Planner.planProjectionBody`, so an optimizer cannot assemble a complete plan from a chosen alternative.
- Native fields and operators that the optimizer and physical mapper need are missing: hash-join SIP information, `OrderBy` skip/limit for top-k, chosen primary-key/index lookup, pushed scan predicates, and `SemiMasker`.
- The optimizer acceptance criterion ("measured work counters") cannot be checked when the optimizer lands, because physical execution arrives only in stage 19.

Fixing these before the optimizer is cheaper than rewriting the optimizer around them.

## What Changes

- **Validation at checkpoints, not in every constructor.** Separate schema derivation from flatness enforcement. Operators derive their schema without throwing on unflattened inputs. `PlanValidator` enforces flatness, scope, and coverage at named checkpoints: planner output, after factorization reconstruction, and before physical mapping. A flatten-free intermediate plan is constructible and printable, mirroring the native pass order. Checkpoints still fail deterministically on an invalid plan.
- **Cheap rewrites.** Plans remain immutable records. Provide small copy-on-write helpers (replace child, replace subtree) that rebuild only the path to the root and reuse unchanged subtrees. No mutable plan graph and no visitor framework beyond what native passes need.
- **Operator identity and cost annotations.** Give each operator a plan-local stable ID used for explain output and as the key for side tables. Add a `LogicalPlan`-owned table of estimated cardinality and cost per operator ID, excluded from structural equality. `SubgraphPlanRetention` gains a cost-aware policy seam that keeps native's "replace only with a strictly cheaper plan" rule. The cardinality estimator itself remains stage 17.
- **Public plan assembly.** Expose a planner entry point that completes an enumerated match-pattern plan with the bound projection body, so stage 17 can cost and choose an alternative and produce the full plan without duplicating planner code.
- **Missing native shape.** Add, with printer, validator, and interpreter support:
  - `HashJoin` SIP information (direction and semi-mask target) and native join kinds needed later, with only `INNER` executable;
  - `OrderBy` skip/limit for top-k;
  - a chosen primary-key/index lookup operator distinct from the `PrimaryKeyLookupCandidate` annotation;
  - pushed property predicates on `ScanNodeTable`;
  - `SemiMasker`.

  Annotations from stage 13 (`PhysicalAlternative` candidates) remain hints; a chosen operator replaces its candidate.
- **Interpreter work counters.** Extend the stage-13 `LogicalPlanInterpreter` to count rows produced per operator, property values read, expanded edges, and flattened rows. This is the reference stage 17 uses to show pushdown and rewrite savings before physical execution exists.
- Update stage-13 goldens only where the representation changes. Plan semantics, join orders, and explain text for unchanged operators must stay byte-identical.

## Non-goals

- No cardinality estimation, statistics parsing, cost formulas, or rewrites (stage 17).
- No physical operators or execution (stages 19–20).
- No new Cypher features.

## Acceptance

All 30 benchmark queries still plan to the same reference plans. A flatten-free plan round-trips through strip, rewrite, and reinsert with identical results in the interpreter. Cost-aware retention is exercised with a test cost model. Every new operator and field has validator, printer, and interpreter tests.

## Capabilities

### New Capabilities
- `planner/optimizable-plan`: Checkpoint validation, copy-on-write rewrites, operator IDs, cost/cardinality side tables, public plan assembly, and interpreter work counters.

### Modified Capabilities
- `planner/logical-query`: Construction-time flatness enforcement moves to validator checkpoints; new operators and fields for SIP, top-k, index lookup, pushed predicates, and semi-masks.

## Impact

Changes planner internals and their tests only. Stage 17 (optimizer) builds on this representation; stage 19 maps the new operators.
