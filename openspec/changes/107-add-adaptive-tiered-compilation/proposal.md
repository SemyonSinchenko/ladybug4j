# Proposal

Depends on: 106-consolidate-per-type-value-operations, 105-add-single-source-kernel-emitter.

## Why

The JVM's own tiered compilation runs code at once in an interpreter, compiles hot code
in the background, and swaps the compiled code in while the program keeps running.
Query execution can do the same. HyPer did this for compiled queries, switching from a
bytecode interpreter to machine code at morsel boundaries (Kohn, Leis, Neumann, ICDE
2018).

The modes available today are less useful:
- `EAGER` makes prepare wait for compilation.
- `TIERED` compiles only after a statement's second execution, so a long one-off
  analytical query never benefits.
- `One stable stage binding per execution` forbids switching during an execution.

An embedded database needs both: no compile latency on short queries, and compiled
speed on long ones.

## What Changes

- **New mode `ADAPTIVE`:** a region starts on the build-time kernels (change 105).
  Compilation is requested in the background when either of these holds:
  - the statement is cached with a hit count at or above a threshold;
  - the region's processed-row count in the current execution crosses a threshold.

  Thresholds come from the change 104 crossover data.
- **Morsel-boundary switch:** when a region's compiled class is published, each
  worker switches at its next morsel boundary, never inside a morsel or a batch.
  - Both paths share the borrowing stage ABI and agree by contract, so results equal
    those of a run without the switch.
  - Every worker observes the published binding through scheduler state with a
    happens-before edge.
- **Compile service** per database:
  - a bounded worker pool, separate from query workers, with a bounded queue and a
    finite per-compile timeout;
  - deduplication by stage cache key;
  - cancellation when the requesting statement closes and no other statement waits;
  - compile time and queue wait reported per region in the profile.
- **Class lifetime:** generated classes are defined as hidden classes
  (`Lookup.defineHiddenClass`) where the backend allows it. They are unloaded when their
  cache entry is evicted, without one class loader per stage. The existing audit
  (static final constants only, no buffer ownership) applies unchanged.
- **Default mode** becomes `ADAPTIVE` if change 104 and the measurement below show it
  never loses more than a stated bound against `INTERPRETED` on short queries.
  Otherwise the default stays `INTERPRETED`, and the result is recorded.
- **Measurement:** change 47 regression queries and change 103 class A queries, cold
  and warm, in `INTERPRETED`, `EAGER` and `ADAPTIVE` mode, through the change 102
  runner, single worker and four workers.
- **Tests:**
  - the switch at a morsel boundary in multi-worker execution, with results equal to
    scalar;
  - a compile that finishes after the query ends;
  - a compile timeout;
  - compile-pool saturation;
  - cancellation during compile;
  - class unloading after eviction, checked by a weak reference;
  - verification mode across a switch.

## Non-goals

Re-compilation with observed statistics (a possible later change if measurements ask for
it); switching inside a batch; switching operators other than expression-stage regions.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `codegen/query-specific-simd`:
  - `Compilation modes` (adds `ADAPTIVE`);
  - `One stable stage binding per execution`, which becomes one binding per
    worker-morsel, with switching only at morsel boundaries;
  - `Bounded reclaimable cache` (hidden classes);
  - `Generated stage profile counters`.
- `processor/pipeline-runtime`: `Worker-local and shared state` (binding publication).

## Impact

`codegen`, `processor`, `main` (options), the Python CLI mode list. Support-matrix: the
`CodegenBackend` scope text names the modes and the default.
