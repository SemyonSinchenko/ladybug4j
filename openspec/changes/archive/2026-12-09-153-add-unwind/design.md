# Design

## Context

The parser rejected `UNWIND` (`UnsupportedSyntax.UNWIND`, code 43), so no later stage knew it.

Native `v0.22.1` handles it in four places:

- **Binding** (`bind_unwind.cpp`):
  - an `ARRAY` expression is cast to its list;
  - a null literal unwinds as `LIST(STRING)`;
  - an untyped null parameter unwinds as `ANY`;
  - any other expression must be a `LIST`, and is cast with `purgeAny(type, STRING)`;
  - the alias is a new variable of the element type;
  - a list collected from nodes becomes a query node with an ID expression.
- **Planning** (`plan_read.cpp`, `append_unwind.cpp`, `logical_unwind.cpp`): a dummy scan opens the
  query when there is no plan yet, every group the list depends on is flattened, and the alias goes
  into a new unflat group.
- **Execution** (`unwind.cpp`): one flat list is read per input tuple, and its elements are emitted
  in batches of the vector capacity. A null or empty list emits nothing.
- **Match merging:** native's match rewriter merges a part's match clauses only when every reading
  clause is a plain `MATCH`.

## Goals / Non-Goals

**Goals:**

- `UNWIND` over literal lists, list expressions over columns, and carried lists, with native's
  binding, errors, plans and rows.
- Native's optimizer behaviour around an unwind.

**Non-Goals:**

- `UNWIND … MATCH` with no node shared with the unwind's input: it plans a cross product, which
  change 154 adds.
- Lists of nodes or relationships, which native binds as query nodes.
- `UNWIND … MERGE` deduplication (`UnwindDedupOptimizer`), which only `MERGE` plans need.

## Decisions

### D1. Parser and binder

- **Parser.** A new `UnwindClause(expression, alias, span)` joins the sealed `ReadingClause`, and
  code 43 is retired. The parser corpus entry `unsupported-unwind` becomes `parsed-unwind`,
  regenerated against the native oracle.
- **Binder.** A new `BoundUnwindClause(inExpression, outExpression)` joins `BoundReadingClause`.
  `QueryBinder` keeps a part's clauses in order as matched or unwound clauses:
  - the unwound expression feeds the WITH rewriter, as native `PropertyCollector::visitUnwind`
    collects it;
  - a part with an unwind keeps its matches unmerged;
  - its alias is a `VariableExpression`, created as a lambda variable is (`Binder::createVariable`).
- **Unsupported forms.** Two forms fail with the unsupported-types diagnostic instead of guessing
  native's results: an untyped null parameter, whose `ANY` alias has no vector layout, and node or
  relationship lists.

### D2. List parameters are a missing dependency

The proposal lists "UNWIND over list parameters (change 120)". Change 120 added parameters of
scalar types only: `BoundValue` has no general list value, and `ParameterValues.typeOf` and the
client's `QueryParameters` reject lists (`LBJ-main-client-parameter-types`). Adding them means a list
value through the binder's constant folding, the expression mapper's constants, the client API and
the Python package.

That is a dependency, not part of `UNWIND`, so it is left out here. It is proposed to the maintainer
as a follow-up change: list parameter values. `UNWIND $p` therefore works for the parameter types
that exist: a non-list one fails with native's binder message, and an untyped null with the
unsupported-types diagnostic.

### D3. Planner and optimizer

- **Planning.** A new logical `Unwind(in, out, child)` has native's schema and flatten rule
  (FlattenAll over the list). `Planner.planUnwindClause` opens with a `DummyScan` and lets the
  flatten rule insert the flattens.
- **Clause prefix.** `planClausePrefix` used to count every reading clause as a match; it now counts
  only match clauses, so an unwind before a match belongs to that match's prefix.
- **Optimizer**, following native:
  - filter and limit push-down stop at the unwind;
  - distinct and order-by removal treat it like an extend;
  - projection push-down keeps what its list reads;
  - the cardinality estimate is its child's.
- **Other switches.** Every remaining exhaustive switch over `LogicalOperator` places it with the
  operators of the same role.

### D4. Physical unwind

- **Mapping.** `PhysicalMapper.unwind` reads the list from its column when the list is one.
  Otherwise a `Projection` first computes it into an operator-owned flat chunk, so evaluation
  reuses the expression stages.
- **Execution.** The physical `Unwind` (`UNWIND`, code 26) reads the one selected list row per input
  tuple, and copies up to the alias chunk's capacity of elements per batch through a `ValueWriter`,
  which handles nested element types. A null or empty list pulls the next tuple.

## Risks / Trade-offs

- [Per-element copy] Elements are copied one by one through the writer. → Acceptable for parity: one
  copy per element, counted as copied bytes. A range copy is a later optimization.

## Gate (task 3.2)

`check` ran on a c7i.4xlarge host on 2026-12-09. It passed except for:

- `checkDatasetManifest`, which fails at HEAD too;
- `SpillAllocationTest` and `DatabasePageCacheTest`, load-sensitive tests that pass alone;
- `OperatorPrototypeTest`, whose operator count was then updated for `Unwind`;
- the support matrix, regenerated after formatting.

`pythonTest` was not run there, because the host's Python environment is broken. The Python suite
ran in the container against the host's jar: 838 passed, 1 skipped. No performance gate.
