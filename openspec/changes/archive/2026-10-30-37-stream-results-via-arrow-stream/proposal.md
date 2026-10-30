# Proposal

Depends on: 36-generalize-hash-table.

## Why

Today a query runs to completion before anything is returned:

- `QueryProcessor` runs every pipeline in turn and then transfers one fully
  materialized `CollectedTable` (`processor/QueryProcessor.java:45-48`).
- The Arrow C stream from change 35 only walks that finished table.

Peak memory therefore equals the whole result. The first batch waits for the last
one, and later changes (UNION, subqueries, the Python package and the TUI) would
inherit this.

The change-35 export also has gaps that the Python package (change 39) would hit:

- **String batches.** Each exported string batch references the table's data buffer
  from byte 0 (`main/client/ResultStreamReader.java:146`). Every batch therefore
  carries all earlier batches' bytes, so `nbytes` and any whole-buffer copy grow
  roughly quadratically.
- **Shutdown.** No process-wide count of live exports exists
  (`main/client/ArrowExport.java:45-48`), so the Python side cannot refuse
  `shutdown()` while arrays are alive.
- **Types.** Only some result types have an export mapping
  (`ArrowExport.java:68-108`). A query can execute and then fail at export.
- **Handles and profile.** An exported handle keeps its connection and plan until it
  is closed, and its profile can no longer be read
  (`main/client/ClientSession.java:486`, `:582`).
- **JVM flags.** The required JVM flags are documented nowhere a launcher can read
  them: `--enable-native-access` and `--add-opens java.base/java.nio`, besides the
  vector module.

## What Changes

- **Streaming results.**
  - The root pipeline publishes finished batches through a bounded hand-off to
    `QueryResult`. Build sides and other blocking dependencies still complete first.
  - The consumer pulls batches, which applies backpressure to the root pipeline.
  - Every wait is bounded and fails with a deterministic diagnostic.
  - `QueryResult` becomes forward-only, like native `QueryResult`. Closing it
    mid-stream cancels the query and releases unconsumed batches.
  - An execution error that happens after the first batch is reported at the failing
    `get_next`, through the C stream's `get_last_error`.
  - Factorized results are still flattened only at this boundary, per batch, and the
    copies are counted.
- **Arrow stream export over the live stream.** `ArrowArrayStream.get_next` pulls from
  the running query.
  - Each exported batch references only its own bytes; string data and offsets are
    per batch.
  - Exported batches stay valid after the query scope, the session and the `Database`
    are closed, until their release callback runs.
  - `get_next` has a single consumer. A concurrent call fails deterministically.
- **Live-export registry.** A process-wide count of live exported arrays and streams,
  exposed through `ClientSession`, so the Python package can refuse JVM shutdown while
  exports are alive.
- **Export coverage rule.** Every type that can reach a result column has an Arrow
  mapping. Otherwise prepare fails with the unsupported-type diagnostic, never at
  export time. Today this adds DOUBLE, FLOAT, the narrow and unsigned integers that can
  be projected, and any other type that can be projected.
- **Client session fixes.**
  - An exported handle drops its connection and plan when the stream ends or is
    released.
  - The query profile stays readable after export.
- **Launcher contract.** One Java-side source lists the required JVM options. The Arrow
  JNI library extraction fails with a named diagnostic when the extraction directory
  is unusable.
- **Spec deltas.** These change the "client result" rules:
  - in `main/client-session` and `main/arrow-export`, a result is a stream whose query
    scope lives until the stream ends or is closed;
  - batches already handed out keep independently retained leases.

  The matching AGENTS.md memory rule ("a client result owns independently retained
  leases and remains valid after query-scope cleanup") is updated in this change, at
  the maintainer's direction.
- **Tests:**
  - backpressure with a slow consumer;
  - close mid-stream;
  - errors after the first batch;
  - per-batch buffer sizes;
  - the export of every result type;
  - allocation-budget tests for steady-state streaming.
  - Bridge stress tests:
    - release order;
    - release from foreign threads;
    - GC-driven release;
    - exit with live arrays;
    - cancellation during `get_next`.

## Non-goals

- The Python package (change 39).
- Arrow Flight.
- Spilling the root result (changes 48–51).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `main/client-session`: forward-only streaming results, the live-export count, and
  the launcher options.
- `main/arrow-export`: per-batch buffers, the type coverage rule, and stream error
  semantics.
- `processor/pipeline-runtime`: the root sink streams batches with backpressure
  instead of collecting a full table.
- `common/memory-manager`: a result's `CLIENT_RESULTS` holder receives each result
  batch as it is produced, instead of receiving the whole result once on success.
- `project/baseline`: the no-process rule for check tests allows one sanctioned helper
  that forks the running JDK's own `java` under a bounded wait. The bridge's exit with
  live arrays and the JNI extraction failure need a fresh JVM, and the rule's purpose,
  keeping native oracles out of `check`, is unchanged. Accepted by the maintainer.

## Impact

`processor`, `main`, and `common` (memory accounting), plus the AGENTS.md memory
section. Support-matrix delta: the
A0 export scope text and the newly mapped export types.
