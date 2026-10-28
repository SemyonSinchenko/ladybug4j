# Proposal

Depends on: 35-export-results-via-arrow-c-data.

## Why

The maintainer wants to use and measure Ladybug4j end to end from Python. Python owns
the process, the JVM lifecycle, and the entry point. Results arrive as zero-copy
Arrow through the in-process JVM.

## What Changes

- A new top-level `python/` package `ladybug4j`:
  - `pyproject.toml` with pinned, hash-locked dependencies: JPype1, pyarrow, and
    optional polars/pandas;
  - launcher jars are vendored into the package by a Gradle task, never downloaded
    at runtime.
- **Layering:**
  - `ladybug4j._bridge` is the only module importing `jpype`, and it calls only
    `ClientSession`;
  - `ladybug4j` holds the public API;
  - a pytest architecture check enforces this.
- **JVM lifecycle:**
  - started once per process, a JPype limitation, with
    `--add-modules jdk.incubator.vector`;
  - starting again with different flags is a clear error;
  - `JAVA_HOME` must point to JDK 25, checked with a named diagnostic;
  - the JVM is never destroyed while exports are live: JPype's destroy-at-exit is
    disabled (to verify), and `shutdown()` refuses while exports remain.
- **API mirroring upstream's Python shape:** `Database`, `Connection`,
  `execute(query, parameters)`, `get_as_arrow(chunk_size)`, `get_as_df()`,
  `get_as_pl()`, and context managers.
- **Import:**
  - pyarrow allocates the base struct, Java fills it, and import happens in the same
    call;
  - on import failure the bridge calls `release`;
  - no address is stored after import.
- **Concurrency:** Java calls release the GIL. `KeyboardInterrupt` calls `cancel` and
  waits with a bounded timeout.
- **Tests** (pytest, bounded timeouts):
  - the queries that execute today, run on committed fixtures;
  - result lifetime;
  - cancellation;
  - FFI stress: random release order, foreign-thread release, GC-driven release,
    interpreter exit with live arrays, cancel during export, and the start-twice
    error.

## Non-goals

CLI (change 37); TUI (changes 38–39); bundling a JDK.

## Capabilities

### New Capabilities
- `python/embedding`: package layout, bridge rules, JVM lifecycle, and the public API.

### Modified Capabilities
- `project/baseline`: the Python package is built and tested by standard commands
  (skipped with a clear message when Python is absent).

## Impact

Adds `python/` and a pytest step.
