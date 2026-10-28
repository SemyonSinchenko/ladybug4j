# Proposal

Depends on: 36-add-python-package-and-bridge.

## Why

Users configure the engine with familiar flags. Those flags must map correctly onto
JVM and engine settings. In particular, data memory is off-heap and governed by the
`MemoryManager`, not by `-Xms`/`-Xmx`.

## What Changes

- **Console entry point `ladybug4j`:** `ladybug4j DB_PATH [options] [-c QUERY | -f FILE]`.
  Without `-c`/`-f` it starts the TUI once changes 38–39 exist; until then it runs a
  minimal REPL.
- **Option mapping, defined in one table in code and documented in `--help`:**

  | Option | Engine / JVM setting |
  |---|---|
  | `--max-memory` | `MemoryManager` budget and Arrow root allocator limit, plus `-XX:MaxDirectMemorySize` with documented headroom |
  | `--heap` | `-Xmx` |
  | `--threads` | worker count |
  | `--codegen {interpreted,eager,tiered,verify}` | codegen mode |
  | `--spill-dir`, `--max-spill` | spill directory and disk quota (accepted and validated now; take effect in change 45) |
  | `--jvm-arg` (repeatable) | raw passthrough |
  | `--output {table,csv,json,arrow}` | output format for `-c`/`-f` |
- Invalid combinations fail before the JVM starts, for example `--heap` larger than
  physical memory, or `--max-memory` below the minimum in `Limits`.
- **Tests:** a table-driven mapping test, error messages, and `-c` output formats.

## Non-goals

TUI widgets; config files (add later only if needed).

## Capabilities

### New Capabilities
- `python/cli`: options, mapping, and non-interactive execution.

### Modified Capabilities
None.

## Impact

`python/` only.
