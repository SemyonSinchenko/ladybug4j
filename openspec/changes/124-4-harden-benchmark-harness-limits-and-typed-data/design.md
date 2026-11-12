# Design

## Decisions

### D1. Unlimited by default, configurable when wanted

The engine default per-query limit becomes unlimited (`Long.MAX_VALUE`), so the effective limit is
`min(limit, budget)` = the budget, as native behaves (maintainer decision, 2026-11-12). The cap
stays available:
- through `DatabaseOptions.withQueryMemoryLimitBytes`;
- through the runner's `--query-memory-limit`, applied after `--memory-budget`.

Concurrency safety does not depend on the per-query cap: admission, the bounded memory wait, and
the managed memory error all work against the database budget.

### D2. Avoid native's `-0.0` top-k defect in the data, pin our semantics in a test

Native's result is not deterministic (it depends on thread timing), so imitating it is impossible
and would break the main spec "Window" requirement. The data change keeps benchmarks comparable.
The processor test pins the window semantics for `-0.0`.

### D3. Order-independent group aggregates over floating columns

`min` and `max` of FLOAT and DOUBLE are exact in any order, while `sum` is not. The `agg` shape
keeps `sum` at 1 worker, where it is deterministic.

## Maintainer decisions (2026-11-12)

- The default per-query limit is unlimited, and the option remains (D1). This approves the edit to
  the human-owned `Limits`.
- Native's `-0.0` top-k divergence is not recorded as a spec scenario. The typed data avoids
  negative zero, and the processor test pins Ladybug4j's window semantics.
