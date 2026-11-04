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
  Compilation is requested in the background when the region's evaluated-batch count,
  summed over every execution of its prepared statement including the running one,
  reaches a threshold. The default threshold is 10 000 batches, the change 104 tiering
  policy (`openspec/README.md`, “Accepted outcomes”). A region whose stage is already in
  the database's stage cache, compiled for any statement, starts generated without
  waiting. Ladybug4j has no statement cache, so a repeated query benefits through the
  prepared statement it reuses and through the shared stage cache.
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
  - cancellation of a queued request when every execution waiting for it was cancelled
    or the database closes; a request whose execution ends normally still completes
    and serves later executions;
  - compile time and queue wait reported per region in the profile.
- **Class lifetime:** generated classes are defined as hidden classes
  (`Lookup.defineHiddenClass`) where the backend allows it. They are unloaded when their
  cache entry is evicted, without one class loader per stage. The existing audit
  (static final constants only, no buffer ownership) applies unchanged.
- **Default mode:** stays `INTERPRETED` in this change. This change adds the runner
  setup for the mode comparison and the decision rule (design D9). The measurement and
  the decision moved to change 127 by the maintainer's decision of 2026-11-04, so that one
  long AWS session after changes 108–126 measures everything at once.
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
  - added: `Adaptive compile trigger`, `Background compile service`,
    `Morsel-boundary switch`;
  - `Compilation modes` (adds `ADAPTIVE`);
  - `One stable stage binding per execution`, which becomes one binding per
    worker-morsel, with switching only at morsel boundaries;
  - `Bounded reclaimable cache` (hidden classes);
  - `Generated stage profile counters`.
- `processor/pipeline-runtime`: `Worker-local and shared state` (binding publication).

## Impact

`codegen`, `processor`, `main` (options, client session), the benchmark runner's mode
list, the Python CLI mode list. Support-matrix: no entry changes status; the scope text of
`CodegenBackend`, `CodegenOptions`, `StatementStages` and `StageBindings` names the
adaptive mode, the compile service, hidden classes and the per-morsel binding. The default
stays `INTERPRETED`; change 127 decides whether it flips (design D9).
