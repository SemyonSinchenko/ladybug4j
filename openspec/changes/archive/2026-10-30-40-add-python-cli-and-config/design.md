# Design

## Context

See proposal.md for the motivation. State this change builds on:

- `ClientSession.open(String)` opens with `DatabaseOptions.defaults()`: budget 80 % of
  physical memory, `availableProcessors()` workers, eager codegen. The bridge may name only
  `ClientSession` and `ClientException`, so engine options must cross as primitives.
- `_jvm.StartConfiguration` holds log directory, level, and extra JVM options. The JVM
  gets no heap or direct-memory sizing today, so the JVM's own defaults (25 % of physical
  for the heap) stack on top of the 80 % data budget.
- Arrow Java uses `arrow-memory-unsafe` (no Netty): Arrow buffers come from
  `Unsafe.allocateMemory` and are **not** counted by `-XX:MaxDirectMemorySize`. JDK direct
  `ByteBuffer`s and FFM `Arena` allocations are counted. The two root allocators
  (`ArrowExport`, `VectorAllocators`) are process-wide statics with no limit, and the
  `MemoryManager` governs what is reserved through them.
- `Limits` is maintainer-owned. On 2026-10-30 the maintainer approved adding
  `MIN_MEMORY_BUDGET_BYTES = 64 MiB` in this change. That approval covers updating
  `contract.sha256` for this one constant.
- The maintainer decided that `--spill-dir`/`--max-spill` stay as validated no-ops until
  change 48, and that users state one memory limit and never size the heap themselves.

## Goals / Non-Goals

**Goals:**

- One process memory number, divided deterministically into heap, JVM overhead, and the
  data budget, applied the same way by the CLI, `ladybug4j.start`, and the implicit start.
- Every option error is found before the JVM starts.
- The CLI is a thin layer over the public Python API and pure-Python helpers. It contains
  no engine behavior.

**Non-Goals:**

- Streaming CLI output batch by batch. The public API has no batch iterator yet; the CLI
  reads with `get_as_arrow()`, which is zero-copy.
- Line editing or history in the REPL (the TUI of changes 41–42 replaces it).
- A per-database memory budget in the Python API. Every database of a process gets the
  process's data budget.

## Decisions

### D1. Module layout

```text
python/src/ladybug4j/
├── __main__.py      # python -m ladybug4j → cli.main()
├── cli.py           # option table, argparse, validation, -c/-f run, REPL, exit statuses
├── _output.py       # table / csv / json / arrow writers over a pyarrow.Table
├── _memory.py       # size parsing, physical memory, the split, published minimum
├── _jvm.py          # StartConfiguration gains max_memory; managed prefixes grow
├── database.py      # Database(path, *, threads=None, codegen=None)
└── _bridge.py       # open_session(path, budget, threads, codegen)
```

`pyproject.toml` gains `[project.scripts] ladybug4j = "ladybug4j.cli:main"`. The
architecture test gains one rule: `cli.py` and `_output.py` do not import `_bridge`. They
use the public API plus `_memory` and `_jvm.StartConfiguration` for validation without a
JVM.

### D2. One option table

`cli.py` holds a tuple of `CliOption` records (frozen dataclass): flags, metavar, default
text, target text (for example "`-Xmx`, data budget, `-XX:MaxDirectMemorySize`"), and a
parse function that returns a value or raises `Ladybug4jError("LBJ-python-invalid-argument")`.
`argparse` is built by iterating the table, and `--help` text is `help + " → " + target`.
Parsing produces one frozen `CliConfig` with a `StartConfiguration` and the database
keyword options. The table-driven test asserts option → field for every row, so a new
row without a test fails. `argparse` errors keep its exit status 2. Validation errors
raised by parse functions are printed as `code: message` and also exit with 2.

Alternative: click/typer. Rejected because it adds a dependency for what `argparse` does.

### D3. Memory split

`_memory.split(limit)` returns `(heap, overhead, data_budget)`:

| Part | Rule |
|---|---|
| heap | `clamp(limit // 4, 256 MiB, 8 GiB)`, rounded down to MiB |
| JVM overhead | 128 MiB, reserved and not passed to the JVM |
| data budget | `limit − heap − overhead` |

- The heap holds plans, catalogs, metadata, and diagnostics. These scale with plan size,
  not data size (AGENTS.md object-graph rules), so a quarter capped at 8 GiB is generous.
  256 MiB is the floor at which planning and Janino compilation run comfortably in the
  existing test suite.
- The overhead covers metaspace, code cache, thread stacks, and GC structures. It is
  not enforced by a flag; it only keeps the sum within the limit.
- `-XX:MaxDirectMemorySize=<data budget>` is a backstop for the JDK direct and FFM
  allocations that count against it. Arrow's unsafe allocations do not count; the
  `MemoryManager` budget governs them. No Arrow allocator limit is added, because that would be a
  second budget.
- The smallest accepted limit is `256 + 128 MiB + minimum budget` = 448 MiB. The error message
  states that number.
- Default limit: 80 % of the container-aware physical memory, which is the same ratio as
  `Limits.DEFAULT_BUFFER_POOL_PERCENT_OF_PHYSICAL`, mirrored as a Python constant. The
  `_memory` test checks the constant against the jar's client-limits resource, which also
  publishes the percent.
- Container-aware physical memory is the minimum of `SC_PHYS_PAGES × SC_PAGE_SIZE`,
  cgroup v2 `/sys/fs/cgroup/memory.max` (when not `max`), and cgroup v1
  `/sys/fs/cgroup/memory/memory.limit_in_bytes` (when below 2^60). Tests pass a fake root
  directory.
- The JVM gets `-Xmx<bytes>` and `-XX:MaxDirectMemorySize=<bytes>` as exact byte counts
  after the jar's required options and before the user's extra options.

`StartConfiguration.of(..., max_memory=None)` resolves the default to concrete bytes, so
an explicit `start()` without `max_memory` equals the implicit start, and the
already-started message shows real numbers. `_jvm` remembers the data budget, and
`Database` reads it after `ensure_started()`.

`MANAGED_OPTION_PREFIXES` gains `-Xmx`, `-Xms`, `-XX:MaxHeapSize`, `-XX:InitialHeapSize`,
`-XX:MaxDirectMemorySize`, `-XX:MaxRAM` (also covers `MaxRAMPercentage` and `MaxRAMFraction`),
`-XX:InitialRAMPercentage`, and `-XX:MinRAMPercentage`. The memory-related rejection message
points to `max_memory` / `--max-memory`.

### D4. Published minimum

New hand-written resource `io/github/semyonsinchenko/ladybug4j/main/client-limits`, in
the same style as `jvm-options`:

```text
min-memory-budget-bytes=67108864
default-memory-percent-of-physical=80
```

A JUnit test compares both values with `Limits`. The fat-jar check that already verifies
`jvm-options` also asserts that this resource is in the jar. Python reads it with `zipfile` from the
vendored jar (`_memory.published_limits(jar)`), so the check runs before the JVM starts.
Alternative: a static Java getter. Rejected because it needs a running JVM, and the
check must run before start.

### D5. Java open with options

`ClientSession.open(String databasePath, long memoryBudgetBytes, int maxThreads,
String codegenMode)` replaces `open(String)`. Callers (tests, smoke) are updated:

- `memoryBudgetBytes < Limits.MIN_MEMORY_BUDGET_BYTES` → `INVALID_ARGUMENT` stating the
  minimum.
- `maxThreads < 0` → `INVALID_ARGUMENT`; `0` → `ExecutionOptions.defaults()`; otherwise
  `ExecutionOptions.withThreads(maxThreads)`.
- `codegenMode` is mapped by an exhaustive switch over a small private enum
  (`INTERPRETED`, `EAGER`, `TIERED`, `VERIFY`) parsed with an explicit name lookup.
  `VERIFY` maps to `CodegenOptions.defaults().withMode(EAGER).withVerify(true)`. Any other
  name → `INVALID_ARGUMENT` listing the four names. The names are exact and case-sensitive;
  the Python side upper-cases its lower-case choices.
- All checks run before `Database.open`, so a bad argument opens no file.
- `DatabaseOptions.defaults().withMemoryBudgetBytes(...).withExecution(...).withCodegen(...)`.
  The per-query limit stays the default, and its effective value is still `min(limit, budget)`.

`Limits.MIN_MEMORY_BUDGET_BYTES = 64L << 20` is added with Javadoc stating that it is the
smallest database budget a client may open with. `contract.sha256` is regenerated with
the existing command.

### D6. Python `Database` options

`Database(path, *, threads=None, codegen=None)` validates before `ensure_started()` and
before the session opens. `threads`: `None` → `0`; otherwise a positive `int` (not
`bool`). `codegen`: `None` → `"eager"`; otherwise one of the four lower-case names. The
budget is the process data budget from `_jvm`. `ladybug4j.start` gains `max_memory: int | str |
None`, where a string is parsed with the same size parser as the CLI.

### D7. Output writers (`_output.py`)

Each writer takes a `pyarrow.Table` and a binary stream (`sys.stdout.buffer`):

- `table`: each column is cast to string with `pyarrow.compute.cast`; nulls become `""`. The writer computes
  column widths from the header and values, left-aligns, separates columns with ` | `, and prints a
  dashed rule under the header. There is no row-count footer, so the output stays diffable.
- `csv`: `pyarrow.csv.write_csv` with a header. pyarrow quotes strings and doubles embedded quotes,
  which is valid RFC 4180, and writes nulls as empty fields.
- `json`: JSON Lines. Columns of type bool, integer, or string pass through `to_pylist`.
  Floating columns map non-finite values to the strings `"NaN"`, `"Infinity"`, and
  `"-Infinity"`, because JSON has no form for them. Every other type is cast to string first.
  The writer uses `json.dumps(ensure_ascii=False, allow_nan=False)`.
- `arrow`: `pyarrow.ipc.new_stream(out, table.schema)`, writing each chunk as one batch.
  The TTY check runs in validation, before the JVM starts.

### D8. Run, exit statuses, and signals

`main(argv)`: parse and validate (exit 2) → `ladybug4j.start(...)` → `Database` →
`Connection` → for `-c`/`-f`, `execute(text).get_as_arrow()` → writer → exit 0. Any
`Ladybug4jError` → `print(f"{code}: {message}", file=stderr)` → exit 1, with no traceback.
`KeyboardInterrupt` → exit 130 (the package's interrupt helper has already cancelled the
query). `BrokenPipeError` on stdout, for example from `| head`: close the result, point stdout at
`/dev/null` so interpreter exit does not raise again, and exit 141. `-f` reads the file as
UTF-8 (`-` = stdin), and its whole text is one query. Splitting statements would put parser behavior
in Python.

Spill options are validated (existing directory: writable and searchable; missing
directory: nearest existing ancestor writable; nothing is created). After the start, they
are recorded at INFO in `python.log` as having no effect.

### D9. Minimal REPL

When stdin is a TTY, the REPL prompts with `input("ladybug4j> ")` and uses `"      ...> "` for
continuation lines. Otherwise it reads stdin lines without a prompt. Lines accumulate until a line's
right-stripped text ends with `;`, and the accumulated text is passed verbatim to `execute`, because the native
grammar accepts a trailing `;`. A first line of `:quit` exits. `KeyboardInterrupt` while reading
discards the buffer; during a query, it prints `cancelled` to stderr and returns to the prompt.
Errors print their `code: message` line, and the REPL continues. End of input exits with status 0. Change 41
replaces this loop with the TUI.

### D10. Support matrix

New `SupportEntry PYTHON_CLI` in `MainContracts`: area `python`, contract `Cli`,
status `PARTIAL`, diagnostic `LBJ-python-cli`, scope "`ladybug4j` console command:
one-number memory sizing, worker count, codegen mode, single-query `-c`/`-f` with
table/csv/json/arrow output, minimal REPL; spill options validated without effect". It is
regenerated into `support-matrix.json`. The `python/Embedding` scope text gains the
memory split and `Database` options.

### D11. Tests

- `test_memory.py`: size parser table (valid, malformed, overflow); split table
  (448 MiB, 512 MiB, 4 GiB, 64 GiB, 100 GiB); physical memory from fake sysconf and cgroup
  v1/v2 roots; published limits read from the vendored jar.
- `test_cli_options.py`: table-driven option → `CliConfig` mapping, plus each validation error
  with its message. These tests start no JVM, and they check that `_bridge.jvm_started()` is unchanged.
- `test_cli_run.py`: through `tests/_child.py` (subprocess with timeout) on the
  committed fixture databases: each `--output` format, empty result, CSV quoting with a string literal
  query, JSON types, arrow round-trip, exit statuses 1/2, SIGINT → 130, REPL scripts on
  stdin, and spill no-op. A child process is needed because each CLI run starts its own JVM.
- `test_jvm_start.py` gains the split input-argument check and the memory-option
  rejections. The existing session-scoped JVM fixture starts with an explicit `max_memory`.
- JUnit: `ClientSessionOpenOptionsTest` (budget via memory status, workers, interpreted
  mode compiles nothing, verify flag, minimum, unknown mode, negative workers, no file
  opened on bad arguments) and `ClientLimitsResourceTest`.

## Risks / Trade-offs

- [Heap floor too small for large plans] → the 8 GiB cap and the 25 % rule leave room. If a
  plan exhausts the heap, `--jvm-arg` cannot override it (heap sizing is managed), so the
  fix is a larger `--max-memory`, or a split change in this one table.
- [Several databases in one Python process each get the full data budget] → overcommit
  is possible through the Python API. The CLI opens one database. A shared, process-level
  `MemoryManager` would be a later change.
- [cgroup detection differs from the JDK's] → the package sets `-Xmx` explicitly, so the
  JVM's own detection no longer sizes anything. A mismatch only affects the default limit
  and the "above physical memory" check, and the tests cover the cgroup v1/v2 file shapes.
- [CLI holds the whole result before writing] → the bytes are zero-copy in
  `CLIENT_RESULTS` and bounded by the data budget. Streaming waits for a public batch iterator.
- [Spill flags accepted without effect may mislead] → `--help` says so, and the package log
  records it on every run that passes them.
