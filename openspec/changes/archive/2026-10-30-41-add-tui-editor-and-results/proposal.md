# Proposal

Depends on: 40-add-python-cli-and-config.

## Why

The maintainer wants an interactive environment for exploring and measuring the
engine: a code editor, results, and layout. It is built only on the public Python API,
so it exercises the same base as library users.

The public Python API of change 39 cannot carry such a client yet: it has no way to
cancel a query from another thread, no batch-by-batch read, and no memory status. This
change adds them to the public API instead of letting the TUI reach the bridge
(maintainer decision of 2026-10-30).

## What Changes

- **Public Python API additions** (used by the TUI, available to every library user):
  - `Connection.interrupt()` cancels, without waiting, every query of the connection
    that is in `execute` or whose result was not read to its end;
  - `QueryResult.read_next_batch()` returns the next exported batch zero-copy, or
    `None` at the end of the stream;
  - `Database.memory_status()` returns the database memory-status table as a
    `pyarrow.Table`.
- **Textual as an optional extra** `ladybug4j[tui]`, pinned and hash-locked like
  pandas and polars, and included in the lockfile of the one-file executables.
- A Textual application in `ladybug4j.tui`. It may import only the public `ladybug4j`
  API, never `_bridge` or `jpype`, and a pytest architecture check enforces this.
- **Layout:**
  - a Cypher editor with syntax highlighting, multi-statement buffers, and history;
  - a results grid virtualized over Arrow batches, so large results are never
    converted wholesale to Python objects;
  - a status bar with timing, row count, and the memory-pool summary from
    `memoryStatus()`.
- **Row cap:** the TUI reads at most `--max-rows` rows of a result (default 10,000),
  then closes the result, which cancels the rest of the query. This guards against an
  accidental unbounded query exhausting memory.
- Queries run in a worker thread. The UI stays responsive, and `Esc`/`Ctrl-C` calls
  `cancel`.
- Results are closed when replaced, so `CLIENT_RESULTS` does not grow without bound.
- **Launch:** `ladybug4j DB_PATH --tui [options]`, and a `ladybug4j-tui` console
  script with the same options. Without the extra installed, the command fails before
  the JVM starts and says how to install it.
- **One-file executable:** `make python-tui` builds `ladybug4j-tui` the way
  `make cli-py` builds `ladybug4j-cli`.
- **Support matrix:** a new `LBJ-python-tui` entry, and the embedding and CLI entries
  name the additions.
- **Tests:** Textual pilot tests for run, cancel, result replacement, the row cap, and
  error display; pytest tests for the three API additions.

## Non-goals

Completion, explain and schema panes (change 42); graph view (change 85).

## Capabilities

### New Capabilities
- `python/tui`: layout, execution, cancellation, row cap, and result lifetime in the UI.

### Modified Capabilities
- `python/embedding`: public `Connection.interrupt`, `QueryResult.read_next_batch`, and
  `Database.memory_status`; Textual as the optional `tui` extra.
- `python/cli`: the `--tui` mode, the `--max-rows` option, and the `ladybug4j-tui`
  console script.

## Impact

- `python/`: the package, its lockfiles, the PyInstaller entry scripts, and the tests.
- `Makefile`: the `python-tui` target; the shared `cli-py-prepare` step.
- `build.gradle.kts`: the `pythonWheel` task declares its source inputs, so a Python change
  rebuilds the wheel the executables pack.
- `docs/not-for-humans/architecture-map.md`: the `LBJ-python-tui` row that
  `ArchitectureMapTest` requires, and the updated embedding and CLI rows.
- `main` (Java): the `LBJ-python-tui` support entry and the scope text of the embedding
  and CLI entries in `MainContracts`; regenerated `support-matrix.json` and
  `build-manifest.json`. No Java behavior changes; `ClientSession` already offers
  cancel, streaming export, and memory status.
