# Proposal

Depends on: 39-add-python-package-and-bridge.

## Why

Users configure the engine with familiar flags. Those flags must map correctly onto
JVM and engine settings. Users should not have to know which memory is JVM heap and
which is off-heap data memory governed by the `MemoryManager`: they state one process
memory limit, and the package divides it.

## What Changes

- **Console entry point `ladybug4j`:** `ladybug4j DB_PATH [options] [-c QUERY | -f FILE]`.
  Without `-c`/`-f` it starts the TUI once changes 41–42 exist; until then it runs a
  minimal REPL.
- **Option mapping, defined in one table in code and documented in `--help`:**

  | Option | Engine / JVM setting |
  |---|---|
  | `--max-memory` | the process memory limit; the package derives `-Xmx`, the `MemoryManager` budget, and `-XX:MaxDirectMemorySize` from it |
  | `--threads` | worker count |
  | `--codegen {interpreted,eager,tiered,verify}` | codegen mode (`verify` is eager compilation with scalar verification) |
  | `--spill-dir`, `--max-spill` | spill directory and disk quota; accepted and validated, no effect until spilling exists (change 48) |
  | `--log-dir`, `--log-level` | the start configuration's log directory and level |
  | `--jvm-arg` (repeatable) | raw passthrough, except options the package manages (class path, heap and direct-memory sizing) |
  | `--output {table,csv,json,arrow}` | output format for `-c`/`-f` |
- **Memory split:** the process limit (default: 80 % of the container-aware physical
  memory) is divided into heap, a fixed JVM overhead reserve, and the data budget. The
  same split applies to `ladybug4j.start` and to an implicit start from the Python API.
  There is no `--heap` option, and no separate Arrow allocator limit: the
  `MemoryManager` stays the only data budget.
- **Java client session:** `ClientSession.open` takes the database's memory budget,
  worker count, and codegen mode as primitives, replacing the defaults-only open.
- **Python API:** `start` gains `max_memory`; `Database` gains `threads` and `codegen`.
- **Limits:** new contract constant `Limits.MIN_MEMORY_BUDGET_BYTES` (64 MiB), approved
  by the maintainer, published in the jar as a resource so the package can check it
  before the JVM starts.
- Invalid options fail before the JVM starts, for example `--max-memory` larger than
  physical memory or leaving a data budget below the minimum.
- **Tests:** a table-driven mapping test, error messages, and `-c` output formats.

## Non-goals

TUI widgets; config files (add later only if needed); spilling itself (change 48);
multi-statement scripts.

## Capabilities

### New Capabilities
- `python/cli`: options, mapping, and non-interactive execution.

### Modified Capabilities
- `python/embedding`: the start configuration's memory limit and its split, and
  `Database` engine options.
- `main/client-session`: opening a session with engine options, and the published
  client limits.

## Impact

`python/`; `main/client` (`ClientSession.open` and a new jar resource);
`common/contract/Limits.java` and its `contract.sha256`; `support-matrix.json` (new
`python/Cli` entry).
