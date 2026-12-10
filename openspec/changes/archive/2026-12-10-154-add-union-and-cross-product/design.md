# Design

## Context

- **`UNION`:** the parser rejected it (`UNION`, code 40), the binder rejected hand-built unions, and
  the planner rejected several single queries.
- **Cross product:** the planner already emits cross products, regular and `OPTIONAL_`, for
  disconnected patterns, uncorrelated later parts, uncorrelated optional legs and uncorrelated
  subqueries. The mapper rejected every one through the `CrossProduct` placeholder.

Native `v0.22.1`:

- **Binding** (`bind_query.cpp`) checks the arms' column count and types, and that all joins are
  `UNION` or all `UNION ALL`.
- **Planning** (`createUnionPlan`) joins the planned arms by a `LogicalUnion`, with a distinct for
  `UNION`.
- **Execution:** `mapUnionAll` collects each arm, and `UnionAllScan` reads every arm's table.
- **Cross product** (`mapCrossProduct`, `CrossProduct`): the build side is collected into a table,
  and each thread reads the whole table again for every probe tuple. An `OPTIONAL_` collector
  appends a row of nulls when the build side is empty.

## Goals / Non-Goals

**Goals:** native `UNION` and `UNION ALL`, and native cross products in every place the planner emits
them.

**Non-Goals:**

- Native's per-arm limit push-down: the union is a barrier for limit push-down.
- Factorized union output.

## Decisions

### D1. Cross product reuses the accumulate's collector and scan states

`PhysicalMapper.crossProduct` maps the build side first, as native does, into an accumulate
collector over every expression in its scope. When those expressions lie in several groups, the
collector stores factorized tuples (change 142).

The physical `CrossProduct` holds the probe chain and the collector as children, so the build
pipeline is a dependency. Each worker reads the build tables through a `FactorizedTableScan` reader
state, now usable inside another operator:

- `reader(worker, ranges, operatorId, source)` takes a worker-local `RowRanges`.
- `RowRanges.reset()` hands every range, and the null row, out again for each probe batch.
- A reader that is not a source claims no morsels.

The probe batch stays untouched while the build columns fill their own chunks, so the output is
factorized: probe groups times build groups.

- A regular cross product over an empty build drains its probe and emits nothing.
- An optional one emits each probe batch once with the build columns null, which the reader's null
  row already gives.

Alternative considered: a separate build-table reader. It would duplicate the dense and tuple
emission paths of `FactorizedTableScan`.

### D2. UNION

- **Parser.** It transforms every arm with its `ALL` flag. Code 40 is retired, and the corpus gains
  a `UNION` and a `UNION ALL` parse, regenerated against the native oracle.
- **Binder.** `BoundRegularQuery` gains `unionAll`. The binder runs native's three checks with
  native's texts. The statement's columns are the first arm's, nullable where any arm is.
  `TimeRespectingRewrite` keeps the flag.
- **Planner.** `Planner.union` builds a logical `Union` (`UNION_ALL`) under the first arm's columns,
  with a distinct over the union's distinct columns for `UNION`. `PlanValidator` validates the whole
  plan's operators, then each arm against its own single query.
- **Union schema.** It is one unflat group of the columns, each once. Each arm is fully materialized,
  so no arm is flattened. Native recomputes the first arm's schema as a sink does; the rows are the
  same.
- **Execution.** `PhysicalMapper.union` maps each arm into a union-arm `ResultCollector`. The arm's
  groups are expanded into flat rows and counted as flattened rows, as the root collector's are; the
  `pipeline-runtime` factorization requirement now names union arms. A `FactorizedTableScan` reads
  every arm's tables in order and reports itself as `UNION_ALL_SCAN`.
- **Column lining.** An arm supplies each union column from its projection at the column's first
  result position, found below the arm's order and limit operators. This lines arms up whatever
  columns they repeat. An internal-ID column is nullable when it is in any arm.
- **Optimizer.** The union is a barrier for filter and limit push-down. Projection push-down prunes
  each arm under its own projection. The cardinality and cost estimates are the sums over the arms.
- **Unsupported shapes.** An arm without a projection of the union's width is a planner invariant
  violation.

## Risks / Trade-offs

- [The build side is read once per probe batch] This is native's cost model: probe batches times
  build rows. → Optimizing it is out of scope; the planner already puts the smaller side on the
  build.
- [Union arms expand factorized rows] The cost is the root collector's: each arm's cross product of
  groups. → Counted as flattened rows.

## Gate (task 3.1)

`check` ran on a c7i.4xlarge host on 2026-12-10. It passed except for:

- `checkDatasetManifest`, which fails at HEAD too;
- `DatabasePageCacheTest`, a load-sensitive test that passes alone;
- `OperatorPrototypeTest`, whose operator count was then updated for `CrossProduct`;
- the support matrix, regenerated after formatting.

The Python suite ran in the container against the host's jar: 838 passed, 1 skipped. No performance
gate.
