# Proposal

Depends on: 124-1-run-night-performance-checkpoint (the harness, the typed dataset, and the
findings).

## Why

The change 124.1 night session found four harness defects. Each one either cost a measurement or
labelled correct engine behaviour as a disagreement:

1. **No per-query memory limit option.**
   - The default per-query limit is `Limits.DEFAULT_QUERY_MEMORY_BYTES` = 4 GiB
     (`common/.../contract/Limits.java:35`). The effective limit is `min(queryLimit, budget)`
     (`MemoryManager.java:78`).
   - The runner has only `--memory-budget` (`RunnerOptions.java`), and its workers call only
     `withMemoryBudgetBytes` (`BenchmarkWorker.java`, `LoadWorker.java`). LSQB q3 run with
     `--memory-budget 24g` therefore still failed at 4 GiB, and that run measured nothing.
   - `DatabaseOptions.withQueryMemoryLimitBytes` exists (`DatabaseOptions.java:99`); no harness
     passes it.
2. **A `-0.0` in the typed data hits a native top-k defect.**
   - The generator writes values in (−0.0005, 0) as `-0.000`. `types-small` therefore holds one
     FLOAT `-0.0`.
   - Native `v0.22.1` sorts `-0.0` before every negative value (`order_by_key_encoder.cpp:409-425`),
     but its top-k boundary filter compares with IEEE `<` (`top_k.cpp:76`). So `ORDER BY n.f LIMIT 10`
     keeps or drops `-0.0` depending on thread timing and when its buffer is trimmed. Native's full
     sort always returns it first.
   - Ladybug4j returns the full sort's window, as the main spec `processor/order-by` "Window"
     requires. The `f-topk` disagreement is native's defect, not ours.
3. **A parallel `sum(DOUBLE)` is order-dependent in both engines.** The typed `d-group` and
   `dn-group` queries differ between runs at 4 workers, because floating-point addition order
   changes. Native is affected too.
4. **Report and phase gaps.**
   - The report guessed native/Ladybug4j file pairs and failed on non-result JSON. It was rewritten
     during the session with explicit pairs; that rewrite needs tests.
   - The native temporal cells ran every query, including slow class C queries Ladybug4j cannot
     run, and the phases overran their bounds.

## What Changes

- **No per-query cap by default** (maintainer decision, 2026-11-12). Native `v0.22.1` bounds memory
  only by its buffer pool and has no per-query cap. The default per-query limit therefore becomes
  unlimited, so the effective limit is the database budget.
  - The maintainer explicitly approved changing the human-owned contract:
    `Limits.DEFAULT_QUERY_MEMORY_BYTES` becomes `Long.MAX_VALUE`.
  - `contract.sha256` and `LimitsTest` are updated in the same change.
  - `DatabaseOptions.withQueryMemoryLimitBytes` stays, so a per-query cap remains configurable.
- **Runner option `--query-memory-limit <size>`** (Java runner and load mode). It is carried in
  `WorkerSpec` and `LoadSpec`, applied with `withQueryMemoryLimitBytes`, and recorded in the
  result document's engine options. The checkpoint kit passes it wherever it raises the budget.
- **Typed generator:**
  - it never writes a negative zero (`-0.000` becomes `0.000`), so the data no longer depends on
    native's top-k defect;
  - the `group` shape over FLOAT and DOUBLE columns uses `min` and `max` in place of `sum`, so it
    is order-independent at any worker count;
  - query files and pins are regenerated.
- **A regression test for the `-0.0` window** in `processor` order-by tests. Top-k over FLOAT and
  DOUBLE keys with one `-0.0` arriving after the first trim must equal the full sort's window, and
  row 0 must be `-0.0`.
- **The checkpoint report** keeps its explicit pairs, gets a test over a small fixture results tree,
  and ignores non-result JSON. Native temporal cells run only the queries the same session's
  coverage found runnable.

## Non-goals

- Fixing or imitating native's top-k. Per the maintainer's decision, the divergence is not
  recorded as a spec scenario.
- The plans and memory footprint that make q3 and `b02` need more than 4 GiB: changes 124-5 and
  124-6.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `benchmark/perf-harness`: new requirements for the per-query limit option, and for typed data
  free of negative zero and order-dependent floating sums.
- `common/memory-manager`: "Budget size" states that the default per-query limit is unlimited, so
  the effective limit is the budget.
- `common/contract-surface`: "Engine limits table" pins the unlimited default per-query limit, and
  the "Limited contract authorization" scenarios of "Type support classes" allow change 124.4's
  `Limits` edit (found by task S.1).

## Impact

- `benchmark` runner (`RunnerOptions`, `WorkerSpec`, `LoadSpec`, `BenchmarkWorker`,
  `LoadWorker`, help text, tests).
- `benchmark/harness/types/generate.py`, `benchmark/harness/workload/types/*.queries.json`, the
  manifest pins, and `benchmark/harness/remote/checkpoint.py`.
- One `processor` test.
- The contract surface: `common/.../contract/Limits.java`, `contract.sha256`, `LimitsTest`, and
  `DatabaseOptions` Javadoc.
- Tests that rely on the 4 GiB default are found and updated to set their limit explicitly.
- No `support-matrix.json` entry changes status.
