# Proposal

Depends on: 35-2-slim-dependencies-and-fat-jar, 37-stream-results-via-arrow-stream, 38-detect-concurrent-checkpoints.

## Why

The maintainer wants to use and measure Ladybug4j end to end from Python. Python owns
the process, the JVM lifecycle, and the entry point. Results arrive as zero-copy
Arrow through the in-process JVM.

## What Changes

- A new top-level `python/` package `ladybug4j`:
  - `pyproject.toml` with pinned, hash-locked dependencies: JPype1, pyarrow, and
    optional polars/pandas;
  - the fat jar from change 35.2 is vendored into the package by a Gradle task, never downloaded at runtime.
- **Layering:**
  - `ladybug4j._bridge` is the only module importing `jpype`, and it calls only
    `ClientSession`;
  - `ladybug4j` holds the public API;
  - a pytest architecture check enforces this.
  - JVM errors should never leak to Python / TUI: no cryptic Apache Spark like experience with Java staktraces leaking to UI/UX --- Python MUST always fail gracefully with clear explanation and we have JVM logs for everything else;
- **JVM lifecycle:**
  - started once per process, a JPype limitation, with
    the JVM options published by change 37's launcher contract;
  - starting again with different flags is a clear error;
  - `JAVA_HOME` must point to JDK 25, checked with a named diagnostic;
  - At a startup python must check the existence of JVM and its version and fast-fail with meaningful message --- python/tui users should NEVER see cryptic messages like "UnsupportedClassVersionError"
  - the JVM is never shut down by `shutdown()` while exports are live: it refuses while the live-export count from change 37 is non-zero; at interpreter exit JPype destroys the JVM (disabling that crashes the interpreter, see design D5) and late release warnings go to the per-process log.
  - JVM writes (or can write) its own logs to the place where Python points it with a logLevel Python told, by default INFO and .lb4j-logs folder, per-session separation;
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
  - logs;
  - startup checks;
  - FFI stress: random release order, foreign-thread release, GC-driven release,
    interpreter exit with live arrays, cancel during export, and the start-twice
    error.

## Non-goals

CLI (change 40); TUI (changes 41–42); bundling a JDK.

## Capabilities

### New Capabilities

- `python/embedding`: package layout, bridge rules, JVM lifecycle, and the public API.

### Modified Capabilities

- `main/client-session`: one static embedded-initialization call that runs startup
  validation and routes Java logging and standard streams into the log directory given
  by Python, and internal failures logged with their stack trace.
- `project/baseline`: the Python package is built and tested by standard commands
  (skipped with a clear message when Python is absent).

## Impact

Adds `python/` and a pytest step.
